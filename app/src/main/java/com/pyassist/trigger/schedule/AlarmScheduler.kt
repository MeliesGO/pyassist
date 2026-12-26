package com.pyassist.trigger.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 精确闹钟排程器：单次 setExactAndAllowWhileIdle（不用 setRepeating，省电且准）；
 * SCHEDULE_EXACT_ALARM 被用户收回时降级 setAndAllowWhileIdle（排错手册 #8）。
 */
object AlarmScheduler {

    /** 在 nextAtMillis 排一个单次闹钟；触发后由 AlarmReceiver 立即重排下一次，形成单次闹钟链。 */
    fun schedule(ctx: Context, triggerId: Long, scriptId: Long, nextAtMillis: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pendingIntent(ctx, triggerId, scriptId)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAtMillis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAtMillis, pi)  // 降级：不准但能用
        }
    }

    /** 取消某触发器的闹钟。PendingIntent 匹配不含 extras，故 scriptId 传占位值即可命中。 */
    fun cancel(ctx: Context, triggerId: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(pendingIntent(ctx, triggerId, -1L))
    }

    private fun pendingIntent(ctx: Context, triggerId: Long, scriptId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, triggerId.toInt(),
            Intent(ctx, AlarmReceiver::class.java).apply {
                putExtra(AlarmReceiver.EXTRA_TRIGGER_ID, triggerId)
                putExtra(AlarmReceiver.EXTRA_SCRIPT_ID, scriptId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
