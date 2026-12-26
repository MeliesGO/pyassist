package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log

/**
 * 电量阈值触发器：监听电池变化广播，当电量达到/低于阈值时触发。
 * 阈值和方向在 EventConfig 中配置（threshold + direction）。
 */
class BatteryLevelReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BATTERY_CHANGED) return

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return

        val percentage = (level * 100) / scale
        Log.d(TAG, "电量变化: $percentage%")

        // 通知 EventTriggerDispatcher 检查是否有匹配的电量阈值触发器
        EventTriggerDispatcher.onBatteryLevel(context, percentage)
    }

    companion object {
        private const val TAG = "BatteryLevelReceiver"

        fun register(context: Context): BatteryLevelReceiver {
            val receiver = BatteryLevelReceiver()
            context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            return receiver
        }

        fun unregister(context: Context, receiver: BatteryLevelReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
        }
    }
}
