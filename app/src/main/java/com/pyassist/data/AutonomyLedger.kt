package com.pyassist.data

import com.pyassist.data.db.BehaviorStatRow
import com.pyassist.data.db.HeadlessRunRow
import com.pyassist.data.db.InternalCompletionRow
import com.pyassist.data.db.ProposalStatusCount
import com.pyassist.data.db.SkillEntity
import com.pyassist.engine.AgentEventParser
import org.json.JSONObject
import java.util.Calendar

/**
 * 自主账本聚合纯逻辑（S4b：agent 每一笔自主开销可对账——设计评审「收益不可证伪」的解法）。
 * 四类账目：① 无头任务账（run_logs scriptId<=0 + ai_usage.jsonl 按时间窗归属 token）
 * ② 提案账（proposals 状态计数）③ 技能账（skills.useCount/lastUsedAt，90 天零触发标灰）
 * ④ 行为指标（run_logs + run_steps 纯查询计算，不加埋点）。
 * 全部纯函数（JVM 单测直测）；IO（Room/文件）在 ViewModel 侧，这里只收投影。
 */
object AutonomyLedger {

    const val STALE_DAYS = 90
    private const val DAY_MS = 24L * 60 * 60 * 1000
    /** 归属窗口上限：RUNNING 行 finishedAt=0 时的兜底窗口长（与助手 30 分钟强杀同量级）。 */
    private const val RUN_WINDOW_CAP_MS = 30L * 60 * 1000

    // ─── token 用量记录（filesDir/ai_usage.jsonl；pyext/openai_llm._record_usage 写入） ───

    /** 一条 LLM 调用用量（jsonl 行 {ts秒, model, prompt, completion} → 毫秒）。 */
    data class UsageRec(val tsMs: Long, val model: String, val prompt: Int, val completion: Int) {
        val tokens: Long get() = prompt.toLong() + completion
    }

    /** 解析一行 ai_usage.jsonl；坏行/缺字段归 null（与设置页汇总同款宽容）。 */
    fun parseUsageLine(line: String): UsageRec? = try {
        val o = JSONObject(line)
        val ts = o.optLong("ts")
        if (ts <= 0) null
        else UsageRec(ts * 1000, o.optString("model"), o.optInt("prompt"), o.optInt("completion"))
    } catch (_: Exception) {
        null
    }

    // ─── 每晚 token 开销（近 N 天日分桶；全部 LLM 调用，不做任务归属） ───

    /** 一天的开销桶（dayStartMs=本地当日 0 点；label=MM-dd 展示）。 */
    data class DayBucket(val dayStartMs: Long, val label: String, val calls: Int, val tokens: Long)

    /** 近 days 天（含今天）按本地日界分桶；空桶补零，窗口外记录丢弃。返回按日升序。 */
    fun dailyBuckets(usage: List<UsageRec>, days: Int, nowMs: Long): List<DayBucket> {
        val todayStart = dayStartOf(nowMs)
        val windowStart = todayStart - (days - 1) * DAY_MS
        val byDay = HashMap<Long, Pair<Int, Long>>()
        usage.forEach { u ->
            if (u.tsMs < windowStart) return@forEach
            val d = dayStartOf(u.tsMs)
            val (c, t) = byDay[d] ?: (0 to 0L)
            byDay[d] = (c + 1) to (t + u.tokens)
        }
        return (0 until days).map { i ->
            val d = windowStart + i * DAY_MS
            val (c, t) = byDay[d] ?: (0 to 0L)
            DayBucket(d, dayLabel(d), c, t)
        }
    }

