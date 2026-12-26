package com.pyassist

import com.pyassist.webide.HostedMcpService
import com.pyassist.webide.McpChannel
import com.pyassist.webide.McpClientStore
import com.pyassist.webide.UbuntuMcpPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MCP 管理面（mcp_admin 工具组 Kotlin 侧）用例：
 * 自定义服务表持久化往返 / 端口池分配 / 启动命令推导 / 名称校验 /
 * McpClientStore 注册表损坏拒写保护 + 入口校验 + 更新（原地改/改名/撞名）。
 */
class McpAdminTest {

    // ─── 自定义表持久化（ubuntu_mcp.json custom 键） ───

    @Test
    fun `自定义表 序列化往返 缺省键不落地 坏项丢弃`() {
        val custom = mapOf(
            "notion" to HostedMcpService("notion", McpChannel.NPM, "@notion/mcp", "npx -y @notion/mcp", 8857, "自定义"),
            "qqmail" to HostedMcpService("qqmail", McpChannel.PIP, "mcp-qqmail", "python3 -m mcp_qqmail", 8858, "")
        )
        val json = UbuntuMcpPresets.flagsToJson(setOf("filesystem"), setOf("filesystem"), custom)
        val back = UbuntuMcpPresets.parseFlags(json)
        assertEquals(setOf("filesystem"), back.installed)
        assertEquals(2, back.custom.size)
        assertEquals("npx -y @notion/mcp", back.custom["notion"]?.startCmd)
        assertEquals(McpChannel.PIP, back.custom["qqmail"]?.channel)
        assertEquals(8858, back.custom["qqmail"]?.port)
        assertEquals("mcp-qqmail", back.custom["qqmail"]?.installPkg)
        // custom 为空不写该键（保持旧格式形态）
        assertFalse(UbuntuMcpPresets.flagsToJson(setOf("a"), null).contains("custom"))
        // 旧格式文件（无 custom 键）解析=空表
        assertTrue(UbuntuMcpPresets.parseFlags("""{"installed":["filesystem"]}""").custom.isEmpty())
        // 坏项丢弃保好项：缺 startCmd / 端口非法 / 通道未知全丢
        val mixed = UbuntuMcpPresets.parseFlags(
            """{"custom":{
                "good":{"channel":"npm","package":"p","startCmd":"npx p","port":8857},
                "nocmd":{"channel":"npm","package":"p","port":8858},
                "badport":{"channel":"npm","package":"p","startCmd":"x","port":80},
                "badch":{"channel":"golang","package":"p","startCmd":"x","port":8859}
            }}"""
        )
        assertEquals(setOf("good"), mixed.custom.keys)
    }

    // ─── 启动命令推导 / 名称校验 ───

    @Test
    fun `启动命令缺省推导 npm npx 形态 pip 模块名横线转下划线`() {
        assertEquals("npx -y @modelcontextprotocol/server-memory",
            UbuntuMcpPresets.defaultStartCmd(McpChannel.NPM, "@modelcontextprotocol/server-memory"))
        assertEquals("python3 -m mcp_server_fetch",
            UbuntuMcpPresets.defaultStartCmd(McpChannel.PIP, "mcp-server-fetch"))
    }

    @Test
    fun `自定义名 形态收紧 预设撞名拒绝`() {
        assertTrue(UbuntuMcpPresets.validCustomName("notion"))
        assertTrue(UbuntuMcpPresets.validCustomName("qq-mail_2"))
        // 预设撞名
        assertFalse(UbuntuMcpPresets.validCustomName("filesystem"))
        // 形态：大写/空白/前导符号/空串/超长
        assertFalse(UbuntuMcpPresets.validCustomName("Notion"))
        assertFalse(UbuntuMcpPresets.validCustomName("my svc"))
        assertFalse(UbuntuMcpPresets.validCustomName("-svc"))
        assertFalse(UbuntuMcpPresets.validCustomName(""))
        assertFalse(UbuntuMcpPresets.validCustomName("a".repeat(33)))
    }

    // ─── 端口池 ───

    @Test
    fun `端口分配 顺延首个可用 跳过保留口与已占 预绑定探测`() {
        val allProbe = { _: Int -> true }
        // 空占用 → 池底
        assertEquals(UbuntuMcpPresets.CUSTOM_PORT_MIN, UbuntuMcpPresets.allocatePort(emptySet(), allProbe))
        // 已占顺延
        assertEquals(UbuntuMcpPresets.CUSTOM_PORT_MIN + 2,
            UbuntuMcpPresets.allocatePort(
                setOf(UbuntuMcpPresets.CUSTOM_PORT_MIN, UbuntuMcpPresets.CUSTOM_PORT_MIN + 1), allProbe))
        // 保留口 8899 在池区间内：必须跳过
        val taken = UbuntuMcpPresets.allocatePort(
            (UbuntuMcpPresets.CUSTOM_PORT_MIN..8898).toSet(), allProbe)
        assertEquals(8900, taken)
        // 预绑定探测失败（真实占用）跳过
        val probeFailFirst = { p: Int -> p != UbuntuMcpPresets.CUSTOM_PORT_MIN }
        assertEquals(UbuntuMcpPresets.CUSTOM_PORT_MIN + 1,
            UbuntuMcpPresets.allocatePort(emptySet(), probeFailFirst))
        // 池耗尽 → null
        assertNull(UbuntuMcpPresets.allocatePort(
            (UbuntuMcpPresets.CUSTOM_PORT_MIN..UbuntuMcpPresets.CUSTOM_PORT_MAX).toSet(), allProbe))
    }

