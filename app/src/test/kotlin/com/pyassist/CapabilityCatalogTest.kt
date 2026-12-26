package com.pyassist

import com.pyassist.ui.tools.capKindTitle
import com.pyassist.ui.tools.capUserHint
import com.pyassist.ui.tools.filterCapabilities
import com.pyassist.ui.tools.parseCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 能力目录页纯逻辑用例：internal:capability 输出解析 / 搜索过滤 / 分组标题 / 用户向用法提示。 */
class CapabilityCatalogTest {

    private fun entry(id: String, kind: String, name: String, desc: String = "描述-$name", hint: String = "h") =
        com.pyassist.ui.tools.CapEntry(id, kind, name, desc, hint)

    @Test
    fun `解析 取最后一条方括号行 降级留痕行不干扰`() {
        // capability.py 单族失败会 print 留痕行，main() 的 JSON 恒为最后一行（单行契约）
        val text = "[capability] 采集 mcp_service 失败（跳过该族）: boom\n" +
            """[{"id":"group:notify_ops","kind":"builtin_group","name":"notify_ops","desc":"通知栏操作","invoke_hint":"调 enable_tools"}]""" +
            "\n"
        val out = parseCapabilities(text)
        assertEquals(1, out.size)
        assertEquals("group:notify_ops", out[0].id)
        assertEquals("builtin_group", out[0].kind)
        assertEquals("notify_ops", out[0].name)
        assertEquals("调 enable_tools", out[0].hint)
    }

    @Test
    fun `解析 坏输出兜底空表`() {
        assertEquals(emptyList<Any>(), parseCapabilities(""))
        assertEquals(emptyList<Any>(), parseCapabilities("not json at all"))
        assertEquals(emptyList<Any>(), parseCapabilities("[broken json"))
        // 多条 '[' 行：取最后一条（留痕行在前、JSON 在后；最后一条是坏 JSON → 空表而非误取前行）
        assertEquals(emptyList<Any>(), parseCapabilities("[1,2]\n[broken"))
        val two = parseCapabilities(
            "[capability] 采集失败留痕\n" +
                """[{"id":"a","kind":"script","name":"n","desc":"d","invoke_hint":"h"}]"""
        )
        assertEquals(1, two.size)
        assertEquals("a", two[0].id)
    }

    @Test
    fun `过滤 name 与 desc 子串 忽略大小写 空词全量`() {
        val entries = listOf(
            entry("group:notify_ops", "builtin_group", "notify_ops", "通知栏操作"),
            entry("script:7", "script", "daily.brief", "每日简报"),
            entry("webapp:打卡", "webapp", "打卡面板", "Daily Checkin WebApp")
        )
        assertEquals(3, filterCapabilities(entries, "").size)
        assertEquals(3, filterCapabilities(entries, "  ").size)
        assertEquals(listOf("daily.brief"), filterCapabilities(entries, "简报").map { it.name })
        assertEquals(listOf("notify_ops"), filterCapabilities(entries, "NOTIFY").map { it.name })
        assertEquals(listOf("打卡面板"), filterCapabilities(entries, "checkin").map { it.name })
        assertEquals(emptyList<Any>(), filterCapabilities(entries, "绝不存在"))
    }

    @Test
    fun `分组标题 五族映射 其他兜底`() {
        assertEquals("内置工具组", capKindTitle("builtin_group"))
        assertEquals("核心常驻工具", capKindTitle("builtin_tool"))
        assertEquals("MCP 服务", capKindTitle("mcp_service"))
        assertEquals("暴露脚本", capKindTitle("script"))
        assertEquals("WebApp", capKindTitle("webapp"))
        assertEquals("其他", capKindTitle("???"))
    }

    @Test
    fun `用户向用法提示 按 kind 文案化`() {
        assertEquals(
            "对 AI 说「用 notify_ops」即可唤起该组能力",
            capUserHint(entry("group:notify_ops", "builtin_group", "notify_ops"))
        )
        assertEquals(
            "对 AI 说「运行 daily.brief」即可",
            capUserHint(entry("script:7", "script", "daily.brief"))
        )
        assertEquals(
            "深链打开：pyassist://webapp/打卡",
            capUserHint(entry("webapp:打卡", "webapp", "打卡面板"))
        )
        assertTrue(capUserHint(entry("mcp:x", "mcp_service", "x")).contains("工具表"))
        assertTrue(capUserHint(entry("tool:t", "builtin_tool", "t")).contains("核心工具"))
        // 未知 kind 回落原始 hint
        assertEquals("h", capUserHint(entry("z:1", "???", "n", hint = "h")))
    }
}
