package com.pyassist.api

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import rikka.shizuku.ShizukuRemoteProcess
import rikka.sui.Sui
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku 桥（改进方向 8，完全可选）：经本机 Shizuku 服务（ADB 激活）给脚本开 shell 级（uid 2000）
 * 命令执行能力，与 TermuxBridge（委托 Termux）/pyext.shell（普通 shell）互补，无需 root。
 *
 * 优雅缺席契约：未安装/未启动/未授权时 [state] 如实反映，[run] 返回结构化错误，不影响任何现有功能。
 *
 * 依赖与 API 形态（版本纪律见 app/build.gradle.kts 声明）：
 * - dev.rikka.shizuku:api/provider 锁 13.1.5；官方自 13.1.1 起规划移除 newProcess 但 13.1.5 仍在（私有），
 *   本桥经反射调用 [Shizuku.newProcess]，反射失败 → 结构化错误（升级依赖必须先核对该方法存在）。
 * - manifest 声明 rikka.shizuku.ShizukuProvider（官方最小声明）；多进程经 [initProcess]：
 *   主进程（provider 进程）开多进程支持并广播 binder，:py 进程 Sui 优先、否则经 provider 拉取/订阅。
 *
 * 线程纪律：run 跑在 Python 执行线程（binder 调用线程安全）；binder/授权回调到达线程不定，
 * 状态监听回调里禁止直接操作 UI（Compose snapshot state 写入是线程安全的，UI 据此刷新）。
 *
 * 安全边界：脚本调用开关默认关（[isEnabled]，文件标记 filesDir/shizuku_enabled.flag——跨进程可见，
 * 与 workspace_root.json 同模式）；开关开 + Shizuku 授权双闸门都过才执行；每次执行落审计日志
 * filesDir/logs/shizuku_audit.log（256KB 截断）+ logcat。
 */
object ShizukuBridge {

    const val PACKAGE = "moe.shizuku.privileged.api"

    /** Shizuku.requestPermission 的请求码（结果经 OnRequestPermissionResultListener 回流）。 */
    const val REQUEST_CODE = 6151

    /** 单边输出上限（字节）：超出部分丢弃但继续排空管道（防子进程写满卡死），truncated 打标。 */
    const val MAX_OUTPUT_BYTES = 256 * 1024

    /** 命令长度上限（binder 事务 ~1MB，命令应短小；大输入走文件）。 */
    const val MAX_COMMAND_CHARS = 8192

    const val MIN_TIMEOUT_MS = 1_000L

    /** 单次执行超时上限（10 分钟，与 TermuxBridge 一致）。 */
    const val MAX_TIMEOUT_MS = 600_000L

    private const val TAG = "ShizukuBridge"
    private const val ENABLED_FLAG = "shizuku_enabled.flag"
    private const val AUDIT_DIR = "logs"
    private const val AUDIT_FILE = "shizuku_audit.log"
    private const val AUDIT_MAX_BYTES = 256 * 1024

    /** 状态四态（UI 与桥 JSON 稳定词见 [stateName]）。 */
    enum class State { NOT_INSTALLED, NOT_RUNNING, NOT_AUTHORIZED, READY }

    /** 一次执行结果（exitCode 非零≠桥失败——shell 失败是数据；ok=false 只在桥/闸门层失败）。 */
    data class Result(
        val ok: Boolean,
        val stdout: String = "", val stderr: String = "",
        val exitCode: Int = -1, val truncated: Boolean = false,
        val timeout: Boolean = false, val state: String = "", val error: String = ""
    ) {
        /** 桥边界 JSON（ShizukuApi.run 直接回传给 Python）。 */
        fun toJsonObject(): JSONObject {
            val o = JSONObject()
                .put("ok", ok).put("stdout", stdout).put("stderr", stderr)
                .put("exitCode", exitCode).put("truncated", truncated)
                .put("error", error)
            if (timeout) o.put("timeout", true)
            if (state.isNotEmpty()) o.put("state", state)
            return o
        }
    }

    // ─── 状态判定（全部防御式：Shizuku 类任何异常都归一为不可用，绝不抛给调用方） ───