    @Test
    fun `显式端口 可用性判定 保留口预设口已占口拒绝`() {
        val used = setOf(8860)
        val ok = { _: Int -> true }
        assertTrue(UbuntuMcpPresets.portAvailable(9000, used, ok))
        assertFalse(UbuntuMcpPresets.portAvailable(8899, emptySet(), ok))   // upy worker 保留口
        assertFalse(UbuntuMcpPresets.portAvailable(8765, emptySet(), ok))   // HTTP 触发器保留口
        assertFalse(UbuntuMcpPresets.portAvailable(8851, emptySet(), ok))   // 预设 filesystem 口
        assertFalse(UbuntuMcpPresets.portAvailable(8860, used, ok))         // 自定义已占
        assertFalse(UbuntuMcpPresets.portAvailable(9000, emptySet()) { false })  // 预绑定失败
        assertFalse(UbuntuMcpPresets.portAvailable(80, emptySet(), ok))     // 非法端口段
    }

    // ─── 注册表损坏保护 + 入口校验（纯文件面） ───

    private fun tempFile(content: String?): File {
        val f = File.createTempFile("mcp_servers", ".json")
        if (content != null) f.writeText(content)
        return f
    }

    @Test
    fun `注册表损坏 add remove 拒写 原文件不动`() {
        val f = tempFile("""{"broken": [""")
        val err = McpClientStore.addTo(f, McpClientStore.McpRemote("a", "http://x/mcp"))
        assertEquals(McpClientStore.CORRUPT_ERROR, err)
        assertEquals(McpClientStore.CORRUPT_ERROR, McpClientStore.removeFrom(f, "a"))
        assertEquals("损坏文件不得被覆写", """{"broken": [""", f.readText())
        // 文件不存在 ≠ 损坏（首次使用就是没文件）：可写（目录名唯一，防跨运行残留干扰）
        val g = File(f.parentFile, "nonexistent-${System.nanoTime()}/mcp_servers.json")
        assertNull(McpClientStore.addTo(g, McpClientStore.McpRemote("a", "http://x/mcp")))
        assertEquals("a", McpClientStore.readAll(g)!![0].name)
    }

    @Test
    fun `入口校验 名称冲突 URL 形态 名称形态`() {
        val f = tempFile("""[{"name":"notion","url":"https://mcp.notion.com/mcp","token":"","enabled":true}]""")
        // 名称冲突
        assertEquals("名称「notion」已存在",
            McpClientStore.addTo(f, McpClientStore.McpRemote("notion", "http://other/mcp")))
        // URL 形态
        assertEquals("URL 须以 http(s):// 开头",
            McpClientStore.addTo(f, McpClientStore.McpRemote("a", "ws://x/mcp")))
        assertTrue("缺主机要拦",
            McpClientStore.addTo(f, McpClientStore.McpRemote("a", "http://"))!!.contains("URL 形态非法"))
        // 名称形态
        assertEquals("名称不能为空", McpClientStore.addTo(f, McpClientStore.McpRemote(" ", "http://x/mcp")))
        assertTrue("名称含空白要拦",
            McpClientStore.addTo(f, McpClientStore.McpRemote("my svc", "http://x/mcp"))!!.contains("空白"))
        // 正常新增 + 往返
        assertNull(McpClientStore.addTo(f, McpClientStore.McpRemote("qq", "https://q.example/mcp", "t")))
        val all = McpClientStore.readAll(f)!!
        assertEquals(2, all.size)
        assertEquals("t", all.first { it.name == "qq" }.token)
        // 删除
        assertNull(McpClientStore.removeFrom(f, "notion"))
        assertEquals(listOf("qq"), McpClientStore.readAll(f)!!.map { it.name })
    }

    @Test
    fun `更新 原地改 改名 撞名 不存在 损坏拒写`() {
        val f = tempFile(
            """[{"name":"notion","url":"https://mcp.notion.com/mcp","token":"t0","enabled":false},""" +
                """{"name":"qq","url":"https://q.example/mcp","token":"","enabled":true}]"""
        )
        // 原地改 url/token，enabled 由调用侧传入（保留原值是 UI 职责）
        assertNull(McpClientStore.updateIn(f, "notion", McpClientStore.McpRemote("notion", "https://v2.notion.com/mcp", "t1", false)))
        val cur = McpClientStore.readAll(f)!!
        assertEquals("https://v2.notion.com/mcp", cur.first { it.name == "notion" }.url)
        assertEquals("t1", cur.first { it.name == "notion" }.token)
        assertFalse(cur.first { it.name == "notion" }.enabled)
        // 改名成功
        assertNull(McpClientStore.updateIn(f, "notion", McpClientStore.McpRemote("notion2", "https://v2.notion.com/mcp")))
        assertEquals(listOf("notion2", "qq"), McpClientStore.readAll(f)!!.map { it.name })
        // 改名撞名（排除自身：同名更新不算撞）
        assertEquals("名称「qq」已存在",
            McpClientStore.updateIn(f, "notion2", McpClientStore.McpRemote("qq", "https://v2.notion.com/mcp")))
        assertNull(McpClientStore.updateIn(f, "qq", McpClientStore.McpRemote("qq", "https://new-q.example/mcp")))
        // 更新不存在的条目
        assertEquals("服务「ghost」不存在",
            McpClientStore.updateIn(f, "ghost", McpClientStore.McpRemote("ghost", "http://x/mcp")))
        // 新条目本身非法（校验先行）
        assertEquals("URL 须以 http(s):// 开头",
            McpClientStore.updateIn(f, "qq", McpClientStore.McpRemote("qq", "ws://x/mcp")))
        // 损坏拒写
        val broken = tempFile("""{"broken": [""")
        assertEquals(McpClientStore.CORRUPT_ERROR,
            McpClientStore.updateIn(broken, "a", McpClientStore.McpRemote("a", "http://x/mcp")))
        assertEquals("损坏文件不得被覆写", """{"broken": [""", broken.readText())
    }
}
