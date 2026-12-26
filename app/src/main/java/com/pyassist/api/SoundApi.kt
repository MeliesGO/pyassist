package com.pyassist.api

import android.media.MediaPlayer
import android.util.Log
import java.util.concurrent.CountDownLatch

/** Python→Kotlin：本地音频文件播放（pyext.voice 语音合成的出声通道，无需系统 TTS 引擎）。 */
class SoundApi {
    private var player: MediaPlayer? = null

    /**
     * 阻塞播放 path 至自然结束或出错。调用方是 :py 进程执行线程，允许阻塞——但**必须带超时**：
     * Chaquopy 在 Python→Kotlin 调用期间持有 GIL，await 无超时一旦 MediaPlayer 永不回调
     * （ROM 音频服务异常/损坏文件未触发 error listener）= 整个 :py 解释器死锁（所有脚本卡死）。
     * 超时 120s 覆盖最长播报段；超时按失败处理并释放播放器。
     * @return true 完整播放成功；false 播放失败/超时
     */
    @Synchronized
    fun play(path: String): Boolean {
        stop()
        return try {
            val mp = MediaPlayer()
            player = mp
            val done = CountDownLatch(1)
            var ok = true
            mp.setOnCompletionListener { done.countDown() }
            mp.setOnErrorListener { _, _, _ ->
                ok = false
                done.countDown()
                true
            }
            mp.setDataSource(path)
            mp.prepare()
            mp.start()
            val finished = done.await(PLAY_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                ok = false
                Log.w(TAG, "播放超时（${PLAY_TIMEOUT_SEC}s），强制释放: $path")
            }
            runCatching { mp.release() }
            player = null
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "播放失败: $path", t)
            runCatching { player?.release() }
            player = null
            false
        }
    }

    /** 停止当前播放（如有）。 */
    @Synchronized
    fun stop() {
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
    }

    private companion object {
        /** 单段播放超时（秒）：播报分段一般 <60s，留 2 倍余量；超时防 GIL 级死锁。 */
        const val PLAY_TIMEOUT_SEC = 120L

        const val TAG = "SoundApi"
    }
}
