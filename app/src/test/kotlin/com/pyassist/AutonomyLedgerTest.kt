package com.pyassist

import com.pyassist.data.AutonomyLedger
import com.pyassist.data.AutonomyLedger.DayBucket
import com.pyassist.data.AutonomyLedger.UsageRec
import com.pyassist.data.db.BehaviorStatRow
import com.pyassist.data.db.HeadlessRunRow
import com.pyassist.data.db.InternalCompletionRow
import com.pyassist.data.db.ProposalStatusCount
import com.pyassist.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** AutonomyLedger（S4b 自主账本聚合纯逻辑）用例：四类账目 + token 时间窗归属。 */
class AutonomyLedgerTest {

    // ─── 用量行解析 ───

    @Test
    fun parseUsageLine_valid_and_bad() {
        val r = AutonomyLedger.parseUsageLine(
            """{"ts":1726000000,"model":"gpt-x","prompt":120,"completion":30}"""
        )
        assertEquals(1726000000L * 1000, r!!.tsMs)
        assertEquals(120, r.prompt)
        assertEquals(30, r.completion)
        assertEquals(150L, r.tokens)
        assertNull(AutonomyLedger.parseUsageLine("not json"))
        assertNull(AutonomyLedger.parseUsageLine("""{"ts":0,"prompt":1}"""))
        assertNull(AutonomyLedger.parseUsageLine(""))
    }

    // ─── 每晚 token 开销（日分桶） ───

    private fun at(dayOffset: Int, hour: Int): Long = Calendar.getInstance().run {
        add(Calendar.DAY_OF_YEAR, dayOffset)
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        timeInMillis
    }

    @Test
    fun dailyBuckets_split_sum_and_zero_fill() {
        val now = at(0, 12)
        val usage = listOf(
            UsageRec(at(0, 1), "m", 100, 50),     // 今天凌晨
            UsageRec(at(0, 23), "m", 10, 10),     // 今天深夜（同桶）
            UsageRec(at(-1, 10), "m", 200, 0),    // 昨天
            UsageRec(at(-9, 10), "m", 999, 0)     // 窗口外（近 7 天只到 -6）丢弃
        )
        val days = AutonomyLedger.dailyBuckets(usage, 7, now)
        assertEquals(7, days.size)
        val today = days.last()
        assertEquals(2, today.calls)
        assertEquals(170L, today.tokens)         // 150 + 20 同天合并
        val yesterday = days[days.size - 2]
        assertEquals(1, yesterday.calls)
        assertEquals(200L, yesterday.tokens)
        assertTrue(days.take(days.size - 2).all { it.calls == 0 && it.tokens == 0L })  // 空桶补零
        assertTrue(days.sumOf { it.tokens } == 370L)   // 窗口外 999 未计入
    }

    // ─── ① 无头任务账：token 时间窗归属 ───

    private fun run(id: Long, start: Long, end: Long, type: String = "REFLECTION") =
        HeadlessRunRow(id, type, start, end, "SUCCESS", "输出尾部")

    @Test
    fun taskLedger_attributes_usage_inside_window() {
        val now = 1_000_000L
        val runs = listOf(run(1, start = 100_000, end = 160_000))
        val usage = listOf(
            UsageRec(110_000, "m", 100, 0),
            UsageRec(159_000, "m", 0, 50),
            UsageRec(200_000, "m", 999, 0)        // 窗口外，不归属
        )
        val entries = AutonomyLedger.taskLedger(runs, usage, now)
        assertEquals(1, entries.size)
        val e = entries[0]
        assertEquals(2, e.llmCalls)
        assertEquals(150L, e.tokens)
        assertEquals(60_000L, e.durationMs)
        assertEquals("每日反思", e.sourceLabel)
    }

    @Test
    fun taskLedger_overlap_goes_to_latest_started() {
        val now = 1_000_000L
        val runs = listOf(
            run(1, start = 100_000, end = 300_000),
            run(2, start = 200_000, end = 250_000, type = "GOAL")
        )
        val usage = listOf(UsageRec(220_000, "m", 10, 10))
        val entries = AutonomyLedger.taskLedger(runs, usage, now)
        assertEquals(0, entries.first { it.logId == 1L }.llmCalls)
        assertEquals(1, entries.first { it.logId == 2L }.llmCalls)   // 重叠归最新启动
    }

    @Test
    fun taskLedger_running_row_window_capped() {
        val now = 1_000_000L
        val runs = listOf(run(3, start = 100_000, end = 0))          // RUNNING：finishedAt=0
        val inside = UsageRec(100_000 + 10 * 60_000, "m", 5, 5)      // 30 分钟封顶内
        val beyond = UsageRec(100_000 + 40 * 60_000, "m", 7, 7)      // 封顶外
        val entries = AutonomyLedger.taskLedger(runs, listOf(inside, beyond), now)
        assertEquals(1, entries[0].llmCalls)
        assertEquals(10L, entries[0].tokens)
        assertEquals(now - 100_000, entries[0].durationMs)           // 未终结耗时算到 now
    }

    @Test
    fun taskLedger_usage_counted_at_most_once() {
        val now = 1_000_000L
        val runs = listOf(
            run(1, start = 100_000, end = 200_000),
            run(2, start = 150_000, end = 250_000, type = "SCHEDULE")
        )
        val usage = listOf(UsageRec(180_000, "m", 10, 10))
        val entries = AutonomyLedger.taskLedger(runs, usage, now)
        assertEquals(1, entries.sumOf { it.llmCalls })               // 一条用量只归一个任务
    }

