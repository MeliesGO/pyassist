package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.timeline.TimelineCollector
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import javax.inject.Inject

/**
 * 时间线页 ViewModel（全量记忆 T）：直读 dataspace.db「timeline」空间按天分组
 * （App 使用会话按小时聚合 + 位置轨迹点 + 当日通知计数），权限缺口与手动补采入口一并暴露。
 */
@HiltViewModel
class TimelineViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context
) : ViewModel() {

    /** 一条时间线条目（type=app 应用会话 / loc 位置点）。 */
    data class Entry(val type: String, val ts: Long, val label: String, val detail: String)

    /** 一天的分组（hour → entries）+ 当日汇总。 */
    data class Day(
        val label: String, val usageMin: Int, val topApps: List<Pair<String, Int>>,
        val locPoints: Int, val notifyCount: Int, val byHour: List<Pair<Int, List<Entry>>>
    )

    /** 选中第几天前（0=今天 1=昨天 2=前天）。 */
    val dayOffset = MutableStateFlow(0)

    private val _day = MutableStateFlow<Day?>(null)
    val day: StateFlow<Day?> = _day

    private val _collecting = MutableStateFlow(false)
    val collecting: StateFlow<Boolean> = _collecting

    /** 权限缺口（页面顶部提示卡）。 */
    val usageGranted get() = TimelineCollector.usageAccessGranted(ctx)
    val locationGranted get() = TimelineCollector.locationGranted(ctx)

    init {
        reload()
    }

    fun setOffset(off: Int) {
        dayOffset.value = off
        reload()
    }

    /** 手动补采一轮（权限刚授予/想看最新时使用）。 */
    fun collectNow() {
        if (_collecting.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _collecting.value = true
            runCatching { TimelineCollector.collectOnce(ctx) }
            // 权限刚授予时时间线族由死转活，重评常驻心跳冻结/排程（权限态不走 Room 流，需显式触发）
            runCatching { com.pyassist.trigger.schedule.ResidencyHeartbeat.refresh(ctx) }
            _collecting.value = false
            reload()
        }
    }

    /** 读选中日的 timeline 行 + notify 计数，聚合成 Day。 */
    fun reload() {
        viewModelScope.launch(Dispatchers.IO) {
            val cal = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -dayOffset.value)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val from = cal.timeInMillis
            val to = from + 86_400_000L
            val rows = mutableListOf<Pair<Long, JSONObject>>()
            var notifyCount = 0
            runCatching {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    File(ctx.filesDir, "dataspace.db").absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                db.rawQuery(
                    "SELECT ts, data FROM entries WHERE space='timeline' AND ts>=? AND ts<? ORDER BY ts ASC LIMIT 2000",
                    arrayOf(from.toString(), to.toString())
                ).use { c ->
                    while (c.moveToNext()) rows += c.getLong(0) to JSONObject(c.getString(1))
                }
                db.rawQuery(
                    "SELECT COUNT(*) FROM entries WHERE space='notify' AND ts>=? AND ts<?",
                    arrayOf(from.toString(), to.toString())
                ).use { c ->
                    if (c.moveToFirst()) notifyCount = c.getInt(0)
                }
                db.close()
            }
            val calNow = Calendar.getInstance()
            fun hm(ms: Long): String {
                calNow.timeInMillis = ms
                return "%02d:%02d".format(calNow.get(Calendar.HOUR_OF_DAY), calNow.get(Calendar.MINUTE))
            }
            val appDur = mutableMapOf<String, Long>()
            var locPoints = 0
            val byHour = sortedMapOf<Int, MutableList<Entry>>(compareByDescending { it })
            rows.forEach { (rowTs, o) ->
                when (o.optString("type")) {
                    "app" -> {
                        val pkg = o.optString("pkg")
                        val durS = o.optLong("dur_s")
                        appDur[pkg] = (appDur[pkg] ?: 0L) + durS
                        val h = Calendar.getInstance().apply { timeInMillis = o.optLong("start") }
                            .get(Calendar.HOUR_OF_DAY)
                        byHour.getOrPut(h) { mutableListOf() } += Entry(
                            "app", o.optLong("start"),
                            pkg, "${hm(o.optLong("start"))} – ${hm(o.optLong("end"))} · ${durS / 60} 分钟"
                        )
                    }
                    "loc" -> {
                        locPoints++
                        val h = Calendar.getInstance().apply { timeInMillis = rowTs }
                            .get(Calendar.HOUR_OF_DAY)
                        byHour.getOrPut(h) { mutableListOf() } += Entry(
                            "loc", rowTs,
                            "位置", "(%.4f, %.4f) 精度 %dm".format(
                                o.optLong("lat") / 1e6, o.optLong("lng") / 1e6, o.optInt("acc")
                            )
                        )
                    }
                }
            }
            val label = when (dayOffset.value) {
                0 -> "今天"
                1 -> "昨天"
                2 -> "前天"
                else -> "${dayOffset.value} 天前"
            }
            _day.value = Day(
                label = label,
                usageMin = (appDur.values.sum() / 60).toInt(),
                topApps = appDur.entries.sortedByDescending { it.value }.take(3)
                    .map { it.key to (it.value / 60).toInt() },
                locPoints = locPoints,
                notifyCount = notifyCount,
                byHour = byHour.entries.sortedByDescending { it.key }
                    .map { it.key to it.value.sortedByDescending { e -> e.ts } }
            )
        }
    }
}
