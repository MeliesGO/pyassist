package com.pyassist.trigger.manual

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import android.widget.Toast
import com.pyassist.MainActivity
import com.pyassist.R
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.panel.ActionCard2
import com.pyassist.ui.panel.PanelIcons
import com.pyassist.ui.panel.PanelScripts
import com.pyassist.ui.panel.PanelState
import com.pyassist.ui.panel.PanelStateMerge
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.panel.ToggleCard2
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 面板 4.0 R4 卡级小组件：一个实例绑定「某面板的某张卡」，RemoteViews 降级渲染
 * 原语子集（label/状态值/进度条）；点整卡经 MainActivity 深链进面板页。
 * toggle/action 卡（script 非空）右上角有 ⚡执行按钮：[ACTION_RUN_CARD] 广播 → [runCard] 直点执行，
 * 不必深链进面板（执行中进度条转不确定态即时反馈，结束后 [refreshForPanel] 重绘回真实值）。
 * 状态刷新：面板页状态回流钩子调 [refreshForPanel]（面板打开期间实时）+ 组件被拉起时自刷；
 * 绑定关系存 panel_card_widgets prefs（配置页写入；面板删除后由 [clearForPanel] 解绑清理）。
 */
class PanelCardWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, appWidgetIds: IntArray) {
        // updateWidget 内有 PanelStore.load + 状态文件读盘，goAsync 挪到 IO 线程，不堵主线程
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                appWidgetIds.forEach { updateWidget(ctx, mgr, it) }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDeleted(ctx: Context, appWidgetIds: IntArray) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        appWidgetIds.forEach { prefs.edit().remove(key(it)).apply() }
    }

    /** ⚡执行按钮广播入口：取绑定信息后进 IO 协程跑 [runCard]，goAsync 保活到执行结束。 */
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION_RUN_CARD) {
            if (!IntentAuth.verify(ctx, intent)) return
            val panelPath = intent.getStringExtra(EXTRA_PATH)
            val cardId = intent.getStringExtra(EXTRA_CARD_ID)
            if (panelPath.isNullOrBlank() || cardId.isNullOrBlank()) return
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    runCard(ctx.applicationContext, panelPath, cardId)
                } finally {
                    pending.finish()
                }
            }
            return
        }
        super.onReceive(ctx, intent)
    }

    companion object {
        private const val PREFS = "panel_card_widgets"
        private fun key(appWidgetId: Int) = "binding_$appWidgetId"

        const val ACTION_OPEN = PanelListWidgetProvider.ACTION_OPEN
        const val EXTRA_PATH = PanelListWidgetProvider.EXTRA_PATH
        const val EXTRA_DIR = PanelListWidgetProvider.EXTRA_DIR

        /** 卡级小组件「执行」按钮广播 action / 卡片 id extra（面板路径 extra 复用 [EXTRA_PATH]）。 */
        const val ACTION_RUN_CARD = "com.pyassist.action.WIDGET_RUN_CARD"
        const val EXTRA_CARD_ID = "cardId"

        /** 绑定：面板 panel.json 路径 + 卡片 id。 */
        fun bind(ctx: Context, appWidgetId: Int, panelPath: String, cardId: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(key(appWidgetId), "$panelPath\n$cardId").apply()
        }

        fun binding(ctx: Context, appWidgetId: Int): Pair<String, String>? {
            val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(key(appWidgetId), null) ?: return null
            val lines = raw.split("\n")
            return Pair(lines[0], lines.getOrElse(1) { "" })
        }

        /** 外部直调入口共用的协程域：refreshForPanel / refreshOne 统一在此切 IO。 */
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * 面板页状态回流后刷新绑定该面板的全部实例（同进程直调，无广播开销）。
         * 调用方可能在主线程（面板页状态回调直调），内部自行切 IO，调用方无需关心线程。
         */
        fun refreshForPanel(ctx: Context, panelId: String) {
            val appCtx = ctx.applicationContext
            ioScope.launch {
                val mgr = AppWidgetManager.getInstance(appCtx)
                val ids = mgr.getAppWidgetIds(ComponentName(appCtx, PanelCardWidgetProvider::class.java))
                ids.forEach { id ->
                    val binding = binding(appCtx, id) ?: return@forEach
                    val dirName = File(binding.first).parentFile?.name ?: return@forEach
                    if (dirName == panelId) updateWidget(appCtx, mgr, id)
                }
            }
        }

        /** 配置完成/解绑后刷新单个实例（内部切 IO，任意线程可调）。 */
        fun refreshOne(ctx: Context, appWidgetId: Int) {
            val appCtx = ctx.applicationContext
            ioScope.launch { updateWidget(appCtx, AppWidgetManager.getInstance(appCtx), appWidgetId) }
        }

        /**
         * 面板删除后的绑定清理：遍历 panel_card_widgets prefs，把所有指向 panelPath 的实例
         * 解除绑定并触发刷新（解绑后刷新走「未绑定」分支）。供 ScriptListViewModel.deletePanel 调用；
         * 解绑后的刷新不再读盘，任意线程可调。
         */
        fun clearForPanel(ctx: Context, panelPath: String) {
            val appCtx = ctx.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val mgr = AppWidgetManager.getInstance(appCtx)
            prefs.all.forEach { (k, v) ->
                val id = k.removePrefix("binding_").toIntOrNull() ?: return@forEach
                val raw = v as? String ?: return@forEach
                if (raw.substringBefore("\n") != panelPath) return@forEach
                prefs.edit().remove(k).apply()
                updateWidget(appCtx, mgr, id)
            }
        }

        /** 卡片的「主状态键」（渲染状态值用）：与 App 内面板同一套解析（PanelState.primaryKey）。 */
        fun primaryKey(card: com.pyassist.ui.panel.CardSpec2): String =
            com.pyassist.ui.panel.PanelState.primaryKey(card)

        /**
         * 渲染单个实例（IO 线程）。running=true 仅 runCard 执行中调用：可执行卡的进度条强制
         * 不确定态作即时反馈（真实状态值照常渲染——toggle 乐观落盘后这里已能读到新值）。
         */
        private fun updateWidget(ctx: Context, mgr: AppWidgetManager, appWidgetId: Int, running: Boolean = false) {
            val views = RemoteViews(ctx.packageName, R.layout.widget_panel_card)
            val binding = binding(ctx, appWidgetId)
            if (binding == null) {
                views.setTextViewText(R.id.widget_card_label, "未绑定（重新添加小组件）")
                views.setViewVisibility(R.id.widget_card_value, android.view.View.GONE)
                views.setViewVisibility(R.id.widget_card_progress, android.view.View.GONE)
                mgr.updateAppWidget(appWidgetId, views)
                return
            }
            val (panelPath, cardId) = binding
            // 绑定存的绝对路径可能已随面板迁入 `<ws>/panels`：失踪按目录名兜底解析
            val resolved = com.pyassist.ui.panel.PanelDirs.resolvePanelFile(ctx, panelPath)
            try {
                val panelDir = resolved.parentFile
                val result = PanelStore.load(resolved)
                val card = result.sections.asSequence()
                    .flatMap { it.cards }
                    .firstOrNull { it.card?.id == cardId }?.card
                if (card == null) {
                    views.setTextViewText(R.id.widget_card_label, "卡片不存在（可能已删除）")
                    mgr.updateAppWidget(appWidgetId, views)
                    return
                }
                views.setTextViewText(R.id.widget_card_label, card.label.ifBlank { card.id })
                views.setImageViewResource(
                    R.id.widget_card_icon,
                    PanelIcons.resolve(card.icon) ?: PanelIcons.fallbackRes
                )
                val stateFile = File(ctx.filesDir, "panel_state/${panelDir?.name}.json")
                val values = readStateValues(stateFile)
                val pk = primaryKey(card)
                val value = values[pk]
                // toggle 类状态值按词表译为开/关，不裸显 true/false
                val display = when {
                    value == null -> "—"
                    card is ToggleCard2 -> if (PanelState.isOn(value)) "开" else "关"
                    else -> value
                }
                views.setTextViewText(R.id.widget_card_value, display)
                // 可执行卡（toggle/action 且绑了脚本）：右上角 ⚡按钮直点执行（显式广播回本 Provider）
                val runnable = when (card) {
                    is ToggleCard2 -> card.script.isNotBlank()
                    is ActionCard2 -> card.script.isNotBlank()
                    else -> false
                }
                if (runnable) {
                    views.setViewVisibility(R.id.widget_card_run, android.view.View.VISIBLE)
                    views.setImageViewResource(
                        R.id.widget_card_run,
                        if (card is ToggleCard2) R.drawable.ic_pan_power else R.drawable.ic_pan_play
                    )
                    views.setOnClickPendingIntent(
                        R.id.widget_card_run,
                        PendingIntent.getBroadcast(
                            ctx,
                            appWidgetId,
                            Intent(ctx, PanelCardWidgetProvider::class.java)
                                .setAction(ACTION_RUN_CARD)
                                .putExtra(EXTRA_PATH, resolved.absolutePath)
                                .putExtra(EXTRA_CARD_ID, cardId)
                                .also { IntentAuth.attach(ctx, it) },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                } else {
                    views.setViewVisibility(R.id.widget_card_run, android.view.View.GONE)
                }
                // 进度条：执行中强制不确定态（即时反馈）；否则状态值可解析为数字且卡型带进度语义
                // （progress/custom-progress/composite 内 progress）才显示
                val num = value?.toFloatOrNull()
                val progressSpec = findProgress(card)
                if (running && runnable) {
                    views.setViewVisibility(R.id.widget_card_progress, android.view.View.VISIBLE)
                    // RemoteViews 进度条 API：setProgressBar(viewId, max, progress, indeterminate)
                    views.setProgressBar(R.id.widget_card_progress, 0, 0, true)
                } else if (num != null && progressSpec != null) {
                    views.setViewVisibility(R.id.widget_card_progress, android.view.View.VISIBLE)
                    views.setProgressBar(R.id.widget_card_progress, progressSpec.toInt(), num.toInt(), false)
                } else {
                    views.setViewVisibility(R.id.widget_card_progress, android.view.View.GONE)
                }
                views.setTextViewText(
                    R.id.widget_card_panel,
                    "「${result.spec.name}」· 点按打开" + if (runnable) " · ⚡执行" else ""
                )
            } catch (e: Exception) {
                views.setTextViewText(R.id.widget_card_label, "加载失败")
                views.setTextViewText(R.id.widget_card_value, e.message ?: "")
            }
            // 点整卡深链进面板（复用面板列表小组件的 ACTION_OPEN 通道）
            val pi = PendingIntent.getActivity(
                ctx,
                appWidgetId,
                Intent(ctx, MainActivity::class.java)
                    .setAction(ACTION_OPEN)
                    .putExtra(EXTRA_PATH, resolved.absolutePath)
                    .putExtra(EXTRA_DIR, resolved.parent)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_card_root, pi)
            mgr.updateAppWidget(appWidgetId, views)
        }

        /** 卡内进度规格（ProgressBar 的 max）：status 无、custom 进度、composite 首个 progress。 */
        private fun findProgress(card: com.pyassist.ui.panel.CardSpec2): Float? = when (card) {
            is com.pyassist.ui.panel.CustomCard2 -> card.progress?.max
            is com.pyassist.ui.panel.CompositeCard2 -> firstProgress(card.tree)
            else -> null
        }

        private fun firstProgress(nodes: List<com.pyassist.ui.panel.PrimitiveNode>): Float? {
            for (n in nodes) {
                when (n) {
                    is com.pyassist.ui.panel.ProgressNode -> return n.max
                    is com.pyassist.ui.panel.GaugeNode -> return n.max
                    is com.pyassist.ui.panel.RowNode -> firstProgress(n.children)?.let { return it }
                    is com.pyassist.ui.panel.ColumnNode -> firstProgress(n.children)?.let { return it }
                    is com.pyassist.ui.panel.BoxNode -> firstProgress(n.children)?.let { return it }
                    else -> {}
                }
            }
            return null
        }

        /**
         * 读 panel_state/{面板id}.json 的 values；文件可能写到一半（半截 JSON），解析失败按无状态
         * 降级（小组件显示「—」/toggle 取反以无状态为关），不拖垮调用方。
         */
        private fun readStateValues(stateFile: File): Map<String, String> = try {
            if (stateFile.exists()) {
                val obj = org.json.JSONObject(stateFile.readText()).optJSONObject("values")
                    ?: org.json.JSONObject()
                mutableMapOf<String, String>().also { m ->
                    for (k in obj.keys()) m[k] = obj.optString(k)
                }
            } else emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }

        /** Toast 必须切主线程弹（runCard 跑在 IO 线程）。 */
        private fun toastMain(ctx: Context, msg: String) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }

        /**
         * 小组件 ⚡执行落点（IO 线程，onReceive goAsync 包裹）：toggle 卡按当前状态取反执行并
         * 乐观落盘 newVal（PanelStateMerge 与面板页/Python panel.py 同一把文件锁；脚本 panel.set
         * 随后确认，面板页 FileObserver 同步卡面）；action 卡直接执行。
         * ⚠️ action 卡的 confirm 确认文案在小组件不弹——RemoteViews 无对话框能力，点了就跑。
         * 执行前把该卡所有小组件实例的进度条转不确定态（即时反馈）；无论成败 finally 都
         * refreshForPanel 重绘回真实状态值/进度。
         */
        private suspend fun runCard(ctx: Context, panelPath: String, cardId: String) {
            // 绑定存的绝对路径可能已随面板迁入 `<ws>/panels`：失踪按目录名兜底解析
            val resolvedFile = com.pyassist.ui.panel.PanelDirs.resolvePanelFile(ctx, panelPath)
            val panelDir = resolvedFile.parentFile
            val panelId = panelDir?.name ?: ""
            try {
                val result = PanelStore.load(resolvedFile)
                val card = result.sections.asSequence()
                    .flatMap { it.cards }
                    .firstOrNull { it.card?.id == cardId }?.card
                val script = when (card) {
                    is ToggleCard2 -> card.script
                    is ActionCard2 -> card.script
                    else -> null
                }
                val fixed = when (card) {
                    is ToggleCard2 -> card.fixed
                    is ActionCard2 -> card.fixed
                    else -> null
                }
                if (card == null || panelDir == null || script.isNullOrBlank() || fixed == null) {
                    toastMain(ctx, "该卡不支持小组件执行")
                    return
                }
                val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
                val repo = ep.scriptRepository()
                // 解析脚本引用：本地文件名 / @uuid 库引用 / 裸名兜底（与面板页同一套 PanelScripts.resolve）
                val resolved = PanelScripts.resolve(repo, panelDir.absolutePath, script)
                if (!resolved.file.exists()) {
                    toastMain(ctx, "脚本不存在: $script")
                    return
                }
                if (resolved.entityId > 0) repo.incrementRunCount(resolved.entityId)
                val stateDir = File(ctx.filesDir, "panel_state").apply { mkdirs() }
                // 面板上下文 extras：脚本内 pyassist.panel.set 依赖 __panel_id / __panel_state_dir
                val extras = fixed.toMutableMap()
                extras["trigger"] = "panel_widget"
                extras["__panel_id"] = panelId
                extras["__panel_state_dir"] = stateDir.absolutePath
                if (card is ToggleCard2) {
                    val pk = primaryKey(card)
                    val newVal = (!PanelState.isOn(readStateValues(File(stateDir, "$panelId.json"))[pk])).toString()
                    if (card.binding.isNotBlank()) extras[card.binding] = newVal
                    PanelStateMerge.mergeValues(stateDir, panelId, mapOf(pk to newVal))  // 乐观落盘
                }
                if (resolved.entityName.isNotBlank()) extras["__display_name"] = resolved.entityName
                // 执行中即时反馈：该卡绑定的全部小组件实例进度条转不确定态
                val mgr = AppWidgetManager.getInstance(ctx)
                mgr.getAppWidgetIds(ComponentName(ctx, PanelCardWidgetProvider::class.java)).forEach { id ->
                    val b = binding(ctx, id) ?: return@forEach
                    if (b.first == panelPath && b.second == cardId) updateWidget(ctx, mgr, id, running = true)
                }
                val bus = ep.executionBus()
                val logId = bus.startExecutionWithPath(
                    scriptId = resolved.entityId, customScriptPath = resolved.file.absolutePath,
                    displayName = card.label.ifBlank { resolved.entityName.ifBlank { resolved.file.nameWithoutExtension } },
                    triggerType = "panel_widget", extras = extras
                )
                val st = withTimeoutOrNull(120_000) { bus.statusEvents.first { it.logId == logId }.status }
                if (st != "SUCCESS") toastMain(ctx, "执行失败：${st ?: "超时"}")
            } catch (t: Throwable) {
                toastMain(ctx, "执行异常：${t.message ?: t.javaClass.simpleName}")
            } finally {
                if (panelId.isNotBlank()) refreshForPanel(ctx, panelId)
            }
        }
    }
}
