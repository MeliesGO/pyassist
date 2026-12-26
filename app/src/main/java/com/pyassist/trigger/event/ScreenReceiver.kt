package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * 屏幕事件接收器：ACTION_SCREEN_ON/OFF 不允许 Manifest 静态注册（Android 8 起），
 * 由 PythonService（:py 进程前台服务）onCreate 动态注册、onDestroy 注销——
 * 因此屏幕事件依赖引擎服务存活。
 */
class ScreenReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            Intent.ACTION_SCREEN_ON -> EventConfig.SCREEN_ON
            Intent.ACTION_SCREEN_OFF -> EventConfig.SCREEN_OFF
            else -> return
        }
        EventTriggerDispatcher.dispatch(context, event)
    }

    companion object {
        /** 注册屏幕亮灭监听，返回接收器实例（注销时用）。targetSdk 34 要求显式导出标记，系统广播用 NOT_EXPORTED 即可收到。 */
        fun register(context: Context): ScreenReceiver {
            val receiver = ScreenReceiver()
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            return receiver
        }

        /** 注销监听；服务销毁时调用，重复/异常注销吞掉。 */
        fun unregister(context: Context, receiver: ScreenReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }
}
