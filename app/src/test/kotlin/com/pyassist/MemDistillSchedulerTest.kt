package com.pyassist

import com.pyassist.trigger.reflect.MemDistillScheduler
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

/** MemDistillScheduler（P3 记忆蒸馏排程）纯逻辑用例：首次触发时刻对齐 + 间隔换算。 */
class MemDistillSchedulerTest {

    private fun at(day: Int, hour: Int, minute: Int): Calendar =
        Calendar.getInstance().apply {
            set(2026, Calendar.SEPTEMBER, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }

    private fun timeOf(ms: Long): Pair<Int, Int> =
        Calendar.getInstance().apply { timeInMillis = ms }
            .let { it.get(Calendar.HOUR_OF_DAY) to it.get(Calendar.MINUTE) }

    @Test
    fun `首次触发对齐 3 点 30 今天未到点则今天`() {
        val now = at(12, 1, 0)   // 凌晨 1:00，今天 3:30 还没到
        val next = MemDistillScheduler.nextRunAt(now, 3, 30)
        assertEquals(3 to 30, timeOf(next))
        // 同一天（日期不变）
        assertEquals(
            now.get(Calendar.DAY_OF_YEAR),
            Calendar.getInstance().apply { timeInMillis = next }.get(Calendar.DAY_OF_YEAR)
        )
    }

    @Test
    fun `已过今天 3 点 30 则明天`() {
        val now = at(12, 21, 0)   // 晚上 21:00，今天 3:30 已过
        val next = MemDistillScheduler.nextRunAt(now, 3, 30)
        assertEquals(3 to 30, timeOf(next))
        assertEquals(
            now.get(Calendar.DAY_OF_YEAR) + 1,
            Calendar.getInstance().apply { timeInMillis = next }.get(Calendar.DAY_OF_YEAR)
        )
    }

    @Test
    fun `恰好在整点则顺到明天（不重复触发刚刚过去的时刻）`() {
        val now = at(12, 3, 30)   // 正好 3:30:00
        val next = MemDistillScheduler.nextRunAt(now, 3, 30)
        assertEquals(
            now.get(Calendar.DAY_OF_YEAR) + 1,
            Calendar.getInstance().apply { timeInMillis = next }.get(Calendar.DAY_OF_YEAR)
        )
    }

    @Test
    fun `间隔换算与钳位`() {
        assertEquals(72L, MemDistillScheduler.intervalHours(3))    // 默认 3 天 = 72h
        assertEquals(24L, MemDistillScheduler.intervalHours(1))
        assertEquals(336L, MemDistillScheduler.intervalHours(14))
        assertEquals(24L, MemDistillScheduler.intervalHours(0))    // 越界钳到 1 天
        assertEquals(336L, MemDistillScheduler.intervalHours(99))  // 越界钳到 14 天
    }
}
