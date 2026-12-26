package com.pyassist.api

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Termux 外挂互操作桥（路线 3）：把重型 shell 任务（ffmpeg/原生计算/CLI 工具）委托给本机 Termux
 * 执行并拿回结果。协议 = RUN_COMMAND Intent（background 执行 + PendingIntent 结果回传）。
 *
 * ⚠️ 以下键名/类名是线上协议，与 termux-shared 源码逐一对拍，改一个就断。
 * 权威来源（2026-09 核实）：
 * - termux-shared TermuxConstants v0.53.0（service/action/extras/结果 bundle 键名）
 *   https://github.com/termux/termux-app/blob/master/termux-shared/src/main/java/com/termux/shared/termux/TermuxConstants.java
 * - ExecutionCommand.Runner（background ↔ "app-shell"）
 *   https://github.com/termux/termux-app/blob/master/termux-shared/src/main/java/com/termux/shared/shell/command/ExecutionCommand.java
 * - 官方 wiki（结果回传语义：result bundle / stdout+stderr 合并截断 100KB / err=-1 即无内部错误）
 *   https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent
 *
 * 多进程/安全：结果回传 PendingIntent 以我方身份执行 → 自定向广播（setPackage 自身 +
 * 动态接收器 RECEIVER_NOT_EXPORTED）即可收到；requestCode 每次唯一 + ONE_SHOT（wiki：
 * 否则安卓复用/作废 PendingIntent 只回第一份结果）。
 */
object TermuxBridge {

    // ─── 协议常量（TERMUX_APP.RUN_COMMAND_SERVICE / TERMUX_SERVICE 族，对拍源码） ───
    const val PACKAGE = "com.termux"
    const val SERVICE_CLASS = "com.termux.app.RunCommandService"
    const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"

    /** dangerous 级（Termux manifest protectionLevel=dangerous）→ 我方 manifest 声明 + 运行时申请。 */
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"

    // 出参 extras（RUN_COMMAND_SERVICE.*）
    const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

    // 结果 extras（TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE="result" 族）
    const val RESULT_BUNDLE = "result"
    const val RESULT_STDOUT = "stdout"
    const val RESULT_STDERR = "stderr"
    const val RESULT_STDOUT_ORIG_LEN = "stdout_original_length"
    const val RESULT_STDERR_ORIG_LEN = "stderr_original_length"
    const val RESULT_EXIT_CODE = "exitCode"
    const val RESULT_ERR = "err"
    const val RESULT_ERRMSG = "errmsg"

    /** Termux shell（命令经 sh -c 包装执行）。 */
    const val TERMUX_SH = "/data/data/com.termux/files/usr/bin/sh"

    /** 缺省工作目录（Termux home；wiki：EXTRA_WORKDIR 缺省即它）。 */
    const val TERMUX_HOME = "/data/data/com.termux/files/home"

    /** 大输出交换目录（agent 工具描述教 agent 把大输出重定向到这里；run 前 best-effort 建好）。 */
    const val SWAP_DIR = "/sdcard/Download/pyassist_termux"

    const val DEFAULT_TIMEOUT_SEC = 120

    /** 单次执行超时上限（10 分钟）。 */
    const val MAX_TIMEOUT_SEC = 600

    /** 回传调用方的单边输出截断（LLM 上下文友好；Termux 侧另有 stdout+stderr 合并 100KB 截断 + 原始长度字段）。 */
    const val MAX_OUTPUT_CHARS = 32 * 1024

    /** 权限三态（桥/工具层稳定词见 [stateName]）。 */
    enum class State { NOT_INSTALLED, NOT_GRANTED, READY }

