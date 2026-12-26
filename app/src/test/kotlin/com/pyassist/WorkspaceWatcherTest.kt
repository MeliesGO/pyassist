package com.pyassist

import com.pyassist.data.ReconcileDebounce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FileObserver 外部变更对账防抖用例：窗口内连续事件合并为一次触发、触发点后延、消费后可再登记。 */
class WorkspaceWatcherTest {

    @Test
    fun `窗口内连续事件合并 触发点随最后事件后延`() {
        val d = ReconcileDebounce(1500)
        val t0 = 100_000L
        assertEquals(t0 + 1500, d.offer(t0))
        // 窗口内新事件 → 触发点后延（合并，仍只触发一次）
        assertEquals(t0 + 100 + 1500, d.offer(t0 + 100))
        assertEquals(t0 + 900 + 1500, d.offer(t0 + 900))
        // 旧触发点到时不可触发（已被后延）
        assertFalse(d.tryFire(t0 + 1500))
        assertFalse(d.tryFire(t0 + 2399))
        // 最后事件 + 窗口到点 → 触发并消费
        assertTrue(d.tryFire(t0 + 2400))
        // 消费后再到点不重复触发
        assertFalse(d.tryFire(t0 + 2401))
        assertEquals(-1L, d.deadline())
    }

    @Test
    fun `触发消费后新事件重新排程`() {
        val d = ReconcileDebounce(1000)
        assertEquals(1000L, d.offer(0))
        assertTrue(d.tryFire(1000))
        // 新一轮
        assertEquals(5000L, d.offer(4000))
        assertFalse(d.tryFire(4999))
        assertTrue(d.tryFire(5000))
    }

    @Test
    fun `过期事件不回拨触发点`() {
        val d = ReconcileDebounce(1000)
        assertEquals(2000L, d.offer(1000))
        // 更早时刻的迟到事件（时钟回拨/乱序）不把触发点提前
        assertEquals(2000L, d.offer(500))
        assertTrue(d.tryFire(2000))
    }
}
