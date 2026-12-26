package com.pyassist.trigger.manual

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import com.pyassist.R
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 收藏夹列表小组件 Provider（Step 46）：一个小组件滚动展示全部「收藏」脚本，点哪行跑哪个。
 * 列表数据由 ScriptListWidgetService 的 Factory 提供（Room scripts.starred=1）；
 * 行点击经 PendingIntent 模板 + fillInIntent 回本 Provider 直接 fire；
 * 收藏/改名/删除/执行终态时由各方调 [notifyDataChanged] 刷新列表。
 */
class ScriptListWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { updateListWidget(ctx, appWidgetManager, it) }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_RUN) {
            if (!IntentAuth.verify(ctx, intent)) return
            val scriptId = intent.getLongExtra(EXTRA_SCRIPT_ID, -1L)
            if (scriptId > 0) runScript(ctx, scriptId)
        }
    }

    /** 行点击：goAsync 持有进程直接 fire（与单脚本小组件同通道，不绕 MainActivity）。 */
    private fun runScript(ctx: Context, scriptId: Long) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                    .triggerManager().fire(
                        ctx.applicationContext,
                        scriptId,
                        TriggerManager.TYPE_MANUAL_WIDGET,
                        mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_WIDGET)
                    )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** 列表行点击（PendingIntent 模板 action，脚本 id 由 fillInIntent 带入）。 */
        const val ACTION_RUN = "com.pyassist.action.LIST_WIDGET_RUN"
        const val EXTRA_SCRIPT_ID = "script_id"

        /** 列表数据变化（收藏变更/改名/删除/执行终态）：通知所有实例重取数据。 */
        fun notifyDataChanged(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, ScriptListWidgetProvider::class.java))
            if (ids.isNotEmpty()) mgr.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
        }

        /** 挂 RemoteAdapter + 点击模板（添加/系统更新时调用）。 */
        private fun updateListWidget(ctx: Context, mgr: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(ctx.packageName, R.layout.widget_list)
            val adapterIntent = Intent(ctx, ScriptListWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                // data 区分 intent，保证每个小组件实例拿到独立 Factory
                data = Uri.parse("pyassist://listwidget/$appWidgetId")
            }
            views.setRemoteAdapter(R.id.widget_list, adapterIntent)
            views.setEmptyView(R.id.widget_list, R.id.widget_list_empty)
            // 点击模板：必须 MUTABLE，launcher 才能把 fillInIntent 合进来
            val template = PendingIntent.getBroadcast(
                ctx,
                appWidgetId,
                Intent(ctx, ScriptListWidgetProvider::class.java).setAction(ACTION_RUN)
                    .also { IntentAuth.attach(ctx, it) },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            views.setPendingIntentTemplate(R.id.widget_list, template)
            mgr.updateAppWidget(appWidgetId, views)
        }
    }
}
