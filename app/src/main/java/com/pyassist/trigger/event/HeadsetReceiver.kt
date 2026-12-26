package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * 耳机事件接收器：ACTION_HEADSET_PLUG → headset_plug。
 *
 * ⚠️ 文档外决策（两处）：
 * 1. 文档只给了广播映射，未定义拔出行为；广播 extra "state" 0=拔出/1=插入，
 *    事件语义是"插入"，故仅在 state==1 时触发。
 * 2. 同 PowerReceiver，Manifest 静态注册为主、PythonService 动态注册兜底（国产 ROM
 *    静态投递不可靠），双通道由 EventTriggerDispatcher 的跨进程防抖去重。
 */
class HeadsetReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_HEADSET_PLUG) return
        if (intent.getIntExtra("state", 0) != 1) return
        EventTriggerDispatcher.dispatch(context, EventConfig.HEADSET_PLUG)
    }

    companion object {
        /** 动态注册耳机插拔监听（PythonService 内兜底用），返回接收器实例（注销时用）。 */
        fun register(context: Context): HeadsetReceiver {
            val receiver = HeadsetReceiver()
            ContextCompat.registerReceiver(
                context, receiver,
                IntentFilter(Intent.ACTION_HEADSET_PLUG),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            return receiver
        }

        /** 注销动态监听；重复/异常注销吞掉。 */
        fun unregister(context: Context, receiver: HeadsetReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }
}
