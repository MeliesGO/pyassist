package com.pyassist.api

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Python→Kotlin：TTS 朗读。speak 用 CountDownLatch 阻塞到 utterance 完成；TTS 引擎不可用时返回 false 不崩溃。 */
class TtsApi(private val ctx: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var initOk = false

    /** Python→Kotlin：朗读文本，阻塞至说完。返回是否成功提交朗读（引擎不可用返回 false）。 */
    @Synchronized
    fun speak(text: String): Boolean {
        if (!ensureEngine()) return false
        val engine = tts ?: return false
        val utteranceId = "pyassist-${System.nanoTime()}"
        val done = CountDownLatch(1)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) done.countDown()
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onError(id: String?) {
                if (id == utteranceId) done.countDown()
            }
        })
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "speak 提交失败: $result")
            return false
        }
        // 阻塞到 utterance 完成；兜底超时防止引擎异常时卡死执行队列
        done.await(UTTERANCE_TIMEOUT_S, TimeUnit.SECONDS)
        return true
    }

    /** 懒初始化 TTS 引擎（主线程创建，避免无 Looper 线程的回调问题），阻塞等 OnInit；失败返回 false。 */
    private fun ensureEngine(): Boolean {
        tts?.let { return initOk }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val holder = AtomicReference<TextToSpeech?>()
        val create = Runnable {
            try {
                holder.set(TextToSpeech(ctx) { status ->
                    ok.set(status == TextToSpeech.SUCCESS)
                    latch.countDown()
                })
            } catch (t: Throwable) {
                Log.w(TAG, "TTS 引擎创建异常", t)
                latch.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) create.run() else mainHandler.post(create)
        latch.await(INIT_TIMEOUT_S, TimeUnit.SECONDS)
        tts = holder.get()
        initOk = ok.get()
        if (!initOk) Log.w(TAG, "TTS 引擎不可用，speak 降级返回 false")
        return initOk
    }

    companion object {
        private const val TAG = "TtsApi"
        private const val INIT_TIMEOUT_S = 5L
        private const val UTTERANCE_TIMEOUT_S = 60L
    }
}