    /** Shizuku 应用是否安装（manifest queries 已声明包可见性）。 */
    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Throwable) {
        false
    }

    /** binder 是否活着（服务未启动/被杀 → false）。 */
    fun binderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** 服务版本过旧（pre-v11，v13 API 已不再支持）；异常按过旧处理（不可用）。 */
    fun isPreV11(): Boolean = runCatching { Shizuku.isPreV11() }.getOrDefault(true)

    /** 服务侧 uid（0=root/Sui，2000=adb shell）；取不到返回 -1。 */
    fun uid(): Int = runCatching { Shizuku.getUid() }.getOrDefault(-1)

    /** Shizuku 服务版本号；取不到返回 -1。 */
    fun serverVersion(): Int = runCatching { Shizuku.getVersion() }.getOrDefault(-1)

    /** 是否 Sui 后端（root 机的 Magisk 模块形态）。 */
    fun isSui(): Boolean = runCatching { Sui.isSui() }.getOrDefault(false)

    /** 用户是否选过「拒绝且不再询问」（true → requestPermission 无效，须引导去 Shizuku 应用内授权）。 */
    fun shouldShowRationale(): Boolean =
        runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)

    private fun selfPermissionGranted(): Boolean =
        runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) ==
            PackageManager.PERMISSION_GRANTED

    /** 状态四态：未安装 / 未运行（含服务过旧） / 未授权 / 就绪。 */
    fun state(ctx: Context): State = when {
        !isInstalled(ctx) -> State.NOT_INSTALLED
        !binderAlive() || isPreV11() -> State.NOT_RUNNING
        !selfPermissionGranted() -> State.NOT_AUTHORIZED
        else -> State.READY
    }

    /** 四态 → 稳定词（桥 JSON 协议字段，改需双端同步）。 */
    internal fun stateName(s: State): String = when (s) {
        State.NOT_INSTALLED -> "not_installed"
        State.NOT_RUNNING -> "not_running"
        State.NOT_AUTHORIZED -> "not_authorized"
        State.READY -> "ready"
    }

    // ─── 脚本调用开关（默认关；文件标记跨进程可见，UI 写 / :py 读） ───

    private fun flagFile(ctx: Context) = File(ctx.filesDir, ENABLED_FLAG)

    /** 脚本调用开关状态（默认 false=关）。 */
    fun isEnabled(ctx: Context): Boolean = runCatching { flagFile(ctx).exists() }.getOrDefault(false)

    /** 开关写（仅 UI 主进程调用；文件语义，:py 进程下次读即生效）。 */
    fun setEnabled(ctx: Context, on: Boolean) {
        runCatching {
            if (on) flagFile(ctx).writeText("1\n") else flagFile(ctx).delete()
        }
    }

    // ─── 授权申请（UI 主进程） ───

    /**
     * 向 Shizuku 申请授权弹窗。返回 true=弹窗已发出（结果经状态监听回流）；
     * false=当前不可请求（未运行/已授权/用户选了「不再询问」——后者引导去 Shizuku 应用内开启）。
     */
    fun requestPermission(): Boolean = try {
        when {
            !binderAlive() || isPreV11() -> false
            selfPermissionGranted() -> false
            shouldShowRationale() -> false
            else -> {
                Shizuku.requestPermission(REQUEST_CODE)
                true
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "requestPermission 失败", t)
        false
    }

    // ─── 进程初始化与状态监听 ───

    private val inited = AtomicBoolean(false)
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()

    /** 注册状态变化监听（binder 收发/死亡、授权结果）；回调线程不定，禁止直接操作 UI。 */
    fun addStateListener(l: () -> Unit) {
        stateListeners.addIfAbsent(l)
    }

    fun removeStateListener(l: () -> Unit) {
        stateListeners.remove(l)
    }

    private fun notifyStateChanged() {
        stateListeners.forEach { runCatching { it() } }
    }

    /**
     * 进程级初始化（Application.onCreate 两进程各调一次；幂等）。
     * 主进程=provider 进程：开多进程支持（binder 到达时广播给其他进程）；
     * :py 进程：Sui 直取 binder，否则经 provider 拉现存 binder + 订阅后续广播。
     * 全部防御式：Shizuku 缺席时静默跳过，不影响 App 启动。
     */
    fun initProcess(ctx: Context, isMainProcess: Boolean) {
        if (!inited.compareAndSet(false, true)) return
        runCatching {
            ShizukuProvider.enableMultiProcessSupport(isMainProcess)
            Shizuku.addBinderReceivedListenerSticky { notifyStateChanged() }
            Shizuku.addBinderDeadListener { notifyStateChanged() }
            Shizuku.addRequestPermissionResultListener { _, _ -> notifyStateChanged() }
            if (!isMainProcess) {
                val sui = runCatching { Sui.init(ctx.packageName) }.getOrDefault(false)
                if (!sui) ShizukuProvider.requestBinderForNonProviderProcess(ctx)
            }
        }.onFailure { Log.w(TAG, "Shizuku 初始化失败（可选能力缺席，不影响其他功能）", it) }
    }

    // ─── 命令执行 ───

    /** 命令参数校验（纯函数，JVM 单测直调）：返回错误文案，null=合法。 */
    internal fun validateCommand(cmd: String): String? = when {
        cmd.isBlank() -> "命令为空"
        cmd.length > MAX_COMMAND_CHARS -> "命令过长（>$MAX_COMMAND_CHARS 字符；大输入请落文件后引用路径）"
        cmd.indexOf('\u0000') >= 0 -> "命令含非法 NUL 字符"
        else -> null
    }

    /** 超时钳制（纯函数）：1s..10 分钟。 */
    internal fun coerceTimeoutMs(timeoutMs: Long): Long = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    /** 状态/开关 → 可操作错误文案（纯函数，桥 JSON 与 pyext 共用口径）。 */
    internal fun errorForState(s: State, enabled: Boolean): String = when {
        s == State.NOT_INSTALLED -> "未安装 Shizuku——先安装并用 ADB/无线调试启动 Shizuku（官网 shizuku.rikka.app），再到 工具 → Shizuku 完成授权"
        s == State.NOT_RUNNING -> "Shizuku 服务未运行——打开 Shizuku 应用启动服务（重启手机后需重新启动）"
        s == State.NOT_AUTHORIZED -> "未授权 PyAssist 使用 Shizuku——工具 → Shizuku → 去授权"
        !enabled -> "Shizuku 已授权但脚本调用开关未开——工具 → Shizuku 打开「允许脚本使用 Shizuku」"
        else -> ""
    }

    /** 13.1.5 的 Shizuku.newProcess 是私有静态方法（官方规划移除但仍在），反射持有；失败=null。 */
    private val newProcessMethod by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java, Array<String>::class.java, String::class.java
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    /**
     * 经 Shizuku 以 shell（uid 2000）身份执行命令（sh -c 包装），同步等结果并回收输出。
     * 双闸门：state==READY + 脚本开关开；超时 destroy 强杀并带回已收集的部分输出；
     * 单边输出上限 [MAX_OUTPUT_BYTES]（超出丢弃但排空管道，truncated 打标）。
     * 每次调用（含失败）落审计日志。调用方在后台线程（Python 执行线程）。
     */
    fun run(ctx: Context, command: String, timeoutMs: Long): Result {
        val st = state(ctx)
        if (st != State.READY) {
            return Result(ok = false, error = errorForState(st, isEnabled(ctx)), state = stateName(st))
        }
        if (!isEnabled(ctx)) {
            return Result(ok = false, error = errorForState(st, false), state = "disabled")
        }
        validateCommand(command)?.let { return Result(ok = false, error = it) }
        val timeout = coerceTimeoutMs(timeoutMs)
        val method = newProcessMethod
            ?: return Result(ok = false, error = "Shizuku API 不兼容：newProcess 反射失败（依赖版本须钉在 13.1.5）")
        val start = System.currentTimeMillis()
        val proc = try {
            method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        } catch (t: Throwable) {
            audit(ctx, command, -1, elapsed(start), "spawn_failed")
            return Result(ok = false, error = "Shizuku 拉起进程失败：${t.message ?: t.javaClass.simpleName}")
        }
        val outReader = BoundedReader(proc.inputStream, MAX_OUTPUT_BYTES)
        val errReader = BoundedReader(proc.errorStream, MAX_OUTPUT_BYTES)
        val tOut = Thread({ outReader.readAll() }, "shizuku-stdout").apply { isDaemon = true; start() }
        val tErr = Thread({ errReader.readAll() }, "shizuku-stderr").apply { isDaemon = true; start() }
        val exited = try {
            when (proc) {
                // ShizukuRemoteProcess.waitForTimeout 走服务端等待（通用 Process.waitFor 的
                // exitValue 轮询对远端进程不可靠——存活时服务端异常无法映射回 IllegalThreadStateException）
                is ShizukuRemoteProcess -> proc.waitForTimeout(timeout, TimeUnit.MILLISECONDS)
                else -> proc.waitFor(timeout, TimeUnit.MILLISECONDS)
            }
        } catch (t: Throwable) {
            runCatching { proc.destroy() }
            audit(ctx, command, -1, elapsed(start), "wait_failed")
            return Result(ok = false, error = "等待 Shizuku 进程结束异常：${t.message ?: t.javaClass.simpleName}")
        }
        if (!exited) {
            runCatching { proc.destroy() }
            tOut.join(500); tErr.join(500)
            audit(ctx, command, -1, elapsed(start), "timeout")
            return Result(
                ok = false, error = "命令超时（>${timeout / 1000}s），进程已强制终止",
                stdout = outReader.text(), stderr = errReader.text(),
                truncated = outReader.truncated || errReader.truncated, timeout = true
            )
        }
        // 进程退出后管道残余收尾（读线程正常已 EOF，join 兜底）
        tOut.join(1000); tErr.join(1000)
        val code = runCatching { proc.exitValue() }.getOrDefault(-1)
        audit(ctx, command, code, elapsed(start), null)
        return Result(
            ok = true, exitCode = code,
            stdout = outReader.text(), stderr = errReader.text(),
            truncated = outReader.truncated || errReader.truncated
        )
    }

    private fun elapsed(start: Long) = System.currentTimeMillis() - start

    private val auditLock = Any()
    private val auditDateFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    }

    /** 审计留痕（最高优先级 try/catch，绝不阻塞主路径）：单行制表符分隔，超 256KB 留尾半。 */
    private fun audit(ctx: Context, command: String, exitCode: Int, durationMs: Long, error: String?) {
        runCatching {
            val oneLine = command.replace("\n", " ").replace("\t", " ").take(200)
            Log.i(TAG, "run ${error ?: "code=$exitCode"} ms=$durationMs cmd=${oneLine.take(80)}")
            synchronized(auditLock) {
                val dir = File(ctx.filesDir, AUDIT_DIR); dir.mkdirs()
                val f = File(dir, AUDIT_FILE)
                if (f.length() > AUDIT_MAX_BYTES) {
                    val bytes = f.readBytes()
                    f.writeBytes(bytes.copyOfRange(bytes.size / 2, bytes.size))
                }
                val result = error?.let { "error=$it" } ?: "code=$exitCode"
                f.appendText("${auditDateFmt.get()?.format(Date())}\t$result\tms=$durationMs\t$oneLine\n")
            }
        }
    }

    /**
     * 有界流读取（纯逻辑，JVM 单测直调）：最多保留前 maxBytes 字节，超出丢弃但继续排空
     * （不排空子进程会因管道写满永远阻塞→超时）。UTF-8 解码（畸形字节替换）。
     */
    internal class BoundedReader(private val input: InputStream, private val maxBytes: Int) {
        @Volatile
        var truncated = false
            private set
        private val buf = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))

        fun readAll() {
            val chunk = ByteArray(8 * 1024)
            try {
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    val room = maxBytes - buf.size()
                    if (room > 0) buf.write(chunk, 0, minOf(room, n))
                    if (n > room) truncated = true
                }
            } catch (_: Throwable) {
                // 流被 destroy 关闭/对端死亡等：已收到的部分照旧可用
            }
        }

        fun text(): String = String(buf.toByteArray(), Charsets.UTF_8)
    }
}

