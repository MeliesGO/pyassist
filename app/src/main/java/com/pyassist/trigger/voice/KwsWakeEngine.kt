package com.pyassist.trigger.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * sherpa-ONNX KWS 离线唤醒引擎（Step 16）：AudioRecord 采 16kHz 单声道喂 KeywordSpotter
 * 流式检出关键词（模型 3.3M int8，完全离线、零网络、零账号）。
 *
 * 职责边界：只做「常开监听唤醒词」；唤醒后的指令识别仍交回 SpeechRecognizer 单发捕获
 * （KWS 检出 → stop → 服务起 SpeechRecognizer 收一句指令 → 完事恢复 KWS）。
 *
 * 线程纪律：音频读取与推理都在专用守护线程 loop()（阻塞读 + CPU 推理，禁止主线程）；
 * 检出回调 onWake 直接运行在 KWS 线程，调用方负责切主线程。
 */
class KwsWakeEngine(
    private val context: Context,
    private val onWake: (keyword: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    /** 模型目录（assets/kws → filesDir/kws，sherpa 需要真实文件路径）。 */
    private fun modelDir(): File = File(context.filesDir, "kws")

    /** 模型是否已就绪（filesDir 或 assets 有一个就位即可——启动时会自动释放）。 */
    fun isModelReady(): Boolean = isModelReady(context)

    /** 启动监听（幂等）。 */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ loop() }, "kws-wake").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "KWS 引擎已启动")
    }

    /** 停止监听（幂等；最多等一个读块周期）。 */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            thread?.join(300)
        } catch (_: InterruptedException) {
        }
        thread = null
        Log.i(TAG, "KWS 引擎已停止")
    }

    private fun loop() {
        // 模型释放：assets → filesDir（带版本标记，App 升级 asset 变化时重拷）
        try {
            extractModelIfNeeded()
        } catch (t: Throwable) {
            Log.e(TAG, "KWS 模型释放失败", t)
            return
        }
        val dir = modelDir().absolutePath
        val spotter = try {
            KeywordSpotter(assetManager = null, config = buildConfig(dir))
        } catch (t: Throwable) {
            Log.e(TAG, "KeywordSpotter 初始化失败", t)
            return
        }
        val stream = spotter.createStream("")
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = try {
            // 用 MIC 而非 VOICE_COMMUNICATION：后者带硬件回声消除，会把扬声器播放的声音当回声抹掉
            // （真机实测：TTS 从扬声器播唤醒词，VOICE_COMMUNICATION 源完全检不出，MIC 正常）
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_SAMPLES * 4)
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord 创建失败（检查麦克风权限）", t)
            spotter.release()
            return
        }
        try {
            record.startRecording()
            Log.i(TAG, "KWS 常开监听中（离线，采样率 $SAMPLE_RATE）")
            val shorts = ShortArray(CHUNK_SAMPLES)
            var chunkCount = 0
            while (running.get()) {
                val n = record.read(shorts, 0, shorts.size)
                if (n <= 0) continue
                // 诊断：每 5 秒打一次峰值电平，确认麦克风数据在流
                if (++chunkCount % 50 == 0) {
                    var peak = 0
                    for (i in 0 until n) {
                        val v = if (shorts[i] < 0) -shorts[i] else shorts[i].toInt()
                        if (v > peak) peak = v
                    }
                    Log.d(TAG, "音频电平 peak=$peak")
                }
                val samples = FloatArray(n) { shorts[it] / 32768f }
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    val keyword = spotter.getResult(stream).keyword
                    if (keyword.isNotBlank()) {
                        spotter.reset(stream)
                        Log.i(TAG, "KWS 检出关键词: $keyword")
                        if (running.get()) onWake(keyword)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "KWS 循环异常", t)
        } finally {
            try {
                record.stop()
            } catch (_: Throwable) {
            }
            record.release()
            stream.release()
            spotter.release()
        }
    }

    /** 模型释放：assets → filesDir（带版本标记，App 升级 asset 变化时重拷）。 */
    private fun extractModelIfNeeded() = extractModelIfNeeded(context)

    companion object {
        private const val TAG = "KwsWakeEngine"
        private const val SAMPLE_RATE = 16000

        /** 每次读的采样点数（100ms）。 */
        private const val CHUNK_SAMPLES = 1600

        /** 模型包版本：assets/kws 内容变化时 +1 触发重拷。 */
        private const val MODEL_VERSION = "wenetspeech-3.3M-mobile+edith3"

        /** 模型可用性（filesDir 已释放 或 assets 内有包），供服务选引擎时快速判断。 */
        fun isModelReady(context: Context): Boolean =
            File(context.filesDir, "kws/encoder.int8.onnx").exists() || try {
                context.assets.open("kws/encoder.int8.onnx").close(); true
            } catch (_: Throwable) {
                false
            }

        /** 把 assets/kws 全部文件拷到 filesDir/kws（VERSION 标记一致则跳过）。 */
        fun extractModelIfNeeded(context: Context) {
            val dir = File(context.filesDir, "kws")
            val versionFile = File(dir, "VERSION")
            if (versionFile.exists() && versionFile.readText().trim() == MODEL_VERSION) return
            dir.mkdirs()
            context.assets.list("kws")?.forEach { name ->
                context.assets.open("kws/$name").use { input ->
                    File(dir, name).outputStream().use { output -> input.copyTo(output) }
                }
            }
            versionFile.writeText(MODEL_VERSION)
            Log.i(TAG, "KWS 模型已释放到 $dir")
        }

        /** KeywordSpotter 配置（loop 与自检共用；dir 为模型目录绝对路径）。 */
        private fun buildConfig(dir: String) = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/encoder.int8.onnx",
                    decoder = "$dir/decoder.onnx",
                    joiner = "$dir/joiner.int8.onnx"
                ),
                tokens = "$dir/tokens.txt",
                numThreads = 2,
                provider = "cpu",
                debug = false,
                modelType = "",
                modelingUnit = "",
                bpeVocab = ""
            ),
            keywordsFile = "$dir/keywords.txt",
            maxActivePaths = 4,
            keywordsScore = 1.5f,
            keywordsThreshold = 0.25f,
            numTrailingBlanks = 1
        )

        /**
         * 离线自检（无声）：把内置测试音频（assets/kws/test_wake.wav，16kHz PCM16 单声道「伊迪丝」）
         * 直接喂给 KeywordSpotter，验证 模型+关键词文件+JNI 链路在设备上可用。
         * 运行在调用线程（请从 IO 线程调用）；返回中文结果描述。
         */
        fun selfTest(context: Context): String {
            return try {
                extractModelIfNeeded(context)
                val dir = File(context.filesDir, "kws").absolutePath
                val spotter = KeywordSpotter(null, buildConfig(dir))
                val stream = spotter.createStream("")
                val bytes = context.assets.open("kws/test_wake.wav").readBytes()
                // 标准 44 字节 WAV 头，其后为 PCM16 小端采样
                val dataOffset = 44
                val count = (bytes.size - dataOffset) / 2
                var detected = ""
                var i = 0
                while (i < count && detected.isEmpty()) {
                    val len = minOf(CHUNK_SAMPLES, (count - i))
                    val samples = FloatArray(len) { j ->
                        val lo = bytes[dataOffset + (i + j) * 2].toInt() and 0xFF
                        val hi = bytes[dataOffset + (i + j) * 2 + 1].toInt()
                        ((hi shl 8) or lo).toShort() / 32768f
                    }
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    while (spotter.isReady(stream)) {
                        spotter.decode(stream)
                        val kw = spotter.getResult(stream).keyword
                        if (kw.isNotBlank()) {
                            detected = kw
                            spotter.reset(stream)
                        }
                    }
                    i += len
                }
                stream.release()
                spotter.release()
                if (detected.isNotEmpty()) "自检通过：检出「$detected」" else "自检失败：测试音频未检出唤醒词"
            } catch (t: Throwable) {
                Log.e(TAG, "自检异常", t)
                "自检异常：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }
}
