package com.pyassist.data

import android.content.Context
import android.util.Log
import com.pyassist.webide.EnsureGate
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ubuntu 常驻 Python worker（upy）生命周期：worker 脚本安装（assets → rootfs）、
 * ensureWorker 幂等拉起（健康探测优先，跨进程共享同一 8899 端口实例）、死亡重起标记、
 * 本地 embedding 模型（bge-small-zh-v1.5 ONNX）一键安装。
 * App 冷启动不自动起——首次 ensureWorker 调用懒起；worker 进程归拉起它的进程托管，
 * 其它进程经健康探测直接复用（端口绑定唯一，后到者 bind 失败退出，探测兜底）。
 */
@Singleton
class UpyWorkerManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager
) {
    /** worker 运行状态快照（workerStatus/设置页展示用）。 */
    data class WorkerStatus(
        val envReady: Boolean,
        val scriptInstalled: Boolean,
        val modelInstalled: Boolean,
        val healthy: Boolean,
        val health: JSONObject?
    ) {
        /** 桥/页面共用的 JSON 形态。 */
        fun toJson(): JSONObject = JSONObject()
            .put("env_ready", envReady)
            .put("script_installed", scriptInstalled)
            .put("model_installed", modelInstalled)
            .put("healthy", healthy)
            .put("health", health ?: JSONObject.NULL)
    }

    private val rootfsDir get() = File(ctx.filesDir, "ubuntu/rootfs")
    private val scriptFile get() = File(rootfsDir, UpyWorkerCore.WORKER_SCRIPT_REL)
    private val modelDir get() = File(rootfsDir, UpyWorkerCore.MODEL_DIR_REL)

    /** 拉起门闸：并发 ensure 只 spawn 一次；进程死亡标记后下次 ensure 重放（幂等/死亡重起语义，JVM 直测 EnsureGate）。 */
    private val spawnGate = EnsureGate<String, Process>(alive = { it.isAlive })

    // ─── 安装状态探测（host 侧文件级，免起进程） ───

    /** worker 脚本已安装且与 APK 内置版一致。 */
    fun scriptInstalled(): Boolean =
        runCatching { !UpyWorkerCore.needsScriptWrite(scriptFile.readText(), readAsset(UpyWorkerCore.WORKER_ASSET)) }
            .getOrDefault(false)

    /** 本地 embedding 模型就位（model.onnx + tokenizer.json 大小精确匹配）。 */
    fun modelInstalled(): Boolean =
        File(modelDir, UpyWorkerCore.MODEL_FILE).length() == UpyWorkerCore.MODEL_SIZE &&
            File(modelDir, UpyWorkerCore.TOKENIZER_FILE).length() == UpyWorkerCore.TOKENIZER_SIZE

    /** worker 健康（GET /health 200）；[timeoutMs] 单次探测超时。 */
    fun healthOk(timeoutMs: Int = 1_000): Boolean = healthJson(timeoutMs) != null

    /** GET /health 完整响应（未就绪/超时 → null）。 */
    fun healthJson(timeoutMs: Int = 1_000): JSONObject? = runCatching {
        val conn = (URL(UpyWorkerCore.HEALTH_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
        }
        try {
            if (conn.responseCode != 200) return null
            JSONObject(conn.inputStream.readBytes().decodeToString())
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** 状态快照（设置页/桥查询；healthy 为一次 1s 实时探测）。 */
    suspend fun workerStatus(): WorkerStatus = withContext(Dispatchers.IO) {
        val health = healthJson()
        WorkerStatus(
            envReady = env.isReady(),
            scriptInstalled = scriptInstalled(),
            modelInstalled = modelInstalled(),
            healthy = health != null,
            health = health
        )
    }

    /** [workerStatus] 的桥用 JSON 形态。 */
    suspend fun statusJson(): String = workerStatus().toJson().toString()

    // ─── worker 脚本安装 ───

    /** 安装/升级 worker 脚本：assets → rootfs/root/upy_worker.py（内容一致跳过，幂等）。 */
    fun installWorkerScript() {
        installAssetScript(UpyWorkerCore.WORKER_ASSET, scriptFile)
    }

    /** 安装/升级 supervisor 模块（assets → rootfs/root/upy_supervisor.py；v1.1 worker 的同目录 import）。 */
    fun installSupervisorScript() {
        installAssetScript(UpyWorkerCore.SUPERVISOR_ASSET, File(rootfsDir, UpyWorkerCore.SUPERVISOR_SCRIPT_REL))
    }

    private fun installAssetScript(assetPath: String, dest: File) {
        val asset = readAsset(assetPath)
        val current = runCatching { dest.readText() }.getOrNull()
        if (!UpyWorkerCore.needsScriptWrite(current, asset)) return
        dest.parentFile?.mkdirs()
        dest.writeText(asset)
        Log.i(TAG, "脚本已写入 ${dest.absolutePath}")
    }

    private fun readAsset(assetPath: String): String =
        ctx.assets.open(assetPath).bufferedReader().use { it.readText() }

    // ─── 生命周期 ───

    /**
     * 保证 worker 可用（幂等）：健康探测已通直接返回；否则写脚本 → spawnInteractive 拉起 →
     * 健康轮询到就绪（[UpyWorkerCore.HEALTH_BUDGET_MS] 预算）。进程死亡标记后下次调用重起。
     * 返回 true=可用；false=环境未就绪/拉起失败/预算内未健康（失败进程摘除，下次重试）。
     */
    suspend fun ensureWorker(): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) return@withContext false
        if (healthOk()) return@withContext true   // 本进程或别的进程（:py/主进程）起的实例直接复用
        runCatching { installWorkerScript(); installSupervisorScript() }
            .onFailure { Log.e(TAG, "worker/supervisor 脚本写入失败", it) }
            .getOrNull() ?: return@withContext false
        val proc = spawnGate.ensure(WORKER_KEY) { spawnOnce() } ?: return@withContext false
        val deadline = System.currentTimeMillis() + UpyWorkerCore.HEALTH_BUDGET_MS
        while (System.currentTimeMillis() < deadline) {
            if (healthOk()) {
                Log.i(TAG, "upy worker 就绪（${UpyWorkerCore.HEALTH_URL}）")
                return@withContext true
            }
            if (!proc.isAlive) {
                // 进程死了且健康不通 = 真失败（端口冲突死亡但健康通的分支在上面已命中）
                Log.w(TAG, "upy worker 进程已退出且健康探测不通")
                spawnGate.remove(WORKER_KEY)
                return@withContext false
            }
            delay(500)
        }
        Log.w(TAG, "upy worker ${UpyWorkerCore.HEALTH_BUDGET_MS / 1000}s 内未就绪")
        false
    }

    /** 现场拉起 worker 进程（EnsureGate 保证并发只放一次）；stdout/stderr 守护线程排空（防 pipe 缓冲写满阻塞 worker）。 */
    private fun spawnOnce(): Process? {
        if (!env.isReady()) return null
        val proc = runCatching { env.spawnInteractive(UpyWorkerCore.WORKER_START_CMD) }
            .onFailure { Log.e(TAG, "upy worker 启动失败", it) }
            .getOrNull() ?: return null
        drainStream(proc.inputStream, "upy-out")
        drainStream(proc.errorStream, "upy-err")
        Log.i(TAG, "upy worker 已拉起：${UpyWorkerCore.WORKER_START_CMD}")
        return proc
    }

    /** 守护线程排空子进程流（stderr 是 worker 日志通道，转 Log.d；stdout 协议外丢弃）。 */
    private fun drainStream(stream: java.io.InputStream, tag: String) {
        Thread {
            runCatching {
                stream.bufferedReader().forEachLine { Log.d(TAG, "$tag: $it") }
            }
        }.apply { isDaemon = true; name = tag }.start()
    }

    // ─── 本地 embedding 一键安装 ───

    /**
     * 一键安装本地 embedding：pip 装 onnxruntime（900s 预算）→ 下载 model.onnx（约 95MB）与
     * tokenizer.json 到 rootfs（大小已对的缓存复用）→ 写 worker 脚本。回调语义同 [UbuntuEnvManager.install]。
     */
    suspend fun installModel(
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) {
            onLog("Ubuntu 环境未安装，请先在「Ubuntu 环境」一键安装")
            return@withContext false
        }
        onStage("安装 onnxruntime（aarch64 wheel，约 21MB）…")
        onProgress(-1)
        val code = env.runCommand(UpyWorkerCore.ONNX_INSTALL_CMD, 900_000, onLog)
        if (code != 0) {
            onLog("✗ onnxruntime 安装失败（退出码 $code）")
            return@withContext false
        }
        onLog("✓ onnxruntime 已安装")
        modelDir.mkdirs()
        val model = File(modelDir, UpyWorkerCore.MODEL_FILE)
        if (model.length() != UpyWorkerCore.MODEL_SIZE) {
            onStage("下载 bge-small-zh-v1.5 ONNX（约 95MB）…")
            onLog("下载 ${UpyWorkerCore.MODEL_FILE}…")
            runCatching {
                UbuntuEnvCore.downloadWithRetry(UpyWorkerCore.MODEL_URL, model, UpyWorkerCore.MODEL_SIZE) { done, total ->
                    onProgress(if (total > 0) (done * 100 / total).toInt() else -1)
                }
            }.onFailure {
                onLog("✗ 模型下载失败：${it.message}")
                return@withContext false
            }
            onLog("✓ 模型下载完成")
        } else {
            onLog("复用已下载的模型缓存")
        }
        val tokenizer = File(modelDir, UpyWorkerCore.TOKENIZER_FILE)
        if (tokenizer.length() != UpyWorkerCore.TOKENIZER_SIZE) {
            onStage("下载 tokenizer…")
            onLog("下载 ${UpyWorkerCore.TOKENIZER_FILE}…")
            runCatching {
                UbuntuEnvCore.downloadWithRetry(
                    UpyWorkerCore.TOKENIZER_URL, tokenizer, UpyWorkerCore.TOKENIZER_SIZE
                ) { _, _ -> }
            }.onFailure {
                onLog("✗ tokenizer 下载失败：${it.message}")
                return@withContext false
            }
            onLog("✓ tokenizer 下载完成")
        }
        installWorkerScript()
        onLog("✓ worker 脚本已就位（首次调用懒起，模型常驻内存）")
        onStage("本地 embedding 已就绪")
        true
    }

    private companion object {
        const val TAG = "UpyWorkerManager"
        const val WORKER_KEY = "upy"
    }
}
