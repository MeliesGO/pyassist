package com.pyassist.trigger.manual

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.pyassist.MainActivity
import com.pyassist.R
import com.pyassist.ui.panel.PanelDirs
import com.pyassist.ui.panel.PanelIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 面板列表小组件 Provider（面板2.0 P3）：逐行展示全部面板（emoji+名称），
 * 点行经 MainActivity 深链直达该面板页。面板增删后由 [notifyDataChanged] 刷新。
 */
class PanelListWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        // updateWidget 内 scanPanels 读盘，goAsync 挪到 IO 线程，不堵主线程
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                appWidgetIds.forEach { updateWidget(ctx, appWidgetManager, it) }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_OPEN = "com.pyassist.action.WIDGET_OPEN_PANEL"
        const val EXTRA_PATH = "panel_path"
        const val EXTRA_DIR = "panel_dir"

        /** 面板增删后刷新所有实例（ViewModel.refreshPanels 调用）。 */
        fun notifyDataChanged(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PanelListWidgetProvider::class.java))
            ids.forEach { updateWidget(ctx, mgr, it) }
        }

        private fun updateWidget(ctx: Context, mgr: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(ctx.packageName, R.layout.widget_panel)
            val panels = try {
                PanelDirs.scan(ctx.applicationContext)
            } catch (_: Exception) {
                emptyList()
            }
            views.removeAllViews(R.id.panel_rows)
            views.setViewVisibility(R.id.panel_rows, if (panels.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE)
            views.setViewVisibility(R.id.panel_empty, if (panels.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE)
            for ((index, panel) in panels.withIndex()) {
                val (name, icon, file) = panel
                val row = RemoteViews(ctx.packageName, R.layout.widget_panel_row)
                row.setImageViewResource(
                    R.id.panel_row_icon,
                    PanelIcons.resolve(icon) ?: PanelIcons.fallbackRes
                )
                row.setTextViewText(R.id.panel_row_name, name)
                val pi = PendingIntent.getActivity(
                    ctx,
                    appWidgetId * 1000 + index,
                    Intent(ctx, MainActivity::class.java)
                        .setAction(ACTION_OPEN)
                        .putExtra(EXTRA_PATH, file.absolutePath)
                        .putExtra(EXTRA_DIR, file.parent)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                row.setOnClickPendingIntent(R.id.panel_row, pi)
                views.addView(R.id.panel_rows, row)
            }
            mgr.updateAppWidget(appWidgetId, views)
        }
    }
}
