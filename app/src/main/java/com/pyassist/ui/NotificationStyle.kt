package com.pyassist.ui

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp
import com.pyassist.R

/**
 * 常驻通知双态构建器（锁屏 Public + 解锁 Private）：
 * - 锁屏（setPublicVersion）：标准 BigTextStyle，脱敏、轻量、MIUI 稳定
 * - 解锁（DecoratedCustomView）：自定义内容区，状态胶囊 + 信息密度 + 按钮
 * 两个服务（引擎/语音）共用，只换文案/配色/按钮。
 */
object NotificationStyle {

    /** 品牌色（通知着色 + 状态胶囊）。 */
    const val BRAND_COLOR = 0xFF6C5CE7.toInt()  // 紫蓝
    const val BRAND_VOICE = 0xFF0984E3.toInt()  // 蓝

    /**
     * 构建双态通知。
     * @param channelId 通知渠道
     * @param title 标题（如「PyAssist」/「语音助手」）
     * @param status 状态短语（如「运行中」/「待命」）
     * @param detailLines 解锁后详情行（每行一句，≤3 行）
     * @param lockText 锁屏脱敏文案（如「运行中 · 3 个任务」）
     * @param actions 按钮列表 (label, PendingIntent)，锁屏最多 1 个
     * @param accent 着色（默认品牌紫）
     */
    fun build(
        ctx: Context,
        channelId: String,
        title: String,
        status: String,
        detailLines: List<String>,
        lockText: String,
        actions: List<Pair<String, PendingIntent>> = emptyList(),
        accent: Int = BRAND_COLOR,
        ongoing: Boolean = true
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // ── 锁屏 Public 版：标准 BigTextStyle（MIUI 稳定、脱敏） ──
        val publicBuilder = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(lockText)
            .setContentIntent(contentIntent)
            .setColor(accent)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        // 锁屏只保留第一个按钮
        actions.firstOrNull()?.let { (label, pi) ->
            publicBuilder.addAction(0, label, pi)
        }
        val publicNotification = publicBuilder.build()

        // ── 解锁 Private 版：DecoratedCustomView（自定义内容区） ──
        val contentView = RemoteViews(ctx.packageName, R.layout.notification_private).apply {
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_status, status)
            // 详情行（最多 3 行，空行折叠）
            val lines = detailLines.filter { it.isNotBlank() }.take(3)
            setTextViewText(R.id.notif_line1, lines.getOrElse(0) { "" })
            setTextViewText(R.id.notif_line2, lines.getOrElse(1) { "" })
            setTextViewText(R.id.notif_line3, lines.getOrElse(2) { "" })
            setViewVisibility(R.id.notif_line2, if (lines.size >= 2) android.view.View.VISIBLE else android.view.View.GONE)
            setViewVisibility(R.id.notif_line3, if (lines.size >= 3) android.view.View.VISIBLE else android.view.View.GONE)
            // 按钮（最多 2 个）
            if (actions.isNotEmpty()) {
                setTextViewText(R.id.notif_btn1, actions[0].first)
                setOnClickPendingIntent(R.id.notif_btn1, actions[0].second)
                setViewVisibility(R.id.notif_btn1, android.view.View.VISIBLE)
            } else {
                setViewVisibility(R.id.notif_btn1, android.view.View.GONE)
            }
            if (actions.size >= 2) {
                setTextViewText(R.id.notif_btn2, actions[1].first)
                setOnClickPendingIntent(R.id.notif_btn2, actions[1].second)
                setViewVisibility(R.id.notif_btn2, android.view.View.VISIBLE)
            } else {
                setViewVisibility(R.id.notif_btn2, android.view.View.GONE)
            }
        }

        return NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(lockText)
            .setContentIntent(contentIntent)
            .setColor(accent)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setCustomContentView(contentView)
            .setCustomBigContentView(contentView)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .apply {
                // 解锁版也挂按钮（自定义布局里已有，系统 action 冗余不挂）
            }
            .build()
    }
}
