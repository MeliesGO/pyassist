package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.notify.NotifyMuteStore
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import javax.inject.Inject

/**
 * 通知中心页 ViewModel（F）：直读 dataspace.db「notify」空间（主进程只读连接，与面板数据源同模式）
 * 做包名/标题聚合；静音规则管理（NotifyMuteStore）；AI 摘要（internal:assistant 静默 agent，
 * 白名单限查询工具，报告从 __PA__ say 行提取）。
 */
@HiltViewModel
class NotifyCenterViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus
) : ViewModel() {

    /** 一行通知镜像（与 NotifyListenerService 的 dspace 写入同契约）。 */
    data class NotifyRow(val ts: Long, val pkg: String, val title: String, val text: String, val muted: Boolean)

    /** 按包聚合（count 含已静音；topTitles 供快速识别噪音源）。 */
    data class PkgStat(val pkg: String, val count: Int, val mutedCount: Int, val latest: Long, val topTitles: List<Pair<String, Int>>)

    /** 高频标题（pkg, title, count）。 */
    data class HotTitle(val pkg: String, val title: String, val count: Int, val muted: Boolean)

    /** 1=今天 7=近 7 天。 */
    val rangeDays = MutableStateFlow(1)

    private val _pkgStats = MutableStateFlow<List<PkgStat>>(emptyList())
    val pkgStats: StateFlow<List<PkgStat>> = _pkgStats

    private val _hotTitles = MutableStateFlow<List<HotTitle>>(emptyList())
    val hotTitles: StateFlow<List<HotTitle>> = _hotTitles

    private val _rules = MutableStateFlow<List<NotifyMuteStore.Rule>>(emptyList())
    val rules: StateFlow<List<NotifyMuteStore.Rule>> = _rules

    private val _summary = MutableStateFlow<String?>(null)
    val summary: StateFlow<String?> = _summary

    private val _summarizing = MutableStateFlow(false)
    val summarizing: StateFlow<Boolean> = _summarizing

    private val _total = MutableStateFlow(0)
    val total: StateFlow<Int> = _total

    private val _mutedTotal = MutableStateFlow(0)
    val mutedTotal: StateFlow<Int> = _mutedTotal

    /** 通知监听是否已授权（未授权时聚合恒空，页面提示去开权限）。 */
    val listenerEnabled: Boolean
        get() = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx)
            .contains(ctx.packageName)

    private val ep get() = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)

    init {
        reload()
        loadRules()
    }

    fun setRange(days: Int) {
        rangeDays.value = days
        reload()
    }

    fun loadRules() {
        _rules.value = NotifyMuteStore.get(ctx).list().sortedByDescending { it.createdAt }
    }

    fun mute(pkg: String, keyword: String) {
        NotifyMuteStore.get(ctx).add(pkg, keyword)
        loadRules()
        reload()
    }

    fun toggleRule(id: Long, enabled: Boolean) {
        NotifyMuteStore.get(ctx).setEnabled(id, enabled)
        loadRules()
    }

    fun removeRule(id: Long) {
        NotifyMuteStore.get(ctx).remove(id)
        loadRules()
    }

    /** 直读 dataspace.db 聚合一屏数据（包统计/高频标题/总量；读取失败按空降级）。 */
    fun reload() {
        viewModelScope.launch(Dispatchers.IO) {
            val since = System.currentTimeMillis() - rangeDays.value * 86_400_000L
            val rows = mutableListOf<NotifyRow>()
            runCatching {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    File(ctx.filesDir, "dataspace.db").absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                db.rawQuery(
                    "SELECT ts, data FROM entries WHERE space='notify' AND ts>=? ORDER BY ts DESC LIMIT 1500",
                    arrayOf(since.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val o = JSONObject(c.getString(1))
                        rows += NotifyRow(
                            c.getLong(0), o.optString("package"), o.optString("title"),
                            o.optString("text"), o.optBoolean("muted")
                        )
                    }
                }
                db.close()
            }
            _total.value = rows.size
            _mutedTotal.value = rows.count { it.muted }
            _pkgStats.value = rows.groupBy { it.pkg }.map { (pkg, rs) ->
                val titles = rs.filter { it.title.isNotBlank() }.groupingBy { it.title }.eachCount()
                PkgStat(
                    pkg, rs.size, rs.count { it.muted }, rs.maxOf { it.ts },
                    titles.entries.sortedByDescending { it.value }.take(2).map { it.key to it.value }
                )
            }.sortedByDescending { it.count }
            val mutedKeys = NotifyMuteStore.get(ctx).list().filter { it.enabled }
                .map { it.pkg to it.keyword }.toSet()
            _hotTitles.value = rows.filter { it.title.isNotBlank() }
                .groupBy { it.pkg to it.title }
                .map { (k, v) ->
                    HotTitle(k.first, k.second, v.size,
                        mutedKeys.contains(k.first to k.second) || mutedKeys.contains(k.first to ""))
                }
                .filter { it.count >= 3 }
                .sortedByDescending { it.count }
                .take(10)
        }
    }

    /** AI 摘要：internal:assistant 静默 agent（白名单限查询工具），报告进 summary 卡。 */
    fun summarize() {
        if (_summarizing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _summarizing.value = true
            try {
                val prompt = "【通知摘要】请总结本机最近 ${rangeDays.value} 天的通知：query_data 查 notify 空间" +
                    "（since=-${rangeDays.value}d, order=desc, limit=500）。输出：1) 值得关注的通知" +
                    "（按重要度列 3-5 条，注明来源应用）2) 噪音统计（哪些应用/标题在刷屏，各多少次）" +
                    "3) 静音建议（哪些值得一键静音）。简洁分点，别客套。"
                val extras = mapOf(
                    TriggerManager.KEY_TRIGGER to "manual",
                    "voice_command" to prompt,
                    "force_agent" to "1",
                    "skill_name" to "通知摘要",
                    "skill_tools" to org.json.JSONArray(
                        listOf("query_data", "data_stats", "think", "update_plan")
                    ).toString(),
                    "voice_config" to VoiceWakeService.assistantConfigJson(ctx, silent = true)
                )
                val logId = executionBus.startExecutionWithPath(
                    0L, "internal:assistant", "通知摘要", "manual", extras,
                    timeoutMs = 10 * 60 * 1000L
                )
                val dao = ep.runLogDao()
                val deadline = System.currentTimeMillis() + 8 * 60 * 1000L
                var log = dao.getById(logId)
                while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                    delay(1000)
                    log = dao.getById(logId)
                }
                _summary.value = when {
                    log == null -> "（运行记录缺失）"
                    log.status != "SUCCESS" -> "摘要失败（${log.status}）\n" + log.output.takeLast(300)
                    else -> com.pyassist.webide.McpTools.extractTaskReport(log.output)
                        ?: "（未解析到摘要）\n" + log.output.takeLast(300)
                }
            } finally {
                _summarizing.value = false
            }
        }
    }
}