    /** 一次执行的结果（exitCode 非零≠协议失败——shell 失败是数据；err≠-1 才是 Termux 内部错误）。 */
    data class Result(
        val ok: Boolean,
        val stdout: String = "", val stderr: String = "",
        val exitCode: Int = -1, val err: Int = -1, val errmsg: String = "",
        val truncated: Boolean = false, val error: String = ""
    ) {
        /** 桥边界 JSON（AgentApi.termuxRun 直接回传给 Python）。 */
        fun toJsonObject(): org.json.JSONObject = org.json.JSONObject()
            .put("ok", ok).put("stdout", stdout).put("stderr", stderr)
            .put("exitCode", exitCode).put("err", err).put("errmsg", errmsg)
            .put("truncated", truncated).put("error", error)
    }

    /** Termux 是否安装（manifest 已声明 queries 包可见性）。 */
    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** 权限三态：未安装 / 未授权 / 已就绪。 */
    fun permissionState(ctx: Context): State = when {
        !isInstalled(ctx) -> State.NOT_INSTALLED
        ContextCompat.checkSelfPermission(ctx, PERMISSION) == PackageManager.PERMISSION_GRANTED -> State.READY
        else -> State.NOT_GRANTED
    }

    /** 三态 → 稳定词（桥 JSON/工具层协议字段，改需双端同步）。 */
    internal fun stateName(s: State): String = when (s) {
        State.NOT_INSTALLED -> "not_installed"
        State.NOT_GRANTED -> "not_granted"
        State.READY -> "ready"
    }

    // ─── 结果回传接收（进程内注册一次；executionId → 等待中的 deferred） ───

    private const val RESULT_ACTION = "com.pyassist.intent.TERMUX_RESULT"
    private const val EXTRA_EXECUTION_ID = "execution_id"

    private val seq = AtomicInteger(1000)
    private val results = ConcurrentHashMap<Int, CompletableDeferred<Bundle?>>()

