package com.pyassist

import com.pyassist.ui.ai.hubSessionTime
import com.pyassist.ui.ai.unreadBadgeText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

/** AI 中枢列表纯逻辑用例：会话时间人类可读 + 未读角标文案。 */
class AiHubTest {

    private val cal = Calendar.getInstance().apply {
        set(2026, Calendar.OCTOBER, 5, 14, 30, 0)
        set(Calendar.MILLISECOND, 0)
    }
    private val now = cal.timeInMillis

    @Test
    fun `未读角标 0 不显示 数字封顶 99 加`() {
        assertEquals("", unreadBadgeText(0))
        assertEquals("", unreadBadgeText(-3))
        assertEquals("1", unreadBadgeText(1))
        assertEquals("12", unreadBadgeText(12))
        assertEquals("98", unreadBadgeText(98))
        assertEquals("99+", unreadBadgeText(99))
        assertEquals("99+", unreadBadgeText(5000))
    }

    @Test
    fun `会话时间 当天时分 今年月日 往年全日期`() {
        assertEquals("14:30", hubSessionTime(now, now))
        // 今年早些时候 → MM-dd
        val earlier = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 3, 9, 0, 0); set(Calendar.MILLISECOND, 0)
        }
        assertEquals("01-03", hubSessionTime(earlier.timeInMillis, now))
        // 往年 → 全日期
        val lastYear = Calendar.getInstance().apply {
            set(2025, Calendar.DECEMBER, 31, 23, 0, 0); set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2025-12-31", hubSessionTime(lastYear.timeInMillis, now))
        // 0/负时间戳 → 空串
        assertEquals("", hubSessionTime(0, now))
    }
}
