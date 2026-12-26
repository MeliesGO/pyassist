package com.pyassist.api

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp

/** Python→Kotlin：脚本 notify() 的实现，经 channel_result 渠道发系统通知；无通知权限时降级为写日志，不抛异常。
 *  P1 权限沙箱：notify/notifyHigh/cancel 首行闸 `notify`（拒绝抛 PermissionDeniedException）。 */
class NotifyApi(private val ctx: Context) {

    /** Python→Kotlin：发通知。运行时先查通知权限，无权限降级写日志。 */
    fun notify(title: String, text: String, id: Int) {
        PermissionGate.check("notify")
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "无通知权限，notify 降级为日志: [$title] $text")
            return
        }
        val pendingIntent = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(ctx, PyAssistApp.CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(id, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "通知权限被收回，notify 降级为日志: [$title] $text", e)
        }
    }

    /** Python→Kotlin：F2 后台任务完成提醒，走 channel_agent 高优先级渠道（悬浮/heads-up 通知）。
     *  供语音 Agent 后台线程在完成时调用；权限降级策略与 notify 一致。 */
    fun notifyHigh(title: String, text: String, id: Int) {
        PermissionGate.check("notify")
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "无通知权限，notifyHigh 降级为日志: [$title] $text")
            return
        }
        val pendingIntent = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(ctx, PyAssistApp.CHANNEL_AGENT)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH) // Android 8 以下悬浮横幅靠 priority
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(id, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "通知权限被收回，notifyHigh 降级为日志: [$title] $text", e)
        }
    }

    /** Python→Kotlin：取消指定 id 的通知。 */
    fun cancel(id: Int) {
        PermissionGate.check("notify")
        NotificationManagerCompat.from(ctx).cancel(id)
    }

    companion object {
        private const val TAG = "NotifyApi"
    }
}
