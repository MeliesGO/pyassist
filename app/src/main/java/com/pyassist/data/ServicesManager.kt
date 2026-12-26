package com.pyassist.data

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 常驻服务管家（Kotlin 管理面）：经 upy worker 的 /call func=svc_* 驱动 proot 内 supervisor。
 * 调用链：本类 → UpyWorkerManager.ensureWorker（EnsureGate 幂等懒起 Ubuntu+worker，不在先拉起）
 * → 127.0.0.1:8899 HTTP JSON。管理面不出本机（worker 绑回环）；服务进程全在 proot 内。
 * 一切 suspend 函数均在 Dispatchers.IO 执行。
 */
@Singleton
class ServicesManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager,
    private val upy: UpyWorkerManager
) {
    /** 列表行数据：定义 + 运行态投影（UI 直接消费）。 */
    data class ServiceInfo(
        val name: String,
        val state: ServiceSupervisorCore.ServiceState,
        val pid: Int?,
        val uptimeS: Long,
        val consecutiveRestarts: Int,
        val totalRestarts: Int,
        val lastExitCode: Int?,
        val nextRetryInS: Int,
        val autostart: Boolean,
        val restart: String,
        val host: String,
        val cmd: String,
        val workdir: String,
        val defError: String?
    )

    private val ids = AtomicLong(1)

    /** 老版 worker 原位重载只试一次（升级残留场景，防循环 bounce）。 */
    private val bounceAttempted = AtomicBoolean(false)

    // ─── 就绪闸门 ───

    /**
     * 保证管理面可用：Ubuntu 未装 / worker 拉起失败 / worker 版本过旧（无 supervisor 角色）→ 错误文案；
     * null = 可用。老 worker（v1.0，升级残留）写新脚本后请它原位 exec 自重启加载 supervisor。
     */
    suspend fun ensureReady(): String? = withContext(Dispatchers.IO) {
        if (!env.isReady()) return@withContext "Ubuntu 环境未安装——请先到「设置 → 运行环境」一键安装"
        if (!upy.ensureWorker()) return@withContext "upy worker 拉起失败（详见 logcat UpyWorkerManager）"
        val health = upy.healthJson()
        if (health?.optBoolean("supervisor") == true) return@withContext null
        if (bounceAttempted.getAndSet(true)) {
            return@withContext "worker 缺少 supervisor 角色——请重启 App 后重试"
        }
        Log.i(TAG, "老版 worker 无 supervisor，原位 exec 自重启升级")
        runCatching { upy.installWorkerScript(); upy.installSupervisorScript() }
        runCatching { post(JSONObject().put("id", -1).put("code", SELF_RESTART_CODE), 2_000) }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            delay(500)
            if (upy.healthJson()?.optBoolean("supervisor") == true) return@withContext null
        }
        "worker 自重启后仍无 supervisor——请重启 App 后重试"
    }

    // ─── 管理操作（皆返回错误文案，null = 成功） ───

    /** 全部服务状态（含 def_error 坏定义）；管理面不可用抛 IOException（UI 收为横幅）。 */
    suspend fun listServices(): List<ServiceInfo> = withContext(Dispatchers.IO) {
        ensureReady()?.let { throw IOException(it) }
        val r = call("svc_list", JSONObject(), 10_000) as? JSONObject
            ?: throw IOException("svc_list 返回形态异常")
        val arr = r.optJSONArray("services") ?: return@withContext emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ServiceInfo(
                name = o.optString("name"),
                state = ServiceSupervisorCore.ServiceState.of(o.optString("state")),
                pid = if (o.isNull("pid")) null else o.optInt("pid"),
                uptimeS = o.optLong("uptime_s"),
                consecutiveRestarts = o.optInt("consecutive_restarts"),
                totalRestarts = o.optInt("total_restarts"),
                lastExitCode = if (o.isNull("last_exit_code")) null else o.optInt("last_exit_code"),
                nextRetryInS = o.optInt("next_retry_in_s"),
                autostart = o.optBoolean("autostart"),
                restart = o.optString("restart"),
                host = o.optString("host"),
                cmd = o.optString("cmd"),
                workdir = o.optString("workdir"),
                defError = o.optString("def_error").ifBlank { null }
            )
        }
    }

    suspend fun start(name: String): String? = action("svc_start", name)
    suspend fun stop(name: String): String? = action("svc_stop", name)
    suspend fun restart(name: String): String? = action("svc_restart", name)

    /** 删除服务（运行中先停；定义文件删除，日志保留）。 */
    suspend fun remove(name: String): String? = action("svc_remove", name)

    /**
     * 读服务定义原文（编辑对话框预填用）：直读工作区 services/<name>.json 不经 worker
     * （supervisor 也读同一文件，双写同源）；文件缺失/损坏返回 null。
     */
    suspend fun loadDef(name: String): ServiceSupervisorCore.ServiceDef? = withContext(Dispatchers.IO) {
        val f = java.io.File(WorkspaceManager.rootOf(ctx), "services/$name.json")
        runCatching { ServiceSupervisorCore.parseDef(f.readText()) }.getOrNull()
    }

    /** 日志尾 N 行（默认 200）；失败抛 IOException。 */
    suspend fun tailLog(name: String, lines: Int = 200): List<String> = withContext(Dispatchers.IO) {
        ensureReady()?.let { throw IOException(it) }
        val r = call("svc_tail_log", JSONObject().put("name", name).put("lines", lines), 10_000) as? JSONObject
            ?: throw IOException("svc_tail_log 返回形态异常")
        val arr = r.optJSONArray("lines") ?: return@withContext emptyList()
        (0 until arr.length()).map { arr.optString(it) }
    }

    /** 新建/更新服务定义（先本地校验，再交 supervisor 落盘）。 */
    suspend fun saveService(def: ServiceSupervisorCore.ServiceDef): String? = withContext(Dispatchers.IO) {
        ServiceSupervisorCore.validateDef(def)?.let { return@withContext it }
        ensureReady()?.let { return@withContext it }
        runCatching { call("svc_save", JSONObject().put("definition", JSONObject(ServiceSupervisorCore.defToJson(def))), 10_000) }
            .fold({ null }, { it.message ?: "svc_save 失败" })
    }

    /**
     * 安装预设：proot 内跑安装命令（900s，输出逐行回调）→ 成功后登记服务定义。
     * installCmd 为 null 的预设（通用一条命令）不走这里（UI 直接开新建对话框）。
     */
    suspend fun installPreset(preset: ServiceSupervisorCore.ServicePreset, onLog: (String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val cmd = preset.installCmd ?: return@withContext false
            if (!env.isReady()) {
                onLog("Ubuntu 环境未安装，请先在「设置 → 运行环境」一键安装")
                return@withContext false
            }
            val code = env.runCommand(cmd, 900_000, onLog)
            if (code != 0) {
                onLog("✗ 安装失败（退出码 $code）")
                return@withContext false
            }
            onLog("✓ 安装完成，登记服务定义…")
            val err = saveService(preset.def)
            if (err != null) {
                onLog("✗ 登记失败：$err")
                return@withContext false
            }
            onLog("✓ 已登记「${preset.def.name}」（启动后才常驻；开机自启=${preset.def.autostart}）")
            true
        }

    // ─── worker /call 客户端 ───

    private suspend fun action(func: String, name: String): String? = withContext(Dispatchers.IO) {
        ensureReady()?.let { return@withContext it }
        runCatching { call(func, JSONObject().put("name", name), 20_000) }
            .fold({ null }, { it.message ?: "$func 失败" })
    }

    /** POST /call func 调用；worker 回 ok:false 或网络异常 → IOException（信息可直接上 UI）。 */
    private fun call(func: String, params: JSONObject, timeoutMs: Int): Any? {
        val body = JSONObject()
            .put("id", ids.getAndIncrement())
            .put("func", func)
            .put("params", params)
        val resp = post(body, timeoutMs)
        if (!resp.optBoolean("ok")) {
            throw IOException(resp.optString("error").ifBlank { "worker 调用失败" })
        }
        return if (resp.isNull("result")) null else resp.opt("result")
    }

    /** POST /call 原始响应（connect/read 超时 [timeoutMs]）。 */
    private fun post(body: JSONObject, timeoutMs: Int): JSONObject {
        val conn = (URL("http://127.0.0.1:${UpyWorkerCore.WORKER_PORT}/call").openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) throw IOException("worker HTTP ${conn.responseCode}")
            return JSONObject(conn.inputStream.readBytes().decodeToString())
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val TAG = "ServicesManager"

        /** 老 worker 原位重载：exec 同命令行（磁盘脚本已换新），进程父子关系不变、端口 SO_REUSEADDR 重绑。 */
        const val SELF_RESTART_CODE =
            "import os, sys\nos.execv(sys.executable, [sys.executable] + sys.argv)"
    }
}
