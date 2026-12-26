package com.pyassist

import com.pyassist.ui.common.runStatusLabel
import com.pyassist.ui.common.triggerTypeLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class RunStatusTest {

    @Test
    fun `运行状态枚举映射为中文`() {
        assertEquals("运行中", runStatusLabel("RUNNING"))
        assertEquals("成功", runStatusLabel("SUCCESS"))
        assertEquals("失败", runStatusLabel("FAILED"))
        assertEquals("已停止", runStatusLabel("KILLED"))
        assertEquals("已停止", runStatusLabel("CANCELED"))
        assertEquals("超时", runStatusLabel("TIMEOUT"))
        assertEquals("未知状态", runStatusLabel("未知状态"))
    }

    @Test
    fun `触发器类型枚举映射为中文`() {
        assertEquals("手动运行", triggerTypeLabel("MANUAL_RUN"))
        assertEquals("定时", triggerTypeLabel("SCHEDULE"))
        assertEquals("Python 事件", triggerTypeLabel("PY_EVENT"))
        assertEquals("场景", triggerTypeLabel("SCENE"))
        assertEquals("意图", triggerTypeLabel("MANUAL_INTENT"))
        assertEquals("时光机", triggerTypeLabel("TIMEMACHINE"))
        assertEquals("语音", triggerTypeLabel("VOICE"))
        assertEquals("CUSTOM", triggerTypeLabel("CUSTOM"))
    }
}