    private fun dayStartOf(ms: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun dayLabel(dayStartMs: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = dayStartMs }
        return "%02d-%02d".format(c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    // ─── ① 无头任务账（⚠️ 文档外决策：token 按时间窗归属） ───

    /** 一笔无头任务账：来源/时长/状态 + 归属到的 LLM 调用数与 token + 产出摘要。 */
    data class TaskEntry(
        val logId: Long,
        val source: String,
        val sourceLabel: String,
        val startedAt: Long,
        val durationMs: Long,
        val status: String,
        val llmCalls: Int,
        val tokens: Long,
        val summary: String
    )

    /**
     * 聚合无头任务账。token 归因（用量记录无任务标识，最简方案）：
     * usage.ts 落在 run 窗口 [startedAt, finishedAt]（finishedAt=0 用 startedAt+30min 封顶 now）内即归属；
     * 多任务窗口重叠时归 startedAt 最新（后启动者优先）；一条用量只归一个任务，与趋势总量可对账。
     */
    fun taskLedger(runs: List<HeadlessRunRow>, usage: List<UsageRec>, nowMs: Long): List<TaskEntry> {
        data class Win(val run: HeadlessRunRow, val end: Long)
        val wins = runs.map { r ->
            Win(r, if (r.finishedAt > 0) r.finishedAt else minOf(nowMs, r.startedAt + RUN_WINDOW_CAP_MS))
        }
        val attributed = HashMap<Long, Pair<Int, Long>>()
        usage.forEach { u ->
            val hit = wins.filter { u.tsMs in it.run.startedAt..it.end }
                .maxByOrNull { it.run.startedAt } ?: return@forEach
            val (c, t) = attributed[hit.run.id] ?: (0 to 0L)
            attributed[hit.run.id] = (c + 1) to (t + u.tokens)
        }
        return runs.map { r ->
            val (c, t) = attributed[r.id] ?: (0 to 0L)
            TaskEntry(
                logId = r.id, source = r.triggerType, sourceLabel = sourceLabelOf(r.triggerType),
                startedAt = r.startedAt,
                durationMs = maxOf(0L, (if (r.finishedAt > 0) r.finishedAt else nowMs) - r.startedAt),
                status = r.status, llmCalls = c, tokens = t, summary = summaryOf(r.outputTail)
            )
        }
    }

    /** 无头通道来源标签（triggerType → 中文；与 LogTaxonomy 注释里的通道清单同族）。 */
    fun sourceLabelOf(triggerType: String): String = when (triggerType) {
        "REFLECTION" -> "每日反思"
        "GOAL" -> "目标推进"
        "MEMDISTILL" -> "记忆清理"
        "SCHEDULE" -> "定时任务"
        "VOICE" -> "语音助手"
        "mcp" -> "MCP 任务"
        "manual" -> "手动任务"
        "EVENT", "NOTIFICATION", "PY_EVENT" -> "实时任务"
        else -> triggerType.ifBlank { "未知" }
    }

    /** 产出摘要：输出尾部提取最终 say（AgentEventParser 同口径）；无 say 回落最后一个文本行。 */
    fun summaryOf(outputTail: String): String {
        val say = AgentEventParser.extractSay(outputTail)?.take(120)
        if (!say.isNullOrBlank()) return say
        return outputTail.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("__PA__") && !it.startsWith("[agent] 工具调用") }
            .lastOrNull()?.take(120) ?: ""
    }

    // ─── ② 提案账 ───

    /** 提案账（全量；proposals 表有 200 条 handled 裁剪，计数即近史）。采纳率 = 采纳/(采纳+忽略)，待处理不进分母。 */
    data class ProposalLedger(val submitted: Int, val adopted: Int, val ignored: Int, val pending: Int) {
        val handled: Int get() = adopted + ignored
        val adoptRate: Float get() = if (handled == 0) 0f else adopted.toFloat() / handled
    }

    fun proposalLedger(counts: List<ProposalStatusCount>): ProposalLedger {
        var adopted = 0; var ignored = 0; var pending = 0
        counts.forEach {
            when (it.status) {
                1 -> adopted = it.cnt
                2 -> ignored = it.cnt
                0 -> pending = it.cnt
            }
        }
        return ProposalLedger(adopted + ignored + pending, adopted, ignored, pending)
    }

    // ─── ③ 技能账（90 天零触发标灰建议清理；只标记不自动删） ───

    /** 一行技能账（stale=true → UI 标灰 + 「建议清理」标记）。 */
    data class SkillEntry(
        val id: Long, val name: String, val useCount: Int, val lastUsedAt: Long, val stale: Boolean
    )

    /** 技能触发榜：useCount 降序（同名按名称）；stale = 从未触发 或 最近触发早于 staleDays 天前。 */
    fun skillLedger(skills: List<SkillEntity>, nowMs: Long, staleDays: Int = STALE_DAYS): List<SkillEntry> {
        val cutoff = nowMs - staleDays * DAY_MS
        return skills
            .map { SkillEntry(it.id, it.name, it.useCount, it.lastUsedAt, it.lastUsedAt < cutoff) }
            .sortedWith(compareByDescending<SkillEntry> { it.useCount }.thenBy { it.name })
    }

    // ─── ④ 行为指标（纯查询计算，无埋点） ───

    /** 行为指标：完成率/工具失败率/确认弹窗接受率（近似口径，见 DANGER_CONFIRM_TOOLS 注释）/平均轮次。 */
    data class BehaviorMetrics(
        val tasksTotal: Int,
        val tasksSucceeded: Int,
        val toolOk: Int,
        val toolFail: Int,
        val confirmAllowed: Int,
        val confirmDenied: Int,
        val confirmTimeout: Int,
        val avgRounds: Double
    ) {
        val completionRate: Float get() = if (tasksTotal == 0) 0f else tasksSucceeded.toFloat() / tasksTotal
        val toolCalls: Int get() = toolOk + toolFail
        val toolFailRate: Float get() = if (toolCalls == 0) 0f else toolFail.toFloat() / toolCalls
        val confirmTotal: Int get() = confirmAllowed + confirmDenied + confirmTimeout
        val confirmAcceptRate: Float get() =
            if (confirmTotal == 0) 0f else confirmAllowed.toFloat() / confirmTotal
    }

    /** 聚合行为指标：平均轮次 = 工具调用总数 / 同期无头任务数（近似：一轮 LLM 平均一次工具调用）。 */
    fun behaviorMetrics(
        completion: InternalCompletionRow?,
        stats: BehaviorStatRow?,
        internalRuns: Int
    ): BehaviorMetrics {
        val rounds = if (internalRuns > 0 && stats != null) stats.toolCalls.toDouble() / internalRuns else 0.0
        return BehaviorMetrics(
            tasksTotal = completion?.total ?: 0,
            tasksSucceeded = completion?.succeeded ?: 0,
            toolOk = stats?.toolOk ?: 0,
            toolFail = stats?.toolFail ?: 0,
            confirmAllowed = stats?.confirmAllowed ?: 0,
            confirmDenied = stats?.confirmDenied ?: 0,
            confirmTimeout = stats?.confirmTimeout ?: 0,
            avgRounds = rounds
        )
    }

    /**
     * 危险确认工具名单（确认弹窗「允许」的近似口径：这些工具调用成功 = 弹窗被放行）。
     * ⚠️ 近似：技能白名单预授权/任务内缓存放行的不弹窗成功也计入分子，接受率偏乐观，UI 已标注。
     * 名单必须与 pyext/agent.py _DANGER_LEVEL（mid+high）保持一致——漂移由 tools/tests/test_autonomy_ledger.py 钉死。
     */
    val DANGER_CONFIRM_TOOLS: List<String> = listOf(
        "run_script", "run_workflow", "run_panel_card", "run_webapp_script", "verify_webapp",
        "ensure_imports", "install_package", "stop_execution", "create_skill",
        "goal_create", "goal_archive", "download_file", "ws_run",
        "svc_create", "svc_deploy", "svc_start", "svc_restart", "svc_stop", "notify_dismiss",
        "call_device", "emit_event", "experiment_activate", "experiment_adopt", "memory_forget", "screen_act", "vdb_forget",
        "toggle_trigger", "create_trigger", "create_agent_trigger",
        "watch_create", "watch_toggle",   // Watch 持久自主观察面——与 create_trigger/toggle_trigger 同级
        "ws_delete", "ws_restore", "termux_run", "shizuku_run", "svc_remove",
        "notify_reply", "notify_action",
        "mcp_register", "mcp_install", "mcp_remove", "follow_up",
        "job_enqueue"   // B3：任务队列入队=持久自动化面（延迟执行/退避重试/任务链会自主烧资源）——与 goal_create 同级
    )
}
