package com.pyassist.trigger.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 离线语音模型管理器（Step 18）：负责 sherpa TTS（vits-melo-tts-zh_en int8）与 ASR
 * （paraformer-zh-small int8）模型文件的下载与就绪判断。模型体积大不打进 APK，
 * 首次在设置页下载到 filesDir/models/<id>/；按文件逐个下载（HuggingFace 镜像站优先，
 * 官网兜底），单文件落盘前写 .part，下完校验大小再改名。
 *
 * 线程纪律：download() 是 suspend 函数，内部全程 Dispatchers.IO；状态经 StateFlow 暴露给 UI。
 */
object VoiceModelManager {

    /** 模型描述。markerFiles 全部存在即视为就绪。 */
    data class ModelSpec(
        val id: String,
        val displayName: String,
        val approxSizeMb: Int,
        /** HuggingFace 仓库路径（csukuangfj/...）。 */
        val repo: String,
        /** 需要下载的仓库内文件（相对路径）。 */
        val files: List<String>,
        val markerFiles: List<String>
    )

    /** 下载状态。 */
    data class ModelState(
        val downloading: Boolean = false,
        val progress: Float = 0f,
        val error: String? = null
    )

    val TTS = ModelSpec(
        id = "tts",
        displayName = "本地播报模型（vits-melo-tts-zh_en int8）",
        approxSizeMb = 60,
        repo = "csukuangfj/vits-melo-tts-zh_en",
        files = listOf(
            "model.int8.onnx", "lexicon.txt", "tokens.txt",
            "date.fst", "new_heteronym.fst", "number.fst", "phone.fst",
            "dict/hmm_model.utf8", "dict/idf.utf8", "dict/jieba.dict.utf8",
            "dict/stop_words.utf8", "dict/user.dict.utf8",
            "dict/pos_dict/char_state_tab.utf8", "dict/pos_dict/prob_emit.utf8",
            "dict/pos_dict/prob_start.utf8", "dict/pos_dict/prob_trans.utf8"
        ),
        markerFiles = listOf("model.int8.onnx", "tokens.txt", "lexicon.txt")
    )

    val ASR = ModelSpec(
        id = "asr",
        displayName = "离线识别模型（paraformer-zh-small int8）",
        approxSizeMb = 78,
        repo = "csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09",
        files = listOf("model.int8.onnx", "tokens.txt"),
        markerFiles = listOf("model.int8.onnx", "tokens.txt")
    )

    val ALL = listOf(TTS, ASR)

    /** 下载镜像（按序回退）。 */
    private val MIRRORS = listOf("https://hf-mirror.com", "https://huggingface.co")

    private val states = HashMap<String, MutableStateFlow<ModelState>>()

    init {
        ALL.forEach { states[it.id] = MutableStateFlow(ModelState()) }
    }

    fun state(id: String) = states.getValue(id).asStateFlow()

    /** 模型目录（filesDir/models/<id>）。 */
    fun modelDir(context: Context, id: String): File = File(context.filesDir, "models/$id")

    /** 模型是否已就绪（marker 文件全在）。 */
    fun isReady(context: Context, id: String): Boolean {
        val spec = ALL.first { it.id == id }
        val dir = modelDir(context, id)
        return spec.markerFiles.all { File(dir, it).exists() }
    }

    /**
     * 下载模型全部文件（幂等；已在下载直接返回）。失败写 error 状态，可再次调用重试。
     * 单文件：镜像按序尝试 → 下完校验 Content-Length → .part 改名正式文件。
     */
    suspend fun download(context: Context, id: String) = withContext(Dispatchers.IO) {
        val spec = ALL.first { it.id == id }
        val flow = states.getValue(id)
        if (flow.value.downloading) return@withContext
        flow.value = ModelState(downloading = true, progress = 0f)
        try {
            val dir = modelDir(context, id).apply { mkdirs() }
            spec.files.forEachIndexed { index, rel ->
                val target = File(dir, rel)
                if (target.exists() && target.length() > 0) {
                    // 已存在的文件跳过（断点续下：上次下到一半的是 .part，正式文件视为完成）
                    flow.value = ModelState(downloading = true, progress = index.toFloat() / spec.files.size)
                    return@forEachIndexed
                }
                target.parentFile?.mkdirs()
                var lastError: Throwable? = null
                var ok = false
                for (mirror in MIRRORS) {
                    try {
                        fetch("$mirror/${spec.repo}/resolve/main/$rel", File(dir, "$rel.part"), target)
                        ok = true
                        break
                    } catch (t: Throwable) {
                        Log.w(TAG, "下载失败换镜像: $mirror/$rel", t)
                        lastError = t
                    }
                }
                if (!ok) throw lastError ?: IllegalStateException("无可用镜像")
                flow.value = ModelState(downloading = true, progress = (index + 1).toFloat() / spec.files.size)
            }
            if (!isReady(context, id)) throw IllegalStateException("下载完成但模型文件缺失")
            flow.value = ModelState()
            Log.i(TAG, "模型就绪: ${spec.id} → $dir")
        } catch (t: Throwable) {
            Log.e(TAG, "模型下载失败: ${spec.id}", t)
            flow.value = ModelState(error = t.message ?: t.javaClass.simpleName)
        }
    }

    /** 流式下载单文件到 .part 再改名；大小与 Content-Length 不符判失败。 */
    private fun fetch(url: String, part: File, target: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.connect()
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val expected = conn.contentLength.toLong()
            conn.inputStream.use { input ->
                part.outputStream().use { output -> input.copyTo(output) }
            }
            val got = part.length()
            if (expected > 0 && got != expected) {
                part.delete()
                throw IllegalStateException("大小不符（$got / $expected 字节）")
            }
            if (!part.renameTo(target)) {
                part.delete()
                throw IllegalStateException("落盘改名失败")
            }
        } finally {
            conn.disconnect()
        }
    }

    private const val TAG = "VoiceModelManager"
}
