package com.pyassist.ui.settings

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.trigger.manual.BaseScriptTileService
import com.pyassist.trigger.manual.ScriptWidgetProvider
import com.pyassist.trigger.manual.ShortcutBindingStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** 「快捷入口」管理页 ViewModel（Step 45）：磁贴槽位与桌面小组件的绑定查询/改绑/解绑。 */
@HiltViewModel
class ShortcutCenterViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    scriptRepository: ScriptRepository
) : ViewModel() {

    /** 绑定/运行记录版本号：SP 任何变化 +1，驱动各状态流重读（SP 是单源）。 */
    private val bindingsVersion = MutableStateFlow(0)

    /** 全部脚本（绑定选择器数据源）。 */
    val scripts: StateFlow<List<ScriptEntity>> = scriptRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 磁贴槽位列表（slot → scriptId，-1 未绑定）。 */
    val tileSlots: StateFlow<List<Pair<Int, Long>>> = bindingsVersion
        .map { ShortcutBindingStore.tileBindings(ctx) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ShortcutBindingStore.tileBindings(ctx))

    /** 桌面上现存的小组件列表（appWidgetId → scriptId，-1 未绑定）。 */
    val widgets: StateFlow<List<Pair<Int, Long>>> = bindingsVersion
        .map { activeWidgets() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), activeWidgets())

    init {
        viewModelScope.launch { ShortcutBindingStore.observe(ctx).collect { bindingsVersion.value += 1 } }
    }

    private fun activeWidgets(): List<Pair<Int, Long>> {
        val mgr = AppWidgetManager.getInstance(ctx)
        return mgr.getAppWidgetIds(ComponentName(ctx, ScriptWidgetProvider::class.java))
            .map { it to ShortcutBindingStore.widgetScript(ctx, it) }
            .sortedBy { it.first }
    }

    /** 改绑/解绑磁贴槽位（scriptId <= 0 解绑），随即请求系统刷新磁贴显示。 */
    fun bindTile(slot: Int, scriptId: Long) {
        ShortcutBindingStore.bindTile(ctx, slot, scriptId)
        BaseScriptTileService.requestRefreshAll(ctx)
    }

    /** 改绑/解绑小组件（scriptId <= 0 解绑），随即刷新该小组件显示。 */
    fun bindWidget(appWidgetId: Int, scriptId: Long) {
        ShortcutBindingStore.bindWidget(ctx, appWidgetId, scriptId)
        ScriptWidgetProvider.updateAppWidget(ctx, AppWidgetManager.getInstance(ctx), appWidgetId)
    }

    /** 页面前台恢复时重扫一次（小组件可能在后台被添加/移除）。 */
    fun reload() {
        bindingsVersion.value += 1
    }

    /** 上次运行摘要（「上次 ✓ 12:30」），无记录返回 null。 */
    fun lastRunText(scriptId: Long): String? {
        if (scriptId <= 0) return null
        val last = ShortcutBindingStore.lastRun(ctx, scriptId) ?: return null
        if (last.at <= 0) return null
        val mark = if (last.status == LogRepository.STATUS_SUCCESS) "✓" else "✗"
        return "上次 $mark ${timeFormat.format(Date(last.at))}"
    }

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
}