    @Volatile
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getIntExtra(EXTRA_EXECUTION_ID, -1)
            results.remove(id)?.complete(intent.getBundleExtra(RESULT_BUNDLE))
        }
    }

    /** 动态注册结果接收器（幂等；NOT_EXPORTED——PendingIntent 以我方身份送达，same-app 投递）。 */
    @Synchronized
    private fun ensureReceiver(ctx: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter(RESULT_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION") ctx.registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    /**
     * 执行命令并等结果（suspend，调用方在后台线程）。background=true（不拉 Termux UI）；
     * 结果经 PendingIntent 回传；超时返回 error 结果（Termux 侧进程杀不掉，如实标注）。
     */
    suspend fun run(ctx: Context, command: String, workdir: String?, timeoutSec: Int): Result {
        when (permissionState(ctx)) {
            State.NOT_INSTALLED -> return Result(ok = false, error = "未安装 Termux（请从 F-Droid 安装；Play 商店版已停更）")
            State.NOT_GRANTED -> return Result(ok = false, error = "未授权 RUN_COMMAND（设置 → 权限与授权 → Termux 联动）")
            State.READY -> {}
        }
        if (command.isBlank()) return Result(ok = false, error = "命令为空")
        runCatching { File(SWAP_DIR).mkdirs() }  // 交换目录（best-effort）
        ensureReceiver(ctx)
        val id = seq.getAndIncrement()
        val deferred = CompletableDeferred<Bundle?>()
        results[id] = deferred
        val pi = android.app.PendingIntent.getBroadcast(
            ctx, id,
            Intent(RESULT_ACTION).setPackage(ctx.packageName).putExtra(EXTRA_EXECUTION_ID, id),
            android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_MUTABLE
        )
        try {
            // 后台 startService 限制：agent 执行期我方有前台服务在跑（PythonService），实际可发；
            // 仍兜 IllegalStateException 如实报错（真机行为以 ROM 为准）
            ctx.startService(buildCommandIntent(command, workdir, pi))
        } catch (t: Throwable) {
            results.remove(id)
            return Result(ok = false, error = "唤起 Termux 失败：${t.message ?: t.javaClass.simpleName}")
        }
        val timeoutMs = timeoutSec.coerceIn(1, MAX_TIMEOUT_SEC) * 1000L
        val bundle = withTimeoutOrNull(timeoutMs) { deferred.await() }
        results.remove(id)
        if (bundle == null) {
            return Result(ok = false, error = "等待 Termux 结果超时（>${timeoutMs / 1000}s；命令可能仍在 Termux 侧运行，其进程我方无法中止）")
        }
        return parseBundle(bundle)
    }

    /** 组装 RUN_COMMAND Intent（extras 来自 [commandExtras] 纯函数）。 */
    private fun buildCommandIntent(command: String, workdir: String?, pi: android.app.PendingIntent): Intent {
        val i = Intent()
        i.setClassName(PACKAGE, SERVICE_CLASS)
        i.action = ACTION_RUN_COMMAND
        commandExtras(command, workdir).forEach { (k, v) ->
            when (v) {
                is String -> i.putExtra(k, v)
                is Boolean -> i.putExtra(k, v)
                is Array<*> -> @Suppress("UNCHECKED_CAST") i.putExtra(k, v as Array<String>)
            }
        }
        i.putExtra(EXTRA_PENDING_INTENT, pi)
        return i
    }

    /**
     * 组装命令 extras（纯函数，JVM 单测直调）：path=Termux sh、arguments=["-c", command]、
     * workdir 缺省 Termux home、background=true（不拉 Termux UI）。
     */
    internal fun commandExtras(command: String, workdir: String?): Map<String, Any?> = mapOf(
        EXTRA_PATH to TERMUX_SH,
        EXTRA_ARGUMENTS to arrayOf("-c", command),
        EXTRA_WORKDIR to (workdir?.takeIf { it.isNotBlank() } ?: TERMUX_HOME),
        EXTRA_BACKGROUND to true
    )

    /** 结果 Bundle → Result（委托 [parseResultMap] 纯函数）。 */
    private fun parseBundle(b: Bundle): Result {
        val m = mutableMapOf<String, Any?>()
        for (k in b.keySet()) m[k] = b.get(k)
        return parseResultMap(m)
    }

    /**
     * 结果解析（纯函数，JVM 单测直调）：单边输出截断到 MAX_OUTPUT_CHARS（留尾部）；
     * truncated = 我方截断 或 Termux 侧截断（original_length > 实际长度）。
     * err=-1（Activity.RESULT_OK）= Termux 无内部错误 → ok=true。
     */
    internal fun parseResultMap(m: Map<String, Any?>): Result {
        val err = (m[RESULT_ERR] as? Number)?.toInt() ?: -1
        val errmsg = (m[RESULT_ERRMSG] as? String) ?: ""
        val exitCode = (m[RESULT_EXIT_CODE] as? Number)?.toInt() ?: -1
        val rawOut = (m[RESULT_STDOUT] as? String) ?: ""
        val rawErr = (m[RESULT_STDERR] as? String) ?: ""
        val outOrig = (m[RESULT_STDOUT_ORIG_LEN] as? Number)?.toInt() ?: rawOut.length
        val errOrig = (m[RESULT_STDERR_ORIG_LEN] as? Number)?.toInt() ?: rawErr.length
        val (stdout, outTrunc) = truncateOutput(rawOut)
        val (stderr, errTrunc) = truncateOutput(rawErr)
        val termuxSide = outOrig > rawOut.length || errOrig > rawErr.length
        return Result(
            ok = err == -1,
            stdout = stdout, stderr = stderr,
            exitCode = exitCode, err = err, errmsg = errmsg,
            truncated = outTrunc || errTrunc || termuxSide,
            error = if (err == -1) "" else "Termux 内部错误（err=$err）：$errmsg"
        )
    }

    /** 单边输出截断（纯函数）：超 max 留尾部（日志语义），返回 (文本, 是否截断)。 */
    internal fun truncateOutput(s: String, max: Int = MAX_OUTPUT_CHARS): Pair<String, Boolean> =
        if (s.length <= max) s to false else s.takeLast(max) to true
}
