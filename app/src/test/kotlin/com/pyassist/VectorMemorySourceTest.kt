package com.pyassist

import com.pyassist.data.VectorMemoryEntry
import com.pyassist.data.collectSources
import com.pyassist.data.filterBySource
import com.pyassist.data.sourceOfMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 记忆来源标记单测（记忆即服务 P1）：meta.source 读取/筛选/动态收集（kotlinx 实现，JVM 可测）。 */
class VectorMemorySourceTest {

    private fun entry(id: String, meta: String) =
        VectorMemoryEntry(id = id, kind = "knowledge", content = "c-$id", meta = meta, hits = 0, updatedAt = 0)

    @Test
    fun `sourceOfMeta 读取与兜底`() {
        assertEquals("agent", sourceOfMeta("""{"source":"agent"}"""))
        assertEquals("mcp", sourceOfMeta("""{"topic":"x","source":"mcp"}"""))
        assertNull(sourceOfMeta(""))
        assertNull(sourceOfMeta("{}"))
        assertNull(sourceOfMeta("""{"source":"  "}"""))
        assertNull(sourceOfMeta("{broken"))
    }

    @Test
    fun `filterBySource（null=全部 无来源条目只在全部出现）`() {
        val list = listOf(
            entry("a", """{"source":"agent"}"""),
            entry("b", """{"source":"mcp"}"""),
            entry("c", "{}")
        )
        assertEquals(3, filterBySource(list, null).size)
        assertEquals(listOf("a"), filterBySource(list, "agent").map { it.id })
        assertEquals(listOf("b"), filterBySource(list, "mcp").map { it.id })
        assertEquals(emptyList<String>(), filterBySource(list, "web").map { it.id })
    }

    @Test
    fun `collectSources 动态收集（agent mcp 在前 其余字母序 去重）`() {
        val list = listOf(
            entry("a", """{"source":"mcp"}"""),
            entry("b", """{"source":"agent"}"""),
            entry("c", """{"source":"mcp"}"""),
            entry("d", """{"source":"webapp"}"""),
            entry("e", "{}")
        )
        assertEquals(listOf("agent", "mcp", "webapp"), collectSources(list))
        assertEquals(emptyList<String>(), collectSources(emptyList()))
    }
}
