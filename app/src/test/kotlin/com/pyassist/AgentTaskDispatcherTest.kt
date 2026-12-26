package com.pyassist

import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.agenttask.AgentTaskDispatcher
import com.pyassist.trigger.agenttask.AgentTaskDispatcher.GateDecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AgentTaskDispatcher（A4 实时 agent 任务）纯函数用例：冷却闸 v2 终态落闸 + skill_template 判定。 */
class AgentTaskDispatcherTest {

    private fun trigger(configJson: String) = TriggerEntity(
        id = 7, scriptId = 0, type = "PY_EVENT", configJson = configJson
    )

    private fun runLog(
        id: Long = 5, status: String, startedAt: Long = 1_000, finishedAt: Long = 0
    ) = RunLogEntity(
        id = id, scriptId = 0, triggerType = "EVENT",
        startedAt = startedAt, finishedAt = finishedAt, status = status
    )

    @Test
    fun cooldownWindow() {
        assertFalse(AgentTaskDispatcher.cooledDown(0, 1000))                       // 从未跑过放行
        assertTrue(AgentTaskDispatcher.cooledDown(1000, 1000 + 60_000))          // 1 分钟内冷却
        assertTrue(AgentTaskDispatcher.cooledDown(1000, 1000 + 299_999))         // 边界内冷却
        assertFalse(AgentTaskDispatcher.cooledDown(1000, 1000 + 300_000))        // 到点放行
        assertFalse(AgentTaskDispatcher.cooledDown(1000, 1000 + 600_000))        // 远超放行
        // 自定义冷却窗口
        assertTrue(AgentTaskDispatcher.cooledDown(1000, 1200, cooldownMs = 500))
    }

    @Test
    fun isAgentTask_onlyWhenTemplatePresent() {
        assertTrue(AgentTaskDispatcher.isAgentTask(trigger("""{"topic":"取件码","skill_template":"提取单号"}""")))
        assertFalse(AgentTaskDispatcher.isAgentTask(trigger("""{"topic":"取件码"}""")))
        assertFalse(AgentTaskDispatcher.isAgentTask(trigger("""{"topic":"x","skill_template":"  "}""")))
        assertFalse(AgentTaskDispatcher.isAgentTask(trigger("not json")))
    }

    @Test
    fun skillTemplateOf_readsTemplate() {
        assertEquals("提取单号", AgentTaskDispatcher.skillTemplateOf(
            trigger("""{"skill_template":"提取单号"}""")))
        assertEquals("", AgentTaskDispatcher.skillTemplateOf(trigger("{bad")))
    }

    // ─── 终态落闸（gateForTerminal 纯函数）───

    @Test
    fun terminalGate_successLongCooldownFromFinishedAt() {
        val t0 = 1_000_000L
        // 跑 3 分钟成功：冷却从 finishedAt 起算，不是 startedAt
        val started = t0
        val finished = t0 + 180_000
        val inWindow = AgentTaskDispatcher.gateForTerminal("SUCCESS", started, finished, finished + 60_000)
        assertEquals(GateDecision.COOLDOWN, inWindow.decision)
        assertEquals(AgentTaskDispatcher.COOLDOWN_MS, inWindow.windowMs)
        assertEquals(AgentTaskDispatcher.COOLDOWN_MS - 60_000, inWindow.remainingMs)
        // 若从发起时刻起算此时应已过半窗口——断言 remaining 证明从终态起算
        assertTrue(inWindow.remainingMs > AgentTaskDispatcher.COOLDOWN_MS - 120_000)
        // 终态后 5 分钟到点放行
        val due = AgentTaskDispatcher.gateForTerminal("SUCCESS", started, finished, finished + 300_000)
        assertEquals(GateDecision.ALLOW, due.decision)
        assertTrue(due.clearMarker)
    }

    @Test
    fun terminalGate_failureShortCooldown() {
        val finished = 1_000_000L
        listOf("FAILED", "KILLED", "TIMEOUT").forEach { st ->
            val inWindow = AgentTaskDispatcher.gateForTerminal(st, finished - 5_000, finished, finished + 30_000)
            assertEquals("$st 应走失败短冷却", GateDecision.COOLDOWN, inWindow.decision)
            assertEquals(AgentTaskDispatcher.FAILURE_COOLDOWN_MS, inWindow.windowMs)
            // 失败窗口 60s 到点即放行（秒败不冤封 5 分钟）
            val due = AgentTaskDispatcher.gateForTerminal(st, finished - 5_000, finished, finished + 60_000)
            assertEquals("$st 到点应放行", GateDecision.ALLOW, due.decision)
        }
    }