/**
 * Python→Kotlin 桥（pyext.shizuku 经 PyAssistBridge.shizuku 访问）：只读状态 + run。
 * 调用方是 Python 执行线程（非主线程），run 同步阻塞；返回一律 JSON 字符串。
 * 开关写不暴露给 Python——「允许脚本使用」只能人在 UI 打开。
 */
class ShizukuApi(context: Context) {

    private val appCtx = context.applicationContext

    /** Python→Kotlin：状态 JSON {state,enabled,uid,version,sui}（uid/version 仅就绪时有值，否则 -1）。
     *  P1 权限沙箱：闸 `shizuku`。 */
    fun state(): String {
        PermissionGate.check("shizuku")
        return try {
            val st = ShizukuBridge.state(appCtx)
            val ready = st == ShizukuBridge.State.READY
            JSONObject().put("ok", true)
                .put("state", ShizukuBridge.stateName(st))
                .put("enabled", ShizukuBridge.isEnabled(appCtx))
                .put("uid", if (ready) ShizukuBridge.uid() else -1)
                .put("version", if (ready || st == ShizukuBridge.State.NOT_AUTHORIZED) ShizukuBridge.serverVersion() else -1)
                .put("sui", ShizukuBridge.isSui())
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("state", "not_running")
                .put("error", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    /** Python→Kotlin：执行命令（timeout 秒，桥内钳 1..600）→ 结果 JSON（见 ShizukuBridge.Result）。
     *  P1 权限沙箱：闸 `shizuku`。 */
    fun run(cmd: String, timeoutSec: Int): String {
        PermissionGate.check("shizuku")
        return try {
            ShizukuBridge.run(appCtx, cmd, timeoutSec.toLong() * 1000L).toJsonObject().toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false)
                .put("error", "Shizuku 桥异常：${t.message ?: t.javaClass.simpleName}").toString()
        }
    }
}
