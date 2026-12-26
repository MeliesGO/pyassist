package com.pyassist.trigger.manual

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 快捷入口绑定关系存储（Step 45）：磁贴槽位×3 / 桌面小组件 / 各脚本上次运行结果。
 * SharedPreferences 单源（绑定类轻量数据沿用项目 SP 惯例；脚本名不冗余存储，展示时按 id 查 Room）。
 * 旧存储（pyassist_prefs 单磁贴 + script_widget_prefs 小组件）在 [migrate] 一次性迁入。
 */
object ShortcutBindingStore {

    private const val PREFS = "shortcut_binding_prefs"
    private const val KEY_MIGRATED = "migrated_v1"
    private const val KEY_TILE_SLOT = "tile_slot_%d_script"     // 槽位 1..TILE_SLOTS → scriptId
    private const val KEY_WIDGET = "widget_%d_script"           // appWidgetId → scriptId
    private const val KEY_LASTRUN_STATUS = "lastrun_%d_status"  // scriptId → RunLogEntity.status
    private const val KEY_LASTRUN_AT = "lastrun_%d_at"          // scriptId → epoch millis

    /** 磁贴槽位数（manifest 里 ScriptTileService/2/3 三个服务一一对应）。 */
    const val TILE_SLOTS = 3

    /** 上次运行结果（status 取值同 LogRepository.STATUS_*）。 */
    data class LastRun(val status: String, val at: Long)

    private val migratedInProcess = AtomicBoolean(false)

    private fun prefs(ctx: Context): SharedPreferences {
        migrate(ctx)
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /**
     * 旧存储迁移（幂等，进程内只检查一次）：
     * pyassist_prefs.tile_script_id → 磁贴槽位 1；script_widget_prefs.widget_*_script → 小组件绑定。
     * @return true 表示本次调用实际执行了迁移（调用方据此做一次性联动清理，如删 Room 旧磁贴触发器行）。
     */
    fun migrate(ctx: Context): Boolean {
        if (migratedInProcess.getAndSet(true)) return false
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_MIGRATED, false)) return false

        val edit = p.edit()
        // 旧磁贴（单槽位）：pyassist_prefs.tile_script_id
        val oldTile = ctx.getSharedPreferences(ScriptTileService.PREFS_NAME, Context.MODE_PRIVATE)
        val oldTileScript = oldTile.getLong(ScriptTileService.KEY_TILE_SCRIPT_ID, -1L)
        if (oldTileScript > 0) {
            edit.putLong(KEY_TILE_SLOT.format(1), oldTileScript)
            oldTile.edit()
                .remove(ScriptTileService.KEY_TILE_SCRIPT_ID)
                .remove(ScriptTileService.KEY_TILE_SCRIPT_NAME)
                .apply()
        }
        // 旧小组件绑定：script_widget_prefs.widget_{id}_script（名称冗余列不迁，展示改查 Room）
        val oldWidget = ctx.getSharedPreferences("script_widget_prefs", Context.MODE_PRIVATE)
        oldWidget.all.keys
            .filter { it.startsWith("widget_") && it.endsWith("_script") }
            .forEach { key ->
                val scriptId = oldWidget.getLong(key, -1L)
                val widgetId = key.removePrefix("widget_").removeSuffix("_script").toIntOrNull()
                if (scriptId > 0 && widgetId != null) edit.putLong(KEY_WIDGET.format(widgetId), scriptId)
            }
        oldWidget.edit().clear().apply()

        edit.putBoolean(KEY_MIGRATED, true).apply()
        return true
    }

    // ─── 磁贴槽位 ───

    /** 绑定磁贴槽位（scriptId <= 0 表示解绑）。slot 越界时静默忽略。 */
    fun bindTile(ctx: Context, slot: Int, scriptId: Long) {
        if (slot !in 1..TILE_SLOTS) return
        prefs(ctx).edit().putLong(KEY_TILE_SLOT.format(slot), scriptId).apply()
    }

    /** 槽位绑定的脚本 id（-1 = 未绑定）。 */
    fun tileScript(ctx: Context, slot: Int): Long =
        if (slot !in 1..TILE_SLOTS) -1L else prefs(ctx).getLong(KEY_TILE_SLOT.format(slot), -1L)

    /** 全部槽位绑定（slot → scriptId），管理页展示用。 */
    fun tileBindings(ctx: Context): List<Pair<Int, Long>> =
        (1..TILE_SLOTS).map { it to tileScript(ctx, it) }

    // ─── 桌面小组件 ───

    /** 绑定小组件（scriptId <= 0 表示解绑）。 */
    fun bindWidget(ctx: Context, appWidgetId: Int, scriptId: Long) {
        prefs(ctx).edit().putLong(KEY_WIDGET.format(appWidgetId), scriptId).apply()
    }

    /** 小组件绑定的脚本 id（-1 = 未绑定）。 */
    fun widgetScript(ctx: Context, appWidgetId: Int): Long =
        prefs(ctx).getLong(KEY_WIDGET.format(appWidgetId), -1L)

    /** 小组件从桌面移除时清理绑定。 */
    fun removeWidget(ctx: Context, appWidgetId: Int) {
        prefs(ctx).edit().remove(KEY_WIDGET.format(appWidgetId)).apply()
    }

    // ─── 上次运行 ───

    /** 记录一次终态（RunFinishNotifier 在执行结束时调用）。 */
    fun recordLastRun(ctx: Context, scriptId: Long, status: String, at: Long) {
        prefs(ctx).edit()
            .putString(KEY_LASTRUN_STATUS.format(scriptId), status)
            .putLong(KEY_LASTRUN_AT.format(scriptId), at)
            .apply()
    }

    /** 上次运行结果（无记录返回 null）。 */
    fun lastRun(ctx: Context, scriptId: Long): LastRun? {
        val p = prefs(ctx)
        val status = p.getString(KEY_LASTRUN_STATUS.format(scriptId), null) ?: return null
        return LastRun(status, p.getLong(KEY_LASTRUN_AT.format(scriptId), 0L))
    }

    // ─── 级联清理 ───

    /** 脚本删除时解除其在所有磁贴槽位/小组件上的绑定（展示方随后刷新为「未绑定」）。 */
    fun unbindScript(ctx: Context, scriptId: Long) {
        val p = prefs(ctx)
        val edit = p.edit()
        (1..TILE_SLOTS).forEach { slot ->
            if (p.getLong(KEY_TILE_SLOT.format(slot), -1L) == scriptId) {
                edit.putLong(KEY_TILE_SLOT.format(slot), -1L)
            }
        }
        p.all.keys.filter { it.startsWith("widget_") }.forEach { key ->
            if (p.getLong(key, -1L) == scriptId) edit.putLong(key, -1L)
        }
        edit.apply()
    }

    /** 绑定/运行记录变化流（管理页实时刷新用；任何 key 变化都触发一次）。 */
    fun observe(ctx: Context): Flow<Unit> = callbackFlow {
        val p = prefs(ctx)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        p.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
