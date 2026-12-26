package com.pyassist

import com.pyassist.trigger.condition.HolidayTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B3 工作日/节假日条件：HolidayTable 纯判定契约——补班日优先、法定假日覆盖周末、
 * 未覆盖日期按周一~周五规则。assets/filesDir 加载依赖 Android 环境，host 只测纯逻辑。
 */
class HolidayTableTest {

    private val holidays = setOf(
        "2026-01-01", "2026-01-02", "2026-01-03",
        "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18", "2026-02-19",
        "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
        "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04", "2026-10-05", "2026-10-06", "2026-10-07"
    )
    private val workdays = setOf("2026-01-04", "2026-02-14", "2026-02-28", "2026-10-10")

    @Test
    fun `法定假日覆盖工作日`() {
        // 2026-01-01（周四）、2026-10-01（周四）：法定假 → 休息
        assertFalse(HolidayTable.isWorkday("2026-01-01", 4, holidays, workdays))
        assertFalse(HolidayTable.isWorkday("2026-10-01", 4, holidays, workdays))
    }

    @Test
    fun `调休补班的周末算工作日`() {
        // 2026-01-04（周日）、2026-02-14（周六）、2026-10-10（周六）：补班 → 工作
        assertTrue(HolidayTable.isWorkday("2026-01-04", 7, holidays, workdays))
        assertTrue(HolidayTable.isWorkday("2026-02-14", 6, holidays, workdays))
        assertTrue(HolidayTable.isWorkday("2026-10-10", 6, holidays, workdays))
    }

    @Test
    fun `普通周一到周五工作_周末休息`() {
        assertTrue(HolidayTable.isWorkday("2026-03-02", 1, holidays, workdays))  // 周一
        assertTrue(HolidayTable.isWorkday("2026-03-06", 5, holidays, workdays))  // 周五
        assertFalse(HolidayTable.isWorkday("2026-03-07", 6, holidays, workdays)) // 周六
        assertFalse(HolidayTable.isWorkday("2026-03-08", 7, holidays, workdays)) // 周日
    }

    @Test
    fun `补班优先于假日表`() {
        // 同日两表冲突（配置错误场景）：workdays 优先
        val h = setOf("2026-02-28")
        val w = setOf("2026-02-28")
        assertTrue(HolidayTable.isWorkday("2026-02-28", 6, h, w))
    }

    @Test
    fun `空表全部回落周末规则`() {
        assertTrue(HolidayTable.isWorkday("2026-03-02", 1, emptySet(), emptySet()))
        assertFalse(HolidayTable.isWorkday("2026-03-07", 6, emptySet(), emptySet()))
    }

    @Test
    fun `JSON解析往返`() {
        val (h, w) = HolidayTable.parse("""{"holidays":["2026-01-01","2026-10-01"],"workdays":["2026-10-10"]}""")
        assertEquals(setOf("2026-01-01", "2026-10-01"), h)
        assertEquals(setOf("2026-10-10"), w)
    }
}
