package com.pyassist.trigger.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import kotlin.math.abs

/**
 * sherpa-ONNX 离线 ASR（Step 18，paraformer-zh-small int8，完全离线）：唤醒后的指令捕获
 * 与 voice.ask 应答捕获用它替代系统 SpeechRecognizer——录一段（能量 VAD 判结尾）→
 * 整段送 OfflineRecognizer 解码 → 返回文本。
 *
 * 线程纪律：captureOnce 阻塞（录音 + CPU 推理），必须在非主线程调用；模型主进程级缓存。
 * 模型不打进 APK：设置页下载到 filesDir/models/asr/（见 VoiceModelManager）。
 */
class OfflineAsrEngine(private val context: Context) {

    /**
     * 录一段语音并识别（阻塞）。能量 VAD：检测到语音开始后，连续 [silenceMs] 低能量判结束；
     * 最长录 [maxMs]；[abort] 返回 true 立即收尾（服务销毁时快速释放麦克风）。
     * 返回值可能为空串（没听到/识别失败）。
     */
    fun captureOnce(maxMs: Int, silenceMs: Int = SILENCE_END_MS, abort: () -> Boolean = { false }): String {
        val recognizer = getOrCreate() ?: return ""
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            // 与 KWS 同理用 MIC：不要硬件回声消除
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_SAMPLES * 8)
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord 创建失败", t)
            return ""
        }
        val pcm = ArrayList<Short>(SAMPLE_RATE * maxMs / 1000)
        try {
            record.startRecording()
            val chunk = ShortArray(CHUNK_SAMPLES)
            val deadline = System.currentTimeMillis() + maxMs
            var speechStarted = false
            var silentChunks = 0
            val silenceChunksNeeded = silenceMs / (CHUNK_SAMPLES * 1000 / SAMPLE_RATE)
            while (System.currentTimeMillis() < deadline && !abort()) {
                val n = record.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                var peak = 0
                for (i in 0 until n) {
                    val v = abs(chunk[i].toInt())
                    if (v > peak) peak = v
                    pcm.add(chunk[i])
                }
                if (peak > SPEECH_PEAK_THRESHOLD) {
                    speechStarted = true
                    silentChunks = 0
                } else if (speechStarted) {
                    if (++silentChunks >= silenceChunksNeeded) break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "离线识别录音异常", t)
        } finally {
            try {
                record.stop()
            } catch (_: Throwable) {
            }
            record.release()
        }
        if (pcm.isEmpty()) {
            Log.i(TAG, "离线识别：未采到音频")
            return ""
        }
        val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
        return decode(recognizer, samples)
    }

    private fun decode(recognizer: OfflineRecognizer, samples: FloatArray): String {
        return try {
            val t0 = System.currentTimeMillis()
            // 注意用无参 createStream()：paraformer 不支持上下文偏置，传空串（即使是 ""）
            // 会走 contextual biasing 路径直接 native 崩溃杀进程（真机实测）
            val stream = recognizer.createStream()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            val text = recognizer.getResult(stream).text.trim()
            stream.release()
            Log.i(TAG, "离线识别完成（${samples.size / SAMPLE_RATE}s 音频，耗时 ${System.currentTimeMillis() - t0}ms）：$text")
            text
        } catch (t: Throwable) {
            Log.e(TAG, "离线识别解码失败", t)
            ""
        }
    }

    /** 懒加载并缓存识别器（模型 74MB，加载需一两秒，只第一次慢）。 */
    @Synchronized
    private fun getOrCreate(): OfflineRecognizer? {
        cached?.let { return it }
        if (!isModelReady(context)) {
            Log.w(TAG, "离线 ASR 模型未下载")
            return null
        }
        return try {
            val dir = VoiceModelManager.modelDir(context, VoiceModelManager.ASR.id).absolutePath
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(model = "$dir/model.int8.onnx"),
                    tokens = "$dir/tokens.txt",
                    numThreads = 2,
                    provider = "cpu",
                    debug = false
                )
            )
            val r = OfflineRecognizer(assetManager = null, config = config)
            cached = r
            Log.i(TAG, "离线 ASR 模型已加载")
            r
        } catch (t: Throwable) {
            Log.e(TAG, "离线 ASR 模型加载失败", t)
            null
        }
    }

    companion object {
        private const val TAG = "OfflineAsrEngine"
        private const val SAMPLE_RATE = 16000

        /** 每次读的采样点数（100ms）。 */
        private const val CHUNK_SAMPLES = 1600

        /** 判定「开始说话」的峰值电平门槛（PCM16 振幅）。 */
        private const val SPEECH_PEAK_THRESHOLD = 800

        /** 说完判结束的连续静音时长（毫秒）。 */
        private const val SILENCE_END_MS = 1200

        /** 主进程级缓存的识别器。 */
        @Volatile
        private var cached: OfflineRecognizer? = null

        fun isModelReady(context: Context): Boolean = VoiceModelManager.isReady(context, VoiceModelManager.ASR.id)

        /**
         * 离线自检（无声）：用内置「伊迪丝」测试音频（assets/kws/test_wake.wav）直接解码，
         * 验证模型+JNI 链路在设备上可用。调用线程需非主线程；返回中文结果描述。
         */
        fun selfTest(context: Context): String {
            return try {
                if (!isModelReady(context)) return "模型未下载，请先在设置页下载离线识别模型"
                val engine = OfflineAsrEngine(context)
                val recognizer = engine.getOrCreate() ?: return "模型加载失败"
                val bytes = context.assets.open("kws/test_wake.wav").readBytes()
                val dataOffset = 44
                val count = (bytes.size - dataOffset) / 2
                val samples = FloatArray(count) { j ->
                    val lo = bytes[dataOffset + j * 2].toInt() and 0xFF
                    val hi = bytes[dataOffset + j * 2 + 1].toInt()
                    ((hi shl 8) or lo).toShort() / 32768f
                }
                val text = engine.decode(recognizer, samples)
                if (text.isNotEmpty()) "自检通过：识别为「$text」" else "自检失败：解码结果为空"
            } catch (t: Throwable) {
                Log.e(TAG, "ASR 自检异常", t)
                "自检异常：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }
}
