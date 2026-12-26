package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * 电源事件接收器：ACTION_POWER_CONNECTED/DISCONNECTED → power_connected / power_disconnected。
 *
 * 主通道是 Manifest 静态注册（Part 1.4）。
 * ⚠️ 文档外决策：另提供动态注册兜底（PythonService 内调用）——实测 HyperOS 3（Android 16）
 * 在应用主进程 cached 时以 "Background execution not allowed" 策略拦截静态电源广播投递
 * （前台/自启动/省电无限制均无效），动态注册在引擎服务存活时才能可靠收到；
 * 静态+动态双通道并存时由 EventTriggerDispatcher 的跨进程 3 秒防抖去重。
 */
class PowerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> EventConfig.POWER_CONNECTED
            Intent.ACTION_POWER_DISCONNECTED -> EventConfig.POWER_DISCONNECTED
            else -> return
        }
        EventTriggerDispatcher.dispatch(context, event)
    }

    companion object {
        /** 动态注册电源监听（PythonService 内兜底用），返回接收器实例（注销时用）。 */
        fun register(context: Context): PowerReceiver {
            val receiver = PowerReceiver()
            val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED).apply {
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            return receiver
        }

        /** 注销动态监听；重复/异常注销吞掉。 */
        fun unregister(context: Context, receiver: PowerReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }
}
