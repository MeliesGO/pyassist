package com.pyassist

import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager
import com.pyassist.ui.triggers.TriggerOverviewViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 触发器总览焦点参数单测（P2 触发器统一：focus=script:N / workflow:N 预过滤）。 */
class TriggerOverviewFocusTest {

    private fun t(id: Long, targetId: Long, targetType: String = "SCRIPT") =
        TriggerEntity(
            id = id, scriptId = targetId, type = TriggerManager.TYPE_SCHEDULE,
            configJson = "{}", targetType = targetType
        )

    @Test
    fun `焦点解析（合法 非法 空）`() {
        assertEquals(
            TriggerOverviewViewModel.Focus(false, 42L),
            TriggerOverviewViewModel.parseFocus("script:42")
        )
        assertEquals(
            TriggerOverviewViewModel.Focus(true, 7L),
            TriggerOverviewViewModel.parseFocus("workflow:7")
        )
        assertNull(TriggerOverviewViewModel.parseFocus(null))
        assertNull(TriggerOverviewViewModel.parseFocus(""))
        assertNull(TriggerOverviewViewModel.parseFocus("script:"))
        assertNull(TriggerOverviewViewModel.parseFocus("webapp:3"))   // 未知前缀
        assertNull(TriggerOverviewViewModel.parseFocus("script:abc"))
        assertNull(TriggerOverviewViewModel.parseFocus(":42"))
    }

    @Test
    fun `焦点匹配（脚本与工作流不串 id）`() {
        val fs = TriggerOverviewViewModel.Focus(false, 42L)
        val fw = TriggerOverviewViewModel.Focus(true, 42L)
        assertTrue(TriggerOverviewViewModel.matchesFocus(t(1, 42L, "SCRIPT"), fs))
        assertFalse(TriggerOverviewViewModel.matchesFocus(t(2, 42L, "WORKFLOW"), fs))  // 同 id 不同形态不串
        assertFalse(TriggerOverviewViewModel.matchesFocus(t(3, 43L, "SCRIPT"), fs))
        assertTrue(TriggerOverviewViewModel.matchesFocus(t(4, 42L, "WORKFLOW"), fw))
        assertFalse(TriggerOverviewViewModel.matchesFocus(t(5, 42L, "SCRIPT"), fw))
        // WEBAPP 型触发器（targetPath 容器）在脚本焦点下不匹配
        assertFalse(TriggerOverviewViewModel.matchesFocus(t(6, 42L, "WEBAPP"), fs))
    }

    @Test
    fun `新建类型表契约（四类可建 MANUAL 与 HTTP 不在列）`() {
        val types = com.pyassist.ui.triggers.CREATABLE_TYPES
        assertEquals(4, types.size)
        assertEquals(
            listOf(
                TriggerManager.TYPE_SCHEDULE, TriggerManager.TYPE_EVENT,
                TriggerManager.TYPE_NOTIFICATION, TriggerManager.TYPE_PY_EVENT
            ),
            types.map { it.first }
        )
        types.forEach { assertTrue(it.second.isNotBlank()) }
        // 手动入口由快捷入口页管理、HTTP 不落表——新建面不收
        assertFalse(types.any { it.first.startsWith("MANUAL") })
    }
}
