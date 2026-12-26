package com.pyassist.data

import android.content.Context
import android.util.Log
import com.pyassist.trigger.voice.VoiceModelManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 小模型舰队军港（@Singleton，主进程）：assets/models.json 清单统管 TTS/ASR/LLM/VLM 四族模型。
 *
 * 三类落地路径：
 * - voice:*（tts/asr）→ 委派 VoiceModelManager（filesDir/models/<voiceId>/，sherpa 接线方）；
 * - llamacpp → 委派 LlamaCppManager（Ubuntu rootfs /root/models/llm/，llama-server 接线方）；
 * - 无 delegate → 自管下载（HttpURLConnection + Range 断点续传 + .part 落盘，filesDir/models/<族>/<id>/）。
 *
 * 配额纪律（ModelQuota）：下载前「已装总量 + 新模型」超 6GB 时不下载，返回 NeedSpace 候选
 * （LRU 最久未访问在前），设置页弹确认让用户逐个删，不自动删。
 * 进度统一暴露 progress: StateFlow<Map<模型id, 百分比>>（voice 族镜像自 VoiceModelManager）。
 *
 * 线程纪律：download()/usedBytes() 全程 Dispatchers.IO；状态经 StateFlow 回 UI。
 */
@Singleton
class ModelManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val llama: LlamaCppManager
) {

    /** 模型就绪状态。 */
    enum class ModelStatus { NOT_DOWNLOADED, DOWNLOADING, READY }

    /** 删除候选（NeedSpace 弹窗用）：id/display 来自清单，bytes 实际占用，lastUsedAt 最近使用时间戳。 */
    data class EvictionCandidate(val id: String, val display: String, val bytes: Long, val lastUsedAt: Long)

    /** download() 结果：Ok=已就绪或已派发；NeedSpace=超配额，带 LRU 删除候选；Failed=失败文案。 */
    sealed interface DownloadResult {
        data object Ok : DownloadResult
        data class NeedSpace(val candidates: List<EvictionCandidate>) : DownloadResult
        data class Failed(val message: String) : DownloadResult
    }

    /** 清单（首次访问时解析 assets/models.json；解析错误直接抛，assets 打包问题首次使用即暴露）。 */
    private val entries by lazy {
        ModelManifest.parse(ctx.assets.open(ASSETS_PATH).bufferedReader().use { it.readText() })
    }

    private val prefs get() = VoiceWakeService.prefs(ctx)

    private val _progress = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** 下载进度（模型 id → 0..100）；未在下载的模型不进图。 */
    val progress: StateFlow<Map<String, Int>> = _progress.asStateFlow()

    /** 自管/llama 下载的任务表（取消用）；voice 族的取消 VoiceModelManager 不支持，不设取消钮。 */
    private val jobs = ConcurrentHashMap<String, Job>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // voice 族（tts/asr）进度镜像进统一进度图：VoiceModelManager.state 变化即映射百分比
        entries.filter { it.delegate.startsWith(DELEGATE_VOICE) }.forEach { entry ->
            val voiceId = entry.delegate.removePrefix(DELEGATE_VOICE)
            scope.launch {
                VoiceModelManager.state(voiceId).collect { s ->
                    _progress.update { map ->
                        if (s.downloading) map + (entry.id to (s.progress * 100).toInt().coerceIn(0, 99))
                        else map - entry.id
                    }
                }
            }
        }
    }

    /** 全舰队清单（assets/models.json）。 */
    fun manifest(): List<ModelManifest.ModelEntry> = entries

    /** 模型状态：READY=接线方判定就绪；DOWNLOADING=在途（含 voice 镜像进度态）。 */
    fun statusOf(id: String): ModelStatus {
        val entry = entries.firstOrNull { it.id == id } ?: return ModelStatus.NOT_DOWNLOADED
        return when {
            isReady(entry) -> ModelStatus.READY
            isDownloading(entry) -> ModelStatus.DOWNLOADING
            else -> ModelStatus.NOT_DOWNLOADED
        }
    }

    /** 模型区当前已用字节（filesDir/models/ 与 Ubuntu rootfs LLM 目录之和，只算 READY 项的实际占用）。 */
    fun usedBytes(): Long = accountedInstalled().sumOf { it.bytes }

    /** 下载：配额闸门 → 按 delegate 派发。幂等（READY/DOWNLOADING 直接 Ok）。 */
    suspend fun download(id: String): DownloadResult = withContext(Dispatchers.IO) {
        val entry = entries.firstOrNull { it.id == id }
            ?: return@withContext DownloadResult.Failed("清单里不存在模型: $id")
        if (isReady(entry)) return@withContext DownloadResult.Ok
        if (isDownloading(entry)) return@withContext DownloadResult.Ok
        if (!entry.wired) return@withContext DownloadResult.Failed("该型号未接线，暂不可下载")

        // 配额闸门：先算 LRU 候选，超了不下载、交设置页弹确认删旧
        val candidates = ModelQuota.evictionCandidates(accountedInstalled(), entry.sizeBytes)
        if (candidates.isNotEmpty()) {
            return@withContext DownloadResult.NeedSpace(candidates.map { c ->
                EvictionCandidate(c.id, entries.displayOf(c.id), c.bytes, c.lastUsedAt)
            })
        }

        when {
            entry.delegate.startsWith(DELEGATE_VOICE) -> {
                val voiceId = entry.delegate.removePrefix(DELEGATE_VOICE)
                VoiceModelManager.download(ctx, voiceId)
                val err = VoiceModelManager.state(voiceId).value.error
                if (err != null) DownloadResult.Failed(err) else {
                    markUsed(id)
                    DownloadResult.Ok
                }
            }
            entry.delegate == DELEGATE_LLAMACPP -> downloadLlama(entry)
            entry.files.isEmpty() -> DownloadResult.Failed("该型号缺少文件清单，暂不可下载")
            else -> downloadOwn(entry)
        }
    }

    /** 取消下载：仅自管/llama 路径可取消；voice 族不支持取消（委派管理器无此语义）。 */
    fun cancel(id: String) {
        val entry = entries.firstOrNull { it.id == id } ?: return
        if (entry.delegate.startsWith(DELEGATE_VOICE)) return
        jobs.remove(id)?.cancel()
        _progress.update { it - id }
    }

    /**
     * 删除模型文件；在途下载先取消。llama 路径走 LlamaCppManager（顺带清当前选择记录），
     * 其余直接删目录/文件。返回是否删到了东西。
     */
    fun delete(id: String): Boolean {
        val entry = entries.firstOrNull { it.id == id } ?: return false
        jobs.remove(id)?.cancel()
        _progress.update { it - id }
        val ok = when {
            entry.delegate.startsWith(DELEGATE_VOICE) ->
                modelDirOf(entry).deleteRecursively()
            entry.delegate == DELEGATE_LLAMACPP -> {
                val fileName = entry.files.firstOrNull()?.path ?: return false
                llama.deleteModel(fileName)
            }
            else -> modelDirOf(entry).deleteRecursively()
        }
        prefs.edit().remove(lastUsedKey(entry)).apply()
        Log.i(TAG, "模型已删除: $id (ok=$ok)")
        return ok
    }

    /** 记录模型被使用（LRU 时间戳）；voice 族按 voiceId 记（LocalTtsApi 合成成功也戳同一键）。 */
    fun markUsed(id: String) {
        val entry = entries.firstOrNull { it.id == id } ?: return
        prefs.edit().putLong(lastUsedKey(entry), System.currentTimeMillis()).apply()
    }

    /** LRU 账单的 lastUsed 时间戳（显示用；0=从未记录，按最旧对待）。 */
    fun lastUsedAt(id: String): Long {
        val entry = entries.firstOrNull { it.id == id } ?: return 0L
        return prefs.getLong(lastUsedKey(entry), 0L)
    }

    // ─── 内部 ───

    /** 就绪判定：delegate → 接线方；自管 → files 全部落盘（.part 不算）。 */
    private fun isReady(entry: ModelManifest.ModelEntry): Boolean = when {
        entry.delegate.startsWith(DELEGATE_VOICE) ->
            VoiceModelManager.isReady(ctx, entry.delegate.removePrefix(DELEGATE_VOICE))
        entry.delegate == DELEGATE_LLAMACPP ->
            llamaModelFile(entry)?.isFile == true
        else -> entry.files.isNotEmpty() && entry.files.all { File(modelDirOf(entry), it.path).isFile }
    }

    private fun isDownloading(entry: ModelManifest.ModelEntry): Boolean =
        jobs.containsKey(entry.id) ||
            (entry.delegate.startsWith(DELEGATE_VOICE) &&
                VoiceModelManager.state(entry.delegate.removePrefix(DELEGATE_VOICE)).value.downloading)

    /** LRU 账单：已装（READY）模型一行一条（id=清单 id，删除/显示直接对回条目），bytes 取实际占用。 */
    private fun accountedInstalled(): List<ModelQuota.Accounted> =
        entries.filter { isReady(it) }.map { entry ->
            ModelQuota.Accounted(entry.id, actualBytes(entry), lastUsedAt(entry.id))
        }

    private fun List<ModelManifest.ModelEntry>.displayOf(id: String): String =
        firstOrNull { it.id == id }?.display ?: id

    /** lastUsed 的 prefs 键：voice 族与 LocalTtsApi/未来接线方共用 voiceId 键。 */
    private fun lastUsedKey(entry: ModelManifest.ModelEntry): String = when {
        entry.delegate.startsWith(DELEGATE_VOICE) ->
            ModelQuota.PREFS_LAST_USED_PREFIX + entry.delegate.removePrefix(DELEGATE_VOICE)
        else -> ModelQuota.PREFS_LAST_USED_PREFIX + entry.id
    }

    /** 模型落点：voice → filesDir/models/<voiceId>；llama → rootfs root/models/llm；自管 → filesDir/models/<族>/<id>。 */
    private fun modelDirOf(entry: ModelManifest.ModelEntry): File = when {
        entry.delegate.startsWith(DELEGATE_VOICE) ->
            File(ctx.filesDir, "models/${entry.delegate.removePrefix(DELEGATE_VOICE)}")
        entry.delegate == DELEGATE_LLAMACPP ->
            File(ctx.filesDir, "ubuntu/rootfs/${LlamaCppCore.MODEL_DIR_REL}")
        else -> File(ctx.filesDir, "models/${entry.family}/${entry.id}")
    }

    private fun llamaModelFile(entry: ModelManifest.ModelEntry): File? =
        entry.files.firstOrNull()?.path?.let { File(modelDirOf(entry), it) }

    /** 实际占用：voice/自管 → 目录递归和；llama → 单文件长度。 */
    private fun actualBytes(entry: ModelManifest.ModelEntry): Long = when {
        entry.delegate == DELEGATE_LLAMACPP -> llamaModelFile(entry)?.length() ?: 0L
        else -> dirSize(modelDirOf(entry))
    }

    private fun dirSize(dir: File): Long =
        if (!dir.isDirectory) 0L
        else dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** llama.cpp 路径：按 fileName 对到 LlamaCppCore 预设，进度回调写统一进度图。 */
    private suspend fun downloadLlama(entry: ModelManifest.ModelEntry): DownloadResult {
        val fileName = entry.files.firstOrNull()?.path
            ?: return DownloadResult.Failed("该型号缺少文件清单，暂不可下载")
        val preset = LlamaCppCore.MODEL_PRESETS.firstOrNull { it.fileName == fileName }
            ?: return DownloadResult.Failed("该型号不在 llama.cpp 预设表: $fileName")
        val job = scope.launch(Dispatchers.IO) {
            val ok = llama.downloadModel(
                preset,
                onProgress = { pct -> _progress.update { it + (entry.id to pct.coerceIn(0, 99)) } },
                onLog = { line -> Log.i(TAG, "llama 下载: $line") }
            )
            _progress.update { it - entry.id }
            jobs.remove(entry.id)
            if (ok) markUsed(entry.id)
        }
        jobs[entry.id] = job
        return DownloadResult.Ok
    }

    /**
     * 自管下载（Range 断点续传）：逐文件 .part 落盘 → 完成校验（sha256 可选）→ 改名正式文件；
     * 单镜像失败重试 [MIRROR_RETRY] 次后换 fallback 镜像。进度按「已下字节/清单体积」聚合。
     */
    private suspend fun downloadOwn(entry: ModelManifest.ModelEntry): DownloadResult {
        val dir = modelDirOf(entry).apply { mkdirs() }
        val job = scope.launch(Dispatchers.IO) {
            try {
                entry.files.forEachIndexed { index, file ->
                    val target = File(dir, file.path)
                    if (target.isFile && target.length() > 0) {
                        reportOwnProgress(entry, index, target.length())
                        return@forEachIndexed
                    }
                    target.parentFile?.mkdirs()
                    val part = File(dir, "${file.path}.part")
                    fetchWithResume(file, part, target) { done ->
                        reportOwnProgress(entry, index, done)
                    }
                    if (file.sha256.isNotBlank() && !sha256Matches(target, file.sha256)) {
                        target.delete()
                        throw IllegalStateException("${file.path} sha256 校验失败")
                    }
                }
                if (!isReady(entry)) throw IllegalStateException("下载完成但模型文件缺失")
                markUsed(entry.id)
                Log.i(TAG, "模型就绪: ${entry.id} → $dir")
            } catch (t: Throwable) {
                Log.e(TAG, "模型下载失败: ${entry.id}", t)
            } finally {
                _progress.update { it - entry.id }
                jobs.remove(entry.id)
            }
        }
        jobs[entry.id] = job
        return DownloadResult.Ok
    }

    /** 自管进度：前面文件按完整计，当前文件按已下字节计，分母=清单 sizeBytes。 */
    private fun reportOwnProgress(entry: ModelManifest.ModelEntry, fileIndex: Int, currentFileDone: Long) {
        if (entry.sizeBytes <= 0) return
        val doneBefore = entry.files.take(fileIndex).sumOf { File(modelDirOf(entry), it.path).length() }
        val pct = ((doneBefore + currentFileDone) * 100 / entry.sizeBytes).toInt()
        _progress.update { it + (entry.id to pct.coerceIn(0, 99)) }
    }

    /**
     * 单文件下载（支持断点续传）：.part 已存在则带 Range 头续传（206 追加）；
     * 服务器回 200（不支持 Range）则清空 .part 重下。镜像按序回退，单镜像连试 [MIRROR_RETRY] 次。
     */
    private fun fetchWithResume(
        file: ModelManifest.ModelFile,
        part: File,
        target: File,
        onProgress: (doneBytesOfCurrentFile: Long) -> Unit
    ) {
        val urls = listOf(file.urlPrimary, file.urlFallback).filter { it.isNotBlank() }.distinct()
        var lastError: Throwable? = null
        for (url in urls) {
            var attempt = 0
            while (attempt < MIRROR_RETRY) {
                attempt++
                try {
                    fetchOnce(url, part, onProgress)
                    if (!part.renameTo(target)) {
                        part.delete()
                        throw IllegalStateException("落盘改名失败: ${file.path}")
                    }
                    lastError = null
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "下载重试($attempt/$MIRROR_RETRY): $url", t)
                    lastError = t
                }
            }
            if (lastError == null) return
        }
        throw lastError ?: IllegalStateException("无可用镜像: ${file.path}")
    }

    /** 一次 HTTP 拉取：Range 续传 → 追加写 .part；全程校验取消点。 */
    private fun fetchOnce(url: String, part: File, onProgress: (Long) -> Unit) {
        val resumeAt = if (part.isFile) part.length() else 0L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (resumeAt > 0) setRequestProperty("Range", "bytes=$resumeAt-")
        }
        conn.connect()
        try {
            val code = conn.responseCode
            val append = when {
                code == HttpURLConnection.HTTP_PARTIAL -> true
                code == HttpURLConnection.HTTP_OK && resumeAt > 0 -> {
                    // 服务器忽略 Range 回 200：清空 .part 从头下
                    part.delete()
                    false
                }
                code in 200..299 -> false
                else -> throw IllegalStateException("HTTP $code")
            }
            part.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        onProgress(part.length())
                    }
                }
            }
            Log.i(TAG, "文件下完: ${part.name}（续传=${append && resumeAt > 0}，${part.length()} 字节）")
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Matches(file: File, expected: String): Boolean = runCatching {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        digest.joinToString("") { "%02x".format(it) } == expected.lowercase()
    }.getOrDefault(false)

    private companion object {
        const val TAG = "ModelManager"
        const val ASSETS_PATH = "models.json"
        const val DELEGATE_VOICE = "voice:"
        const val DELEGATE_LLAMACPP = "llamacpp"

        /** 单镜像失败重试次数（之后换 fallback 镜像）。 */
        const val MIRROR_RETRY = 2

        /** 下载缓冲区。 */
        const val BUFFER_SIZE = 64 * 1024
    }
}
