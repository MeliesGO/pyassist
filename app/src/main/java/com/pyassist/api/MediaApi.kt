package com.pyassist.api

import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.util.Log

/**
 * Python→Kotlin：媒体控制（播放暂停/切歌）与媒体音量。
 * 媒体会话经通知监听权限读取（本 App 已声明通知监听服务）；无活跃会话时返回 false，不抛异常。
 */
class MediaApi(private val ctx: Context) {

    private val audio: AudioManager
        get() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** 取第一个非空活跃媒体会话的 MediaController；无会话/无权限返回 null。 */
    private fun activeController(): MediaController? {
        val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val sessions = try {
            msm.getActiveSessions(null)
        } catch (t: Throwable) {
            Log.w(TAG, "读取媒体会话失败（通知监听未授权？）", t)
            return null
        }
        return sessions.firstOrNull { it != null }
    }

    /** 对当前媒体会话执行一次控制动作；无会话/动作异常返回 false。 */
    private inline fun control(action: (MediaController.TransportControls) -> Unit): Boolean {
        val tc = activeController()?.transportControls ?: return false
        return try {
            action(tc)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "媒体控制失败", t)
            false
        }
    }

    /**
     * Python→Kotlin：播放/暂停切换；无活跃媒体会话返回 false。
     * ⚠️ TransportControls.playPause() 非公开 SDK API（API 35 stub 中不存在），
     * 这里按 playbackState 自行切换：播放中→pause()，否则→play()。
     */
    fun playPause(): Boolean {
        val controller = activeController() ?: return false
        return try {
            val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
            val tc = controller.transportControls
            if (playing) tc.pause() else tc.play()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "playPause 失败", t)
            false
        }
    }

    /** Python→Kotlin：下一曲；无活跃媒体会话返回 false。 */
    fun next(): Boolean = control { it.skipToNext() }

    /** Python→Kotlin：上一曲；无活跃媒体会话返回 false。 */
    fun previous(): Boolean = control { it.skipToPrevious() }

    /** Python→Kotlin：媒体音量加一格（显示系统音量条）。 */
    fun volumeUp() {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
    }

    /** Python→Kotlin：媒体音量减一格（显示系统音量条）。 */
    fun volumeDown() {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
    }

    /** Python→Kotlin：设置媒体音量，越界自动截断到 [0, 最大值]；异常返回 false。 */
    fun setVolume(level: Int): Boolean = try {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, level.coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "setVolume 失败", t)
        false
    }

    /** Python→Kotlin：当前媒体音量。 */
    fun getVolume(): Int = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    /** Python→Kotlin：媒体音量最大值。 */
    fun getMaxVolume(): Int = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    companion object {
        private const val TAG = "MediaApi"
    }
}
