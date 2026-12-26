package com.pyassist.data

import android.content.Context
import android.util.Log
import com.pyassist.trigger.voice.VoiceWakeService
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
 * 本地 LLM 托管生命周期：llama.cpp 二进制安装、GGUF 模型下载/删除/选择、
 * llama-server 启停（EnsureGate 幂等/死亡重起，与 UpyWorkerManager 同款）、
 * 「设为意图解析引擎」写 OpenAiProfileStore（引擎代码零改动）。
 * 当前模型选择存 state.db state_kv[llama_server]（旧 filesDir/llama_server.json 仅首次迁移只读读取；
 * rootfs 重置不丢选择语义——模型文件随 rootfs 没，但选择记录 host 侧保留便于重装后比对）；
 * App 冷启动不自动起服务（首次调用/页面手动懒起）。
 */
@Singleton
class LlamaCppManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager
) {
    /** 托管状态快照（工具页卡展示用）。 */
    data class LlamaStatus(
        val state: LlamaCppCore.LlamaState,
        val binaryInstalled: Boolean,
        val currentModel: String?,
        val downloaded: List<String>,
        val healthy: Boolean,
        val port: Int = LlamaCppCore.SERVER_PORT
    )

    private val rootfsDir get() = File(ctx.filesDir, "ubuntu/rootfs")
    private val serverBin get() = File(rootfsDir, LlamaCppCore.SERVER_BIN_REL)
    private val modelDir get() = File(rootfsDir, LlamaCppCore.MODEL_DIR_REL)
    private val flagsFile get() = StateStore.llamaServerFile(ctx)

    /** 拉起门闸：并发 ensure 只 spawn 一次；进程死亡后下次 ensure 重起。 */
    private val spawnGate = EnsureGate<String, Process>(alive = { it.isAlive })

    // ─── 状态探测（host 侧文件级，免起进程） ───

    /** llama.cpp 二进制已装（llama-server 实体在）。 */
    fun binaryInstalled(): Boolean = serverBin.isFile

    /** 已下载模型文件名列表（只收 .gguf 实体文件）。 */
    fun downloadedModels(): List<String> =
        modelDir.listFiles()?.filter { it.isFile && it.name.endsWith(".gguf") }?.map { it.name }?.sorted()
            ?: emptyList()

    /** 当前选择（记录与文件双在才算；文件被删自动清记录）。 */
    fun currentModel(): String? {
        val cur = runCatching {
            val raw = StateStore.get(ctx).getJson(StateStore.domainLlamaServer(), flagsFile, "{}")
            JSONObject(raw).optString("current").takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return if (File(modelDir, cur).isFile) cur else {
            StateStore.get(ctx).putJson(StateStore.domainLlamaServer(), "{}")
            null
        }
    }

    /** 服务健康（GET /health 200；llama-server 模型加载中回 503 → false）。 */
    fun healthOk(timeoutMs: Int = 1_000): Boolean = runCatching {
        val conn = (URL(LlamaCppCore.HEALTH_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
        }
        try {
            conn.responseCode == 200
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    /** 状态快照（一次 1s 实时探活）。 */
    suspend fun status(): LlamaStatus = withContext(Dispatchers.IO) {
        val healthy = healthOk()
        LlamaStatus(
            state = LlamaCppCore.stateOf(binaryInstalled(), currentModel(), healthy),
            binaryInstalled = binaryInstalled(),
            currentModel = currentModel(),
            downloaded = downloadedModels(),
            healthy = healthy
        )
    }

    // ─── 二进制安装 ───

    /** 安装 llama.cpp：下载 tar.gz 到 rootfs/tmp（大小已对的缓存复用）→ proot 内解压自检。 */
    suspend fun installBinary(
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) {
            onLog("Ubuntu 环境未安装，请先一键安装")
            return@withContext false
        }
        val tar = File(rootfsDir, "tmp/${LlamaCppCore.BINARY_FILE_NAME}")
        if (tar.length() != LlamaCppCore.BINARY_SIZE) {
            onStage("下载 llama.cpp（约 13MB）…")
            onLog("下载 ${LlamaCppCore.BINARY_FILE_NAME}…")
            runCatching {
                UbuntuEnvCore.downloadWithRetry(LlamaCppCore.BINARY_URL, tar, LlamaCppCore.BINARY_SIZE) { done, total ->
                    onProgress(if (total > 0) (done * 100 / total).toInt() else -1)
                }
            }.onFailure {
                onLog("✗ 下载失败：${it.message}")
                return@withContext false
            }
            onLog("✓ 下载完成")
        } else {
            onLog("复用已下载的 llama.cpp 缓存")
        }
        onStage("解压安装…")
        onProgress(-1)
        val code = env.runCommand(LlamaCppCore.INSTALL_CMD, 300_000, onLog)
        if (code != 0 || !binaryInstalled()) {
            onLog("✗ 安装失败（退出码 $code）")
            return@withContext false
        }
        onLog("✓ llama.cpp 已安装到 /usr/local/llama")
        true
    }

    // ─── 模型管理 ───

    /** 下载预设模型到 rootfs/root/models/llm/（大小已对的复用）；下完若无当前选择自动设为当前。 */
    suspend fun downloadModel(
        preset: LlamaCppCore.GgufPreset,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) {
            onLog("Ubuntu 环境未安装")
            return@withContext false
        }
        modelDir.mkdirs()
        val dest = File(modelDir, preset.fileName)
        if (dest.length() != preset.size) {
            onLog("下载 ${preset.fileName}（${preset.hint}）…")
            runCatching {
                UbuntuEnvCore.downloadWithRetry(preset.url, dest, preset.size) { done, total ->
                    onProgress(if (total > 0) (done * 100 / total).toInt() else -1)
                }
            }.onFailure {
                onLog("✗ 模型下载失败：${it.message}")
                return@withContext false
            }
            onLog("✓ ${preset.name} 下载完成")
        } else {
            onLog("复用已下载的 ${preset.fileName}")
        }
        if (currentModel() == null) setCurrent(preset.fileName)
        true
    }

    /** 删除模型文件；是当前选择则清记录（服务运行中不删——llama-server 已 mmap 句柄，删了也占空间，要求先停服是 UI 职责）。 */
    fun deleteModel(fileName: String): Boolean {
        val ok = File(modelDir, fileName).deleteRecursively()
        if (ok && currentModel() == null) {
            StateStore.get(ctx).putJson(StateStore.domainLlamaServer(), "{}")
        }
        return ok
    }

    /** 设为当前模型（文件必须在）。 */
    fun setCurrent(fileName: String): Boolean {
        if (!File(modelDir, fileName).isFile) return false
        StateStore.get(ctx).putJson(
            StateStore.domainLlamaServer(),
            JSONObject().put("current", fileName).toString()
        )
        return true
    }

    // ─── 服务启停 ───

    /**
     * 保证 llama-server 可用（幂等）：健康直接返回；否则按 prefs 当前上下文件位拉起 +
     * 健康轮询（[LlamaCppCore.HEALTH_BUDGET_MS]，模型加载完 /health 才 200）。死亡标记下次重起。
     * 健康检查失败（服务没起来）自动降一档上下文（8192→6144→4096）重写 prefs 重试一次，
     * 仍失败如实返回 false；已在 4096 无可降则直接失败。最坏等待 = 两档预算之和。
     */
    suspend fun ensureServer(): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) return@withContext false
        val model = currentModel() ?: return@withContext false
        if (!binaryInstalled()) return@withContext false
        if (healthOk()) return@withContext true
        val pref0 = ctxSizePref()
        if (attemptStart(model, pref0)) return@withContext true
        val lowered = LlamaCppCore.lowerCtxSize(pref0) ?: return@withContext false
        Log.w(TAG, "llama-server @$pref0 未就绪，降上下文到 $lowered 重写 prefs 重试一次")
        VoiceWakeService.prefs(ctx).edit().putInt(LlamaCppCore.PREF_CTX_SIZE, lowered).apply()
        stopServer()   // 清掉上一档的残留进程/门闸，再按新档 spawn
        attemptStart(model, lowered)
    }

    /** 上下文件位：prefs 读取 + 非法值回落（键 [LlamaCppCore.PREF_CTX_SIZE]，缺省 4096）。 */
    private fun ctxSizePref(): Int =
        LlamaCppCore.sanitizeCtxSize(
            VoiceWakeService.prefs(ctx).getInt(LlamaCppCore.PREF_CTX_SIZE, LlamaCppCore.DEFAULT_CTX_SIZE)
        )

    /** 单次拉起尝试：门闸 spawn + 健康轮询；进程早退/超时都清门闸并如实返回 false。 */
    private suspend fun attemptStart(model: String, ctxSize: Int): Boolean {
        val proc = spawnGate.ensure(KEY) {
            runCatching { env.spawnInteractive(LlamaCppCore.serverCommand(model, ctxSize)) }
                .onFailure { Log.e(TAG, "llama-server 启动失败", it) }
                .getOrNull()
                ?.also { proc ->
                    drainStream(proc.inputStream, "llama-out")
                    drainStream(proc.errorStream, "llama-err")
                }
        } ?: return false
        val deadline = System.currentTimeMillis() + LlamaCppCore.HEALTH_BUDGET_MS
        while (System.currentTimeMillis() < deadline) {
            if (healthOk()) {
                Log.i(TAG, "llama-server 就绪（$model @ ${LlamaCppCore.SERVER_PORT}，ctx=$ctxSize）")
                return true
            }
            if (!proc.isAlive) {
                Log.w(TAG, "llama-server 进程已退出且健康探测不通")
                spawnGate.remove(KEY)
                return false
            }
            delay(1_000)
        }
        Log.w(TAG, "llama-server ${LlamaCppCore.HEALTH_BUDGET_MS / 1000}s 内未就绪（ctx=$ctxSize）")
        return false
    }

    /** 停止服务（杀进程；幂等）。 */
    fun stopServer() {
        spawnGate.remove(KEY)?.let { runCatching { it.destroy() } }
    }

    /** 守护线程排空子进程流（llama.cpp 日志全走 stderr，转 Log.d）。 */
    private fun drainStream(stream: java.io.InputStream, tag: String) {
        Thread {
            runCatching {
                stream.bufferedReader().forEachLine { Log.d(TAG, "$tag: $it") }
            }
        }.apply { isDaemon = true; name = tag }.start()
    }

    // ─── 引擎接通 ───

    /**
     * 设为意图解析引擎：OpenAiProfileStore 写入/更新「本地 LLM（llama.cpp）」平台
     * （[LlamaCppCore.OPENAI_BASE_URL]，无 Key，model=当前模型名）并激活 + provider 归一到 openai。
     * 引擎消费链（VoiceCommandDispatcher → pyext openai_llm）读旧键零改动。返回错误文案，null=成功。
     */
    fun applyAsEngine(): String? {
        val model = currentModel() ?: return "未选择模型"
        val prefs = VoiceWakeService.prefs(ctx)
        val profile = OpenAiProfileStore.Profile(
            id = LlamaCppCore.LOCAL_PROFILE_ID,
            name = "本地 LLM（llama.cpp）",
            baseUrl = LlamaCppCore.OPENAI_BASE_URL,
            model = model.removeSuffix(".gguf"),
            apiKey = ""
        )
        val profiles = OpenAiProfileStore.load(prefs).toMutableList()
        val idx = profiles.indexOfFirst { it.id == LlamaCppCore.LOCAL_PROFILE_ID }
        if (idx >= 0) profiles[idx] = profile else profiles += profile
        OpenAiProfileStore.save(prefs, profiles, LlamaCppCore.LOCAL_PROFILE_ID)
        prefs.edit()
            .putString(VoiceWakeService.KEY_LLM_PROVIDER, VoiceWakeService.LLM_PROVIDER_OPENAI)
            .apply()
        Log.i(TAG, "已设为意图解析引擎：${profile.baseUrl}（${profile.model}）")
        return null
    }

    private companion object {
        const val TAG = "LlamaCppManager"
        const val KEY = "llamacpp"
    }
}
