package com.pyassist

import com.pyassist.data.LogTaxonomy
import org.junit.Assert.assertEquals
import org.junit.Test

/** LogTaxonomy（分类日志 P1）categoryOf/errorKindOf 纯函数契约用例。 */
class LogTaxonomyTest {

    @Test
    fun categoryOf_reservedIds() {
        assertEquals("agent", LogTaxonomy.categoryOf(-1, "VOICE"))
        assertEquals("system", LogTaxonomy.categoryOf(-2, "manual"))
        assertEquals("system", LogTaxonomy.categoryOf(-3, "manual"))
    }

    @Test
    fun categoryOf_scriptIdZero() {
        assertEquals("system", LogTaxonomy.categoryOf(0, "manual"))
        assertEquals("agent", LogTaxonomy.categoryOf(0, "mcp"))
        assertEquals("agent", LogTaxonomy.categoryOf(0, "REFLECTION"))
        assertEquals("agent", LogTaxonomy.categoryOf(0, "PY_EVENT"))
    }

    @Test
    fun categoryOf_normalScripts() {
        assertEquals("external", LogTaxonomy.categoryOf(42, "mcp"))
        assertEquals("external", LogTaxonomy.categoryOf(42, "http"))
        assertEquals("script", LogTaxonomy.categoryOf(42, "SCHEDULE"))
        assertEquals("script", LogTaxonomy.categoryOf(42, "manual"))
    }

    @Test
    fun errorKindOf_terminalStates() {
        assertEquals("", LogTaxonomy.errorKindOf("SUCCESS", "anything"))
        assertEquals("", LogTaxonomy.errorKindOf("RUNNING", ""))
        assertEquals("timeout", LogTaxonomy.errorKindOf("TIMEOUT", ""))
        assertEquals("killed", LogTaxonomy.errorKindOf("KILLED", ""))
    }

    @Test
    fun errorKindOf_priorityNetworkOverSyntax() {
        // network 优先：同一输出同时含网络与语法痕迹时归 network
        val out = "requests.exceptions.ConnectTimeout: timed out\nAttributeError: x"
        assertEquals("network", LogTaxonomy.errorKindOf("FAILED", out))
    }

    @Test
    fun errorKindOf_llmAndPermissionAndSyntax() {
        assertEquals("llm", LogTaxonomy.errorKindOf("FAILED", "HTTP 401 invalid api_key"))
        assertEquals("permission", LogTaxonomy.errorKindOf("FAILED", "Permission denied: 未授权"))
        assertEquals("syntax", LogTaxonomy.errorKindOf("FAILED", "AttributeError: '_Logger' object has no attribute 'info'"))
        assertEquals("unknown", LogTaxonomy.errorKindOf("FAILED", "随便一段没有特征的失败输出"))
    }

    @Test
    fun shouldPersist_situationTerminalDropped() {
        // 情境状态机喂数：终态不留痕（日志页/runs 观察空间防刷爆）
        assertEquals(false, LogTaxonomy.shouldPersist("SITUATION", "SUCCESS"))
        assertEquals(false, LogTaxonomy.shouldPersist("SITUATION", "FAILED"))
        assertEquals(false, LogTaxonomy.shouldPersist("SITUATION", "KILLED"))
        // 执行中簿记不受影响
        assertEquals(true, LogTaxonomy.shouldPersist("SITUATION", "RUNNING"))
        // 其他触发类型一律留痕
        assertEquals(true, LogTaxonomy.shouldPersist("SCHEDULE", "SUCCESS"))
        assertEquals(true, LogTaxonomy.shouldPersist("REFLECTION", "FAILED"))
        assertEquals(true, LogTaxonomy.shouldPersist("COMPANION", "SUCCESS"))
    }
}
