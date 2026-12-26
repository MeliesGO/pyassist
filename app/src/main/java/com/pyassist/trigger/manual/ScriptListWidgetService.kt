package com.pyassist.trigger.manual

import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.pyassist.R
import com.pyassist.data.LogRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors

/**
 * 收藏夹列表小组件的 RemoteViews 服务（Step 46）。
 * Factory 在 binder 线程同步查 Room（scripts.starred=1），行显示脚本名 + 上次运行 ✓/✗。
 */
class ScriptListWidgetService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Factory(applicationContext)

    private class Factory(private val ctx: Context) : RemoteViewsFactory {

        private lateinit var entryPoint: AppEntryPoint
        private var scripts: List<ScriptEntity> = emptyList()

        override fun onCreate() {
            entryPoint = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        }

        /** binder 线程回调：同步 DAO 在此允许（Room 禁的是主线程）。 */
        override fun onDataSetChanged() {
            scripts = entryPoint.scriptDao().getStarredSync()
        }

        override fun getViewAt(position: Int): RemoteViews {
            val script = scripts[position]
            val views = RemoteViews(ctx.packageName, R.layout.widget_list_item)
            views.setTextViewText(R.id.widget_item_name, script.name)
            // 上次运行标记：绿 ✓ / 红 ✗ / 无记录空串
            val last = ShortcutBindingStore.lastRun(ctx, script.id)
            if (last != null && last.at > 0) {
                val ok = last.status == LogRepository.STATUS_SUCCESS
                views.setTextViewText(R.id.widget_item_status, if (ok) "✓" else "✗")
                views.setTextColor(
                    R.id.widget_item_status,
                    if (ok) 0xFFA5D6A7.toInt() else 0xFFEF9A9A.toInt()
                )
            } else {
                views.setTextViewText(R.id.widget_item_status, "")
            }
            views.setOnClickFillInIntent(
                R.id.widget_item_root,
                Intent()
                    .putExtra(ScriptListWidgetProvider.EXTRA_SCRIPT_ID, script.id)
                    .also { IntentAuth.attach(ctx, it) }
            )
            return views
        }

        override fun getCount(): Int = scripts.size

        override fun getLoadingView(): RemoteViews? = null

        override fun getViewTypeCount(): Int = 1

        override fun getItemId(position: Int): Long = scripts[position].id

        override fun hasStableIds(): Boolean = true

        override fun onDestroy() {}
    }
}
