package com.pyassist.trigger.manual

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.pyassist.R
import com.pyassist.data.LogRepository
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 脚本小组件 Provider（Step 45 改版）：
 * 点击经显式广播回本 Provider 直接 fire（不再绕行 MainActivity，无闪烁）；
 * 显示脚本名 + 「上次 ✓/✗ HH:mm」（RunFinishNotifier 在执行终态发 [ACTION_REFRESH] 刷新）；
 * 绑定关系存 ShortcutBindingStore（脚本删除/改名由 ScriptRepository 发 [ACTION_REFRESH] 联动刷新）。
 */
class ScriptWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { updateAppWidget(ctx, appWidgetManager, it) }
    }

    override fun onDeleted(ctx: Context, appWidgetIds: IntArray) {
        appWidgetIds.forEach { ShortcutBindingStore.removeWidget(ctx, it) }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        when (intent.action) {
            ACTION_RUN -> {
                if (!IntentAuth.verify(ctx, intent)) return
                val appWidgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) runBoundScript(ctx, appWidgetId)
            }
            ACTION_REFRESH -> refreshAllWidgets(ctx)
        }
    }

    /** 点击小组件：读绑定直接 fire（goAsync 持有进程直到消息发出）；未绑定则只刷新显示。 */
    private fun runBoundScript(ctx: Context, appWidgetId: Int) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val scriptId = ShortcutBindingStore.widgetScript(ctx, appWidgetId)
                if (scriptId > 0) {
                    EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                        .triggerManager().fire(
                            ctx.applicationContext,
                            scriptId,
                            TriggerManager.TYPE_MANUAL_WIDGET,
                            mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_WIDGET)
                        )
                } else {
                    updateAppWidget(ctx, AppWidgetManager.getInstance(ctx), appWidgetId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** 小组件点击（显式广播回 Provider 自身）。 */
        const val ACTION_RUN = "com.pyassist.action.WIDGET_RUN"

        /** 全量刷新请求（执行终态/绑定变化/脚本改名删除时发出）。 */
        const val ACTION_REFRESH = "com.pyassist.action.WIDGET_REFRESH"

        private const val EXTRA_WIDGET_ID = "widget_id"

        private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

        /** 发全量刷新广播（RunFinishNotifier / ScriptRepository / 管理页改绑后调用）。 */
        fun refreshAll(ctx: Context) {
            ctx.sendBroadcast(Intent(ctx, ScriptWidgetProvider::class.java).setAction(ACTION_REFRESH))
        }

        private fun refreshAllWidgets(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, ScriptWidgetProvider::class.java))
            ids.forEach { updateAppWidget(ctx, mgr, it) }
        }

        /**
         * 按绑定关系刷新单个小组件（配置完成/系统更新/刷新广播时调用）。
         * 脚本名按 id 现查 Room（异步），不冗余存储；脚本已删则自愈解绑并显示「脚本已删除」。
         */
        fun updateAppWidget(ctx: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int) {
            val appCtx = ctx.applicationContext
            // RemoteViews 更新本身异步，这里再起协程查库；多次刷新幂等，最后一次生效
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                val views = RemoteViews(appCtx.packageName, R.layout.widget_script)
                val scriptId = ShortcutBindingStore.widgetScript(appCtx, appWidgetId)
                val script = if (scriptId > 0) {
                    EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                        .scriptRepository().getById(scriptId)
                } else null

                when {
                    scriptId <= 0 -> {
                        views.setTextViewText(R.id.widget_title, "PyAssist")
                        views.setTextViewText(R.id.widget_hint, "未绑定脚本")
                        views.setViewVisibility(R.id.widget_lastrun, View.GONE)
                    }
                    script == null -> {
                        ShortcutBindingStore.bindWidget(appCtx, appWidgetId, -1L)
                        views.setTextViewText(R.id.widget_title, "PyAssist")
                        views.setTextViewText(R.id.widget_hint, "脚本已删除")
                        views.setViewVisibility(R.id.widget_lastrun, View.GONE)
                    }
                    else -> {
                        views.setTextViewText(R.id.widget_title, script.name)
                        views.setTextViewText(R.id.widget_hint, "点击运行")
                        val last = ShortcutBindingStore.lastRun(appCtx, scriptId)
                        if (last != null && last.at > 0) {
                            val ok = last.status == LogRepository.STATUS_SUCCESS
                            views.setTextViewText(
                                R.id.widget_lastrun,
                                "上次 ${if (ok) "✓" else "✗"} ${timeFormat.format(Date(last.at))}"
                            )
                            views.setTextColor(
                                R.id.widget_lastrun,
                                if (ok) 0xFFA5D6A7.toInt() else 0xFFEF9A9A.toInt()
                            )
                            views.setViewVisibility(R.id.widget_lastrun, View.VISIBLE)
                        } else {
                            views.setViewVisibility(R.id.widget_lastrun, View.GONE)
                        }
                        val pi = PendingIntent.getBroadcast(
                            appCtx,
                            appWidgetId,   // 每个小组件独立 requestCode，避免 PendingIntent 互相覆盖 extras
                            Intent(appCtx, ScriptWidgetProvider::class.java)
                                .setAction(ACTION_RUN)
                                .putExtra(EXTRA_WIDGET_ID, appWidgetId)
                                .also { IntentAuth.attach(appCtx, it) },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        views.setOnClickPendingIntent(R.id.widget_root, pi)
                    }
                }
                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }
    }
}
