package com.pyassist.api

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp
import com.pyassist.data.db.ChatMessageEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.NotificationStyle
import com.pyassist.ui.UiForeground
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * AI 页主动消息通道（Python→Kotlin）：无头任务把成果直接写进聊天会话。
 * AI 页消息列表是 Room 流观察端，任何进程插入即自动上屏——用户回到 AI 页能看到，
 * 并可接着这句话继续聊（上下文天然连续）。配套：未读计数（AI Tab 角标）+ 系统通知（深链 pyassist://ai）。
 *
 * 通知契约（2026-10 改进）：**永远留系统通知痕迹**，只分两档——
 * ALERT 响铃悬浮（非静默 × 非免打扰 × 非前台）/ QUIET 静默入栏（其余）。
 * silent/免打扰/前台只降档不吞掉：此前三道闸任一命中就完全不发通知，主动消息只剩角标，用户极易漏看。
 */
class ChatApi(private val ctx: Context) {

    /**
     * 写一条主动消息到当前聊天会话（无会话则新建）。
     * text=成果正文；source=来源名（如 常驻问答/录制泛化），渲染成「来自 · <source>」结果条。
     * silent=true 降为静默入栏通知（日报/挖掘摘要类，不响铃）；false 且非免打扰且非前台时响铃悬浮。
     * 返回 JSON：{"ok":true,"sessionId":N} 或 {"ok":false,"error":"…"}（不抛异常）。
     */
    fun post(text: String, source: String, silent: Boolean = false): String = try {
        val t = text.trim()
        if (t.isEmpty()) {
            JSONObject().put("ok", false).put("error", "text 不能为空").toString()
        } else {
            val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
            val sid = runBlocking {
                ep.chatSessionDao().getLatest()?.id ?: ep.chatSessionDao().insert(
                    com.pyassist.data.db.ChatSessionEntity(title = "新对话")
                )
            }
            val src = source.trim().ifEmpty { "后台任务" }
            runBlocking {
                // 未读先 +1 再插消息：若用户正开着这个会话（VM 观察消息流即清零），插入触发的
                // 清零落在计数之后——净效果 0 不留假角标；用户不在读则计数保留（AI 中枢角标）
                ep.chatSessionDao().bumpUnread(sid)
                ep.chatRepository().insertMessage(
                    ChatMessageEntity(
                        sessionId = sid,
                        role = "assistant",
                        text = t,
                        result = "来自 · $src 的主动消息",
                        ts = System.currentTimeMillis()
                    )
                )
                // 微信式置顶（2026-10-05 AI 中枢）：刷新落点会话 updatedAt——AI 中枢会话列表
                // （ORDER BY updatedAt DESC）把收到主动消息的会话顶到最上；预览带来源签
                // （「发送者: 内容」口径），一眼看清是哪条主动线在说话。旧逻辑裸插 DAO 不动会话行：
                // 列表既不置顶、副标题也是旧文。
                ep.chatSessionDao().getById(sid)?.let {
                    ep.chatSessionDao().update(
                        it.copy(
                            updatedAt = System.currentTimeMillis(),
                            lastPreview = "[$src] " + t.replace(Regex("\\s+"), " ").take(24)
                        )
                    )
                }
            }
            // A4 分级改为两档降级而非吞掉：silent（日报类）/免打扰/前台 → 静默入栏；
            // 否则响铃悬浮。原因：旧逻辑三闸任一命中就完全不发通知，主动消息极易漏看。
            val level = ChatNotifyPolicy.level(
                silent = silent,
                quietHours = isQuietHours(),
                foreground = appInForeground()
            )
            postNotification(t, src, level)
            Log.i(TAG, "主动消息已写入会话 $sid（来源 $src，silent=$silent，level=$level）")
            JSONObject().put("ok", true).put("sessionId", sid).toString()
        }
    } catch (t: Throwable) {
        Log.w(TAG, "主动消息写入失败", t)
        JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName).toString()
    }

    /**
     * UI 是否前台。优先跨进程文件标记（:py 里静态 startedActivities 恒为 0，必须走文件）；
     * 标记缺失时回落本进程 Activity 计数；判定失败按非前台，宁可打扰也不漏消息。
     */
    private fun appInForeground(): Boolean = runCatching {
        if (UiForeground.isForeground(ctx)) return true
        // 标记不存在 → 主进程可能没挂上（冷启动竞态/进程被杀），再看本进程计数兜底
        PyAssistApp.isForeground()
    }.getOrDefault(false)

    /** 免打扰时段判定（prefs chat_quiet_from/to，默认 22-07；from==to 视为不启用免打扰）。 */
    private fun isQuietHours(): Boolean {
        val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val from = p.getInt(KEY_QUIET_FROM, 22)
        val to = p.getInt(KEY_QUIET_TO, 7)
        if (from == to) return false
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return if (from < to) h in from until to else h >= from || h < to
    }

    // 未读计数已废弃（2026-10-06）：prefs 跨进程收不到变更，AI Tab 角标改由 Room SUM(unread) 驱动

    /**
     * 聊天任务完成提醒（Kotlin 侧直调，AI 页任务定稿时）：App 在后台才发高优悬浮通知
     * （前台盯着看不打扰），点击深链 pyassist://ai 直达 AI 页。不写消息、不计未读
     * （那条助手消息本身就是内容，通知只是「做完了」的铃声）。
     */
    fun notifyCompletion(text: String) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val pendingIntent = PendingIntent.getActivity(
            ctx, DONE_NOTIFY_ID,
            Intent(Intent.ACTION_VIEW, Uri.parse("pyassist://ai"), ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(ctx, PyAssistApp.CHANNEL_AGENT)
            .setSmallIcon(com.pyassist.R.drawable.ic_notification)
            .setContentTitle("AI 回答完成")
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(500)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(DONE_NOTIFY_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "通知权限被收回，完成提醒降级为日志", e)
        }
    }

    /**
     * 主动消息系统通知：ALERT=channel_agent 高优响铃悬浮；QUIET=channel_chat_quiet 低优静默入栏。
     * 两档都点亮通知栏，差别只在响铃/悬浮——保证「发了主动消息」这件事永远有痕迹。
     */
    private fun postNotification(text: String, source: String, level: ChatNotifyPolicy.Level) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "无通知权限，主动消息通知降级为日志")
            return
        }
        val pendingIntent = PendingIntent.getActivity(
            ctx, NOTIFY_ID,
            Intent(Intent.ACTION_VIEW, Uri.parse("pyassist://ai"), ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alert = level == ChatNotifyPolicy.Level.ALERT
        val notification = NotificationCompat.Builder(
            ctx,
            if (alert) PyAssistApp.CHANNEL_AGENT else PyAssistApp.CHANNEL_CHAT_QUIET
        )
            .setSmallIcon(com.pyassist.R.drawable.ic_notification)
            .setContentTitle("AI 助手 · $source")
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(500)))
            .setPriority(
                if (alert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
            )
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setColor(NotificationStyle.BRAND_COLOR)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .apply {
                if (!alert) setSilent(true)
            }
            .build()
        try {
            nm.notify(NOTIFY_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "通知权限被收回，主动消息通知降级为日志", e)
        }
    }

    companion object {
        private const val TAG = "ChatApi"
        private const val PREFS_NAME = "pyassist_prefs"

        /** 免打扰时段（小时 0-23）：from==to 视为不启用；默认 22:00-07:00 主动消息降为静默入栏。 */
        private const val KEY_QUIET_FROM = "chat_quiet_from"
        private const val KEY_QUIET_TO = "chat_quiet_to"

        /** 主动消息通知 id（固定单条，新消息覆盖旧的——详情已在聊天里，通知只是入口）。 */
        private const val NOTIFY_ID = 1007

        /** 聊天任务完成提醒通知 id（与主动消息分开，互不覆盖）。 */
        private const val DONE_NOTIFY_ID = 1008
    }
}