    @Test
    fun terminalGate_missingTimestamps() {
        // finishedAt 缺省回落 startedAt
        val r = AgentTaskDispatcher.gateForTerminal("FAILED", startedAt = 1_000_000, finishedAt = 0, now = 1_000_030)
        assertEquals(GateDecision.COOLDOWN, r.decision)
        // 两个时间戳都缺 → 无法起算，放行
        val none = AgentTaskDispatcher.gateForTerminal("SUCCESS", 0, 0, 1_000_000)
        assertEquals(GateDecision.ALLOW, none.decision)
        assertTrue(none.clearMarker)
    }

    // ─── 闸口评估（evaluateGate，mock DAO 取终态）───

    @Test
    fun evaluateGate_runningSkipsWithoutCooldown() = runBlocking {
        val now = 1_000_000L
        val r = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now
        ) { id -> if (id == 5L) runLog(status = "RUNNING", startedAt = now - 60_000) else null }
        assertEquals(GateDecision.RUNNING, r.decision)
        assertFalse(r.clearMarker)   // 运行中不落闸也不摘标记
    }

    @Test
    fun evaluateGate_staleRunningFailsOpen() = runBlocking {
        val now = 1_000_000L
        val r = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now
        ) { runLog(status = "RUNNING", startedAt = now - AgentTaskDispatcher.STALE_RUNNING_MS - 1) }
        assertEquals(GateDecision.ALLOW, r.decision)
        assertTrue(r.clearMarker)
    }

    @Test
    fun evaluateGate_logDeletedFailsOpen() = runBlocking {
        val r = AgentTaskDispatcher.evaluateGate(markerLogId = 5, legacyLast = 0, now = 1_000) { null }
        assertEquals(GateDecision.ALLOW, r.decision)
        assertTrue(r.clearMarker)
    }

    @Test
    fun evaluateGate_terminalSuccessThenCooldown() = runBlocking {
        val now = 1_000_000L
        val log = runLog(status = "SUCCESS", startedAt = now - 200_000, finishedAt = now - 60_000)
        val r = AgentTaskDispatcher.evaluateGate(markerLogId = 5, legacyLast = 0, now = now) { log }
        assertEquals(GateDecision.COOLDOWN, r.decision)
        assertEquals(AgentTaskDispatcher.COOLDOWN_MS, r.windowMs)
        assertEquals(AgentTaskDispatcher.COOLDOWN_MS - 60_000, r.remainingMs)
        // 终态 5 分钟后放行
        val later = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now + 300_000) { log }
        assertEquals(GateDecision.ALLOW, later.decision)
        assertTrue(later.clearMarker)
    }

    @Test
    fun evaluateGate_terminalFailureShortCooldown() = runBlocking {
        val now = 1_000_000L
        // 秒败：发起 2s 后失败，事件在终态后 30s 到达 → 短冷却内
        val log = runLog(status = "FAILED", startedAt = now - 32_000, finishedAt = now - 30_000)
        val r = AgentTaskDispatcher.evaluateGate(markerLogId = 5, legacyLast = 0, now = now) { log }
        assertEquals(GateDecision.COOLDOWN, r.decision)
        assertEquals(AgentTaskDispatcher.FAILURE_COOLDOWN_MS, r.windowMs)
        assertEquals(30_000L, r.remainingMs)
        // 终态 61s 后 → 放行（v1 发起落闸此时仍封 4 分钟）
        val later = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now + 31_000) { log }
        assertEquals(GateDecision.ALLOW, later.decision)
    }

    @Test
    fun evaluateGate_legacyLastKeyCompat() = runBlocking {
        val now = 1_000_000L
        // 无运行中标记 + 旧版 last_* 在窗口内 → 仍按旧语义封一个窗口（升级连续）
        val cooling = AgentTaskDispatcher.evaluateGate(
            markerLogId = 0, legacyLast = now - 60_000, now = now) { null }
        assertEquals(GateDecision.COOLDOWN, cooling.decision)
        assertEquals(AgentTaskDispatcher.COOLDOWN_MS, cooling.windowMs)
        // 旧键已过窗口 / 无旧键 → 放行
        assertEquals(GateDecision.ALLOW, AgentTaskDispatcher.evaluateGate(
            markerLogId = 0, legacyLast = now - 300_000, now = now) { null }.decision)
        assertEquals(GateDecision.ALLOW, AgentTaskDispatcher.evaluateGate(
            markerLogId = 0, legacyLast = 0, now = now) { null }.decision)
    }

    // ─── 失败指数退避（省电止血：端点持续故障不再每分钟烧钱）───

    @Test
    fun failureBackoff_exponentialCapped() {
        assertEquals(AgentTaskDispatcher.FAILURE_COOLDOWN_MS, AgentTaskDispatcher.failureBackoffMs(0))
        assertEquals(AgentTaskDispatcher.FAILURE_COOLDOWN_MS, AgentTaskDispatcher.failureBackoffMs(1))
        assertEquals(120_000L, AgentTaskDispatcher.failureBackoffMs(2))
        assertEquals(240_000L, AgentTaskDispatcher.failureBackoffMs(3))
        assertEquals(480_000L, AgentTaskDispatcher.failureBackoffMs(4))
        // 封顶 30 分钟（连败再多也不超）
        assertEquals(AgentTaskDispatcher.FAILURE_BACKOFF_CAP_MS, AgentTaskDispatcher.failureBackoffMs(20))
        assertEquals(AgentTaskDispatcher.FAILURE_BACKOFF_CAP_MS, AgentTaskDispatcher.failureBackoffMs(100))
    }

    @Test
    fun accountStreak_successResetsFailureIncrements() {
        // 首次失败 → streak 1
        val u1 = AgentTaskDispatcher.accountStreak(0, 0, 5, "FAILED")
        assertEquals(1, u1.streak); assertEquals(5L, u1.acct); assertTrue(u1.changed)
        // 同一终态 logId 不重复记账（冷却期内每事件评估不漂移）
        val u2 = AgentTaskDispatcher.accountStreak(1, 5, 5, "FAILED")
        assertFalse(u2.changed); assertEquals(1, u2.streak)
        // 新失败终态 → streak 2（KILLED/TIMEOUT 同样计失败）
        val u3 = AgentTaskDispatcher.accountStreak(1, 5, 6, "KILLED")
        assertEquals(2, u3.streak); assertTrue(u3.changed)
        // 成功一次清零连败
        val u4 = AgentTaskDispatcher.accountStreak(2, 6, 7, "SUCCESS")
        assertEquals(0, u4.streak); assertTrue(u4.changed)
        // 运行中/日志失踪（observedLogId=0）不记账
        assertFalse(AgentTaskDispatcher.accountStreak(2, 6, 0, null).changed)
    }

    @Test
    fun windowStreak_stableAfterAccounted() {
        // 标记终态尚未记账 → anticipated streak+1（首见按下一档封窗）
        assertEquals(1, AgentTaskDispatcher.windowStreakFor(0, 0, 5))
        // 已记账 → 用已存 streak（冷却窗口稳定，不随每事件评估漂移）
        assertEquals(1, AgentTaskDispatcher.windowStreakFor(1, 5, 5))
        // 新标记未记账 → streak+1
        assertEquals(3, AgentTaskDispatcher.windowStreakFor(2, 5, 6))
    }

    @Test
    fun evaluateGate_failureBackoffWindowApplied() = runBlocking {
        val now = 1_000_000L
        val log = runLog(status = "FAILED", startedAt = now - 32_000, finishedAt = now - 30_000)
        // 传入连败退避窗口 240s → 封窗按 240s 而非默认 60s
        val r = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now, failureCooldownMs = 240_000L) { log }
        assertEquals(GateDecision.COOLDOWN, r.decision)
        assertEquals(240_000L, r.windowMs)
        assertEquals(210_000L, r.remainingMs)
        // 终态观察值带回（供 fire 连败记账）
        assertEquals(5L, r.observedLogId)
        assertEquals("FAILED", r.observedStatus)
        // 缺省仍 60s（向后兼容旧调用）
        val d = AgentTaskDispatcher.evaluateGate(markerLogId = 5, legacyLast = 0, now = now) { log }
        assertEquals(AgentTaskDispatcher.FAILURE_COOLDOWN_MS, d.windowMs)
    }

    @Test
    fun evaluateGate_runningHasNoObservedTerminal() = runBlocking {
        val now = 1_000_000L
        val r = AgentTaskDispatcher.evaluateGate(
            markerLogId = 5, legacyLast = 0, now = now) { runLog(status = "RUNNING", startedAt = now - 1000) }
        assertEquals(GateDecision.RUNNING, r.decision)
        assertEquals(0L, r.observedLogId)   // 运行中不算终态，不记连败
    }
}