    // ─── 产出摘要 ───

    @Test
    fun summaryOf_prefers_last_say() {
        val tail = "噪音行\n__PA__ {\"type\":\"say\",\"content\":\"已整理 3 条记忆\"}\n"
        assertEquals("已整理 3 条记忆", AutonomyLedger.summaryOf(tail))
    }

    @Test
    fun summaryOf_fallback_last_text_line() {
        val tail = "[agent] 工具调用 run_script {}\n__PA__ {\"type\":\"step\"}\n全部完成"
        assertEquals("全部完成", AutonomyLedger.summaryOf(tail))
        assertEquals("", AutonomyLedger.summaryOf("__PA__ {\"type\":\"step\"}\n[agent] 工具调用 x {}\n"))
    }

    @Test
    fun sourceLabelOf_mapping() {
        assertEquals("每日反思", AutonomyLedger.sourceLabelOf("REFLECTION"))
        assertEquals("目标推进", AutonomyLedger.sourceLabelOf("GOAL"))
        assertEquals("记忆清理", AutonomyLedger.sourceLabelOf("MEMDISTILL"))
        assertEquals("定时任务", AutonomyLedger.sourceLabelOf("SCHEDULE"))
        assertEquals("语音助手", AutonomyLedger.sourceLabelOf("VOICE"))
        assertEquals("MCP 任务", AutonomyLedger.sourceLabelOf("mcp"))
        assertEquals("实时任务", AutonomyLedger.sourceLabelOf("EVENT"))
        assertEquals("未知", AutonomyLedger.sourceLabelOf(""))
        assertEquals("WEIRD", AutonomyLedger.sourceLabelOf("WEIRD"))
    }

    // ─── ② 提案账 ───

    @Test
    fun proposalLedger_counts_and_rate() {
        val p = AutonomyLedger.proposalLedger(
            listOf(
                ProposalStatusCount(0, 2), ProposalStatusCount(1, 3), ProposalStatusCount(2, 1)
            )
        )
        assertEquals(6, p.submitted)
        assertEquals(3, p.adopted)
        assertEquals(1, p.ignored)
        assertEquals(2, p.pending)
        assertEquals(0.75f, p.adoptRate, 1e-6f)      // 待处理不进分母
        val empty = AutonomyLedger.proposalLedger(emptyList())
        assertEquals(0f, empty.adoptRate, 1e-6f)     // 除零安全
    }

    // ─── ③ 技能账（90 天零触发标灰） ───

    @Test
    fun skillLedger_stale_and_sort() {
        val now = 100L * 24 * 60 * 60 * 1000
        val day = 24L * 60 * 60 * 1000
        val skills = listOf(
            SkillEntity(id = 1, name = "从未用过", useCount = 0, lastUsedAt = 0),
            SkillEntity(id = 2, name = "活跃", useCount = 5, lastUsedAt = now - day),
            SkillEntity(id = 3, name = "陈旧", useCount = 2, lastUsedAt = now - 91 * day),
            SkillEntity(id = 4, name = "高频", useCount = 9, lastUsedAt = now - 80 * day)
        )
        val ledger = AutonomyLedger.skillLedger(skills, now)
        assertEquals(listOf(4L, 2L, 3L, 1L), ledger.map { it.id })   // useCount 降序
        assertFalse(ledger.first { it.id == 2L }.stale)              // 昨天触发
        assertFalse(ledger.first { it.id == 4L }.stale)              // 80 天前（90 天内）
        assertTrue(ledger.first { it.id == 3L }.stale)               // 91 天前
        assertTrue(ledger.first { it.id == 1L }.stale)               // 从未触发
    }

    // ─── ④ 行为指标 ───

    @Test
    fun behaviorMetrics_rates_and_rounds() {
        val m = AutonomyLedger.behaviorMetrics(
            completion = InternalCompletionRow(total = 10, succeeded = 8),
            stats = BehaviorStatRow(
                toolOk = 30, toolFail = 10,
                confirmAllowed = 12, confirmDenied = 3, confirmTimeout = 1,
                toolCalls = 40
            ),
            internalRuns = 10
        )
        assertEquals(0.8f, m.completionRate, 1e-6f)
        assertEquals(0.25f, m.toolFailRate, 1e-6f)
        assertEquals(16, m.confirmTotal)
        assertEquals(0.75f, m.confirmAcceptRate, 1e-6f)
        assertEquals(4.0, m.avgRounds, 1e-6)
    }

    @Test
    fun behaviorMetrics_zero_safe() {
        val m = AutonomyLedger.behaviorMetrics(null, null, 0)
        assertEquals(0f, m.completionRate, 1e-6f)
        assertEquals(0f, m.toolFailRate, 1e-6f)
        assertEquals(0f, m.confirmAcceptRate, 1e-6f)
        assertEquals(0.0, m.avgRounds, 1e-6)
    }

    @Test
    fun dangerTools_no_duplicates() {
        val l = AutonomyLedger.DANGER_CONFIRM_TOOLS
        assertTrue(l.size > 20)
        assertEquals(l.size, l.toSet().size)
    }

    @Test
    fun dayBucket_label_format() {
        val days: List<DayBucket> = AutonomyLedger.dailyBuckets(emptyList(), 3, at(0, 12))
        assertTrue(days.all { it.label.matches(Regex("\\d{2}-\\d{2}")) })
    }
}
