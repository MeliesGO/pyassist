package com.pyassist

import com.pyassist.data.db.JobEntity
import com.pyassist.engine.JobPolicy
import com.pyassist.engine.JobPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务队列纯函数策略（B3）：退避封顶/运行窗口（含跨夜）/到期判定/终态决策全枚举。
 * 引擎 JobQueue 只做 IO，全部终态语义在此对拍。
 */
class JobPolicyTest {

    private fun job(
        status: String = JobPolicy.ST_PENDING,
        runAt: Long = 0,
        windowStartMin: Int = -1,
        windowEndMin: Int = -1,
        retryMax: Int = 0,
        retryCount: Int = 0,
        backoffSec: Long = 60,
        chainJson: String = ""
    ) = JobEntity(
        kind = "script", targetKey = "1", runAt = runAt,
        status = status, windowStartMin = windowStartMin, windowEndMin = windowEndMin,
        retryMax = retryMax, retryCount = retryCount, backoffSec = backoffSec, chainJson = chainJson,
        createdAt = 0, updatedAt = 0
    )

    // ─── 退避 ───

    @Test
    fun `backoff doubles per retry`() {
        assertEquals(60, JobPolicy.backoffDelaySec(60, 0))
        assertEquals(120, JobPolicy.backoffDelaySec(60, 1))
        assertEquals(240, JobPolicy.backoffDelaySec(60, 2))
    }

    @Test
    fun `backoff caps at 1800`() {
        assertEquals(1800, JobPolicy.backoffDelaySec(60, 10))
        assertEquals(1800, JobPolicy.backoffDelaySec(3600, 0))
        assertEquals(1800, JobPolicy.backoffDelaySec(1800, 100))
    }

    @Test
    fun `backoff negative base treated as zero`() {
        assertEquals(0, JobPolicy.backoffDelaySec(-5, 3))
    }

    // ─── 运行窗口 ───

    @Test
    fun `window disabled when either bound is minus one`() {
        assertTrue(JobPolicy.isInWindow(0, -1, -1))
        assertTrue(JobPolicy.isInWindow(720, -1, 420))
        assertTrue(JobPolicy.isInWindow(720, 1320, -1))
    }

    @Test
    fun `normal window inclusive bounds`() {
        assertTrue(JobPolicy.isInWindow(600, 600, 720))
        assertTrue(JobPolicy.isInWindow(720, 600, 720))
        assertFalse(JobPolicy.isInWindow(721, 600, 720))
        assertFalse(JobPolicy.isInWindow(599, 600, 720))
    }

    @Test
    fun `overnight window spans midnight`() {
        // 1320-420 = 22:00-次日 07:00
        assertTrue(JobPolicy.isInWindow(1320, 1320, 420))
        assertTrue(JobPolicy.isInWindow(1400, 1320, 420))
        assertTrue(JobPolicy.isInWindow(0, 1320, 420))
        assertTrue(JobPolicy.isInWindow(420, 1320, 420))
        assertFalse(JobPolicy.isInWindow(421, 1320, 420))
        assertFalse(JobPolicy.isInWindow(1300, 1320, 420))
        assertFalse(JobPolicy.isInWindow(720, 1320, 420))
    }

    // ─── 到期 ───

    @Test
    fun `due requires pending runAt passed and in window`() {
        val nowMs = 10_000L
        assertTrue(JobPolicy.isDue(job(runAt = nowMs), nowMs, nowMin = 720))
        assertTrue(JobPolicy.isDue(job(runAt = nowMs - 1), nowMs, nowMin = 720))
        assertFalse(JobPolicy.isDue(job(runAt = nowMs + 1), nowMs, nowMin = 720))
        assertFalse(JobPolicy.isDue(job(status = JobPolicy.ST_RUNNING, runAt = nowMs), nowMs, 720))
        assertFalse(JobPolicy.isDue(job(status = JobPolicy.ST_DONE, runAt = nowMs), nowMs, 720))
        assertFalse(JobPolicy.isDue(job(runAt = nowMs, windowStartMin = 600, windowEndMin = 660), nowMs, 720))
        assertTrue(JobPolicy.isDue(job(runAt = nowMs, windowStartMin = 600, windowEndMin = 660), nowMs, 630))
        // 跨夜窗口外的 runAt 已到的也不到期
        assertFalse(JobPolicy.isDue(job(runAt = nowMs, windowStartMin = 1320, windowEndMin = 420), nowMs, 720))
        assertTrue(JobPolicy.isDue(job(runAt = nowMs, windowStartMin = 1320, windowEndMin = 420), nowMs, 0))
    }

    // ─── 终态决策 ───

    @Test
    fun `success without chain is done`() {
        assertEquals(Decision.Done, JobPolicy.onTerminal("SUCCESS", job()))
    }

    @Test
    fun `success with chain enqueues chain`() {
        val chain = """{"kind":"script","targetKey":"2"}"""
        val d = JobPolicy.onTerminal("SUCCESS", job(chainJson = chain))
        assertEquals(Decision.EnqueueChain(chain), d)
    }

    @Test
    fun `blank chain counts as done`() {
        assertEquals(Decision.Done, JobPolicy.onTerminal("SUCCESS", job(chainJson = "   ")))
    }

    @Test
    fun `retryable failures retry within budget`() {
        for (s in listOf("FAILED", "KILLED", "TIMEOUT")) {
            val d = JobPolicy.onTerminal(s, job(retryMax = 2, retryCount = 1, backoffSec = 60))
            assertEquals(s, Decision.Retry(120), d)
        }
    }

    @Test
    fun `retry exhausted goes failed`() {
        for (s in listOf("FAILED", "KILLED", "TIMEOUT")) {
            assertEquals(s, Decision.Failed, JobPolicy.onTerminal(s, job(retryMax = 2, retryCount = 2)))
        }
    }

    @Test
    fun `no retry budget goes failed`() {
        assertEquals(Decision.Failed, JobPolicy.onTerminal("FAILED", job(retryMax = 0)))
        assertEquals(Decision.Failed, JobPolicy.onTerminal("TIMEOUT", job(retryMax = 0)))
    }

    @Test
    fun `success never retries`() {
        assertEquals(Decision.Done, JobPolicy.onTerminal("SUCCESS", job(retryMax = 5, retryCount = 0)))
    }

    @Test
    fun `retry delay uses current retry count before increment`() {
        // retryCount=0 → 首次退避 = base（1 倍），重排后 retryCount=1
        assertEquals(Decision.Retry(60), JobPolicy.onTerminal("TIMEOUT", job(retryMax = 3, retryCount = 0, backoffSec = 60)))
        assertEquals(Decision.Retry(1800), JobPolicy.onTerminal("TIMEOUT", job(retryMax = 100, retryCount = 99, backoffSec = 60)))
    }

    @Test
    fun `unknown terminal status goes failed`() {
        assertEquals(Decision.Failed, JobPolicy.onTerminal("WEIRD", job(retryMax = 3)))
    }

    @Test
    fun `failure with chain still retries chain only on success`() {
        // 链只在成功路径触发；失败仍按重试预算走
        val chain = """{"kind":"script","targetKey":"2"}"""
        assertEquals(Decision.Retry(60), JobPolicy.onTerminal("FAILED", job(retryMax = 1, chainJson = chain)))
        assertEquals(Decision.Failed, JobPolicy.onTerminal("KILLED", job(retryMax = 0, chainJson = chain)))
    }
}
