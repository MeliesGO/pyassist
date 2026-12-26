package com.pyassist.api

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.pyassist.trigger.voice.VoiceModelManager
import com.pyassist.trigger.voice.VoiceWakeService
import java.io.File

/**
 * Python→Kotlin：sherpa-ONNX 本地 TTS（Step 18，vits-melo-tts-zh_en，完全离线）。
 * 运行在 :py 进程执行线程（允许阻塞）；模型在 :py 进程级缓存（COMPANION 单例），
 * 同进程内多次合成只加载一次。
 *
 * 模型不打进 APK：设置页下载到 filesDir/models/tts/（见 VoiceModelManager）。
 */
class LocalTtsApi(private val context: Context) {

    /** Python→Kotlin：本地模型是否已下载就绪。 */
    fun isReady(): Boolean = VoiceModelManager.isReady(context, VoiceModelManager.TTS.id)

    /**
     * Python→Kotlin：合成文本到 wav 文件（播放复用 SoundApi）。
     * @return true 合成成功；false 模型未就绪/合成失败
     */
    @Synchronized
    fun synthesize(text: String, outPath: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val tts = getOrCreate() ?: return false
        return try {
            val t0 = System.currentTimeMillis()
            val audio = tts.generate(t, 0, 1.0f)
            if (audio.samples.isEmpty()) {
                Log.w(TAG, "合成结果为空")
                false
            } else {
                val ok = audio.save(outPath)
                Log.i(
                    TAG,
                    "合成完成: ${audio.samples.size} 采样 @${audio.sampleRate}Hz，耗时 ${System.currentTimeMillis() - t0}ms"
                )
                // LRU 时间戳：军港配额按最久未访问淘汰，合成成功即视为使用（voice:tts 键，ModelManager 同键读取）
                if (ok) runCatching {
                    VoiceWakeService.prefs(context).edit()
                        .putLong(com.pyassist.data.ModelQuota.PREFS_LAST_USED_PREFIX + VoiceModelManager.TTS.id, System.currentTimeMillis())
                        .apply()
                }
                ok
            }
        } catch (t2: Throwable) {
            Log.e(TAG, "合成失败", t2)
            false
        }
    }

    /** 懒加载并缓存 TTS 引擎（模型 159MB，加载需数秒，只第一次慢）。 */
    private fun getOrCreate(): OfflineTts? {
        cached?.let { return it }
        if (!isReady()) {
            Log.w(TAG, "本地 TTS 模型未下载")
            return null
        }
        return try {
            val t0 = System.currentTimeMillis()
            val dir = VoiceModelManager.modelDir(context, VoiceModelManager.TTS.id).absolutePath
            val dictDir = File(dir, "dict")
            val espeakDir = File(dir, "espeak-ng-data")
            // 规则 FST（数字/日期/多音字归一化）在仓库顶层，存在才挂上
            val ruleFsts = listOf("date.fst", "new_heteronym.fst", "number.fst", "phone.fst")
                .map { File(dir, it) }
                .filter { it.exists() }
                .joinToString(",") { it.absolutePath }
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = "$dir/model.int8.onnx",
                        lexicon = "$dir/lexicon.txt",
                        tokens = "$dir/tokens.txt",
                        dataDir = if (espeakDir.isDirectory) espeakDir.absolutePath else "",
                        dictDir = if (dictDir.isDirectory) dictDir.absolutePath else ""
                    ),
                    numThreads = 2,
                    provider = "cpu",
                    debug = false
                ),
                ruleFsts = ruleFsts,
                maxNumSentences = 2
            )
            val tts = OfflineTts(assetManager = null, config = config)
            cached = tts
            Log.i(TAG, "本地 TTS 模型已加载（${System.currentTimeMillis() - t0}ms，采样率 ${tts.sampleRate()}）")
            tts
        } catch (t: Throwable) {
            Log.e(TAG, "本地 TTS 模型加载失败", t)
            null
        }
    }

    private companion object {
        const val TAG = "LocalTtsApi"

        /** :py 进程级缓存的 TTS 引擎（进程内多次脚本运行复用，避免每次重载 159MB 模型）。 */
        @Volatile
        var cached: OfflineTts? = null
    }
}
