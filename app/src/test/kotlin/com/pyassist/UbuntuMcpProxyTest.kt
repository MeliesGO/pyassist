package com.pyassist

import com.pyassist.webide.McpChannel
import com.pyassist.webide.UbuntuMcpPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** UbuntuMcpPresets（P3：npm+pip 双通道预设表 + 安装/启动命令分派 + ubuntu_mcp.json 标记格式）用例。 */
class UbuntuMcpProxyTest {

    @Test
    fun `预设表 七预设双通道 端口顺延唯一 启动命令钉死`() {
        val presets = UbuntuMcpPresets.PRESETS
        assertEquals(7, presets.size)
        assertEquals(
            listOf("filesystem", "memory", "everything", "fetch", "time", "sqlite", "playwright"),
            presets.map { it.name }
        )
        // npm 系四 + pip 系三
        assertEquals(
            listOf(McpChannel.NPM, McpChannel.NPM, McpChannel.NPM, McpChannel.PIP, McpChannel.PIP, McpChannel.PIP, McpChannel.NPM),
            presets.map { it.channel }
        )
        // 端口 8851-8857 顺延唯一（避开 8765/8766 既有服务）
        assertEquals(listOf(8851, 8852, 8853, 8854, 8855, 8856, 8857), presets.map { it.port })
        assertEquals(7, presets.map { it.port }.toSet().size)
        // 启动命令钉死（pypi 2026-09-17 实证）：fetch/time 有 __main__.py 走 -m；
        // sqlite 无 __main__.py 且 db 路径是 --db-path 旗标——走 pip console script
        fun of(name: String) = presets.first { it.name == name }
        assertEquals("npx -y @modelcontextprotocol/server-filesystem /root/shared", of("filesystem").startCmd)
        assertEquals("python3 -m mcp_server_fetch", of("fetch").startCmd)
        assertEquals("python3 -m mcp_server_time", of("time").startCmd)
        assertEquals("mcp-server-sqlite --db-path /root/shared/pyassist.db", of("sqlite").startCmd)
        // 安装包名
        assertEquals("mcp-server-fetch", of("fetch").installPkg)
        assertEquals("mcp-server-sqlite", of("sqlite").installPkg)
        // playwright：chromium 通道 + headless/no-sandbox + 截图落盘 + 导航超时压到代理预算内
        val pw = of("playwright")
        assertTrue(pw.startCmd.contains("--headless") && pw.startCmd.contains("--no-sandbox"))
        assertTrue(pw.startCmd.contains("--image-responses omit"))
        assertTrue(pw.startCmd.contains("--timeout-navigation 45000"))
        assertFalse(pw.startCmd.contains("--browser chrome"))
        assertTrue(pw.extraInstallCmd.contains("playwright install --with-deps chromium"))
    }

    @Test
    fun `安装命令 通道分派 npm 全局 pip 系统`() {
        fun of(name: String) = UbuntuMcpPresets.PRESETS.first { it.name == name }
        assertEquals(
            "npm install -g @modelcontextprotocol/server-filesystem",
            UbuntuMcpPresets.installCommand(of("filesystem"))
        )
        assertEquals(
            "pip3 install --break-system-packages mcp-server-time",
            UbuntuMcpPresets.installCommand(of("time"))
        )
        // extraInstallCmd 非空时 && 续跑（playwright 下载 chromium 运行时）；空串不影响其余预设
        val pw = UbuntuMcpPresets.installCommand(of("playwright"))
        assertTrue(pw.startsWith("npm install -g @playwright/mcp && "))
        assertTrue(pw.contains("playwright install --with-deps chromium"))
    }

    @Test
    fun `注册名 ubuntu 前缀 防与用户外部服务撞名`() {
        assertEquals("ubuntu-filesystem", UbuntuMcpPresets.registerName("filesystem"))
        assertEquals("ubuntu-sqlite", UbuntuMcpPresets.registerName("sqlite"))
    }

    @Test
    fun `标记解析 向后兼容 旧格式默认自启 显式集合优先`() {
        // P2 旧格式（无 autostart 键）：已安装即自启（默认开）
        val legacy = UbuntuMcpPresets.parseFlags("""{"installed":["filesystem","memory"]}""")
        assertEquals(setOf("filesystem", "memory"), legacy.installed)
        assertNull(legacy.autostart)
        assertTrue(UbuntuMcpPresets.autostartOf(legacy, "filesystem"))
        assertTrue(UbuntuMcpPresets.autostartOf(legacy, "memory"))
        assertFalse(UbuntuMcpPresets.autostartOf(legacy, "fetch"))
        // 显式集合：键在则按集合（含只留一个）
        val explicit = UbuntuMcpPresets.parseFlags("""{"installed":["a","b"],"autostart":["a"]}""")
        assertTrue(UbuntuMcpPresets.autostartOf(explicit, "a"))
        assertFalse(UbuntuMcpPresets.autostartOf(explicit, "b"))
        // 显式空集合 = 全关（用户全拨掉了，与「键缺失」语义不同）
        val allOff = UbuntuMcpPresets.parseFlags("""{"installed":["a"],"autostart":[]}""")
        assertEquals(emptySet<String>(), allOff.autostart)
        assertFalse(UbuntuMcpPresets.autostartOf(allOff, "a"))
    }

    @Test
    fun `标记序列化 显式 JSONArray 往返 缺省键不落地 坏数据兜底`() {
        // 显式 JSONArray（Android 内建 org.json 不包装 Collection，"[memory]" 字符串事故防回归）
        val json = UbuntuMcpPresets.flagsToJson(setOf("memory"), setOf("memory"))
        assertTrue(json.contains("\"installed\":[\"memory\"]"))
        assertTrue(json.contains("\"autostart\":[\"memory\"]"))
        // 往返
        val back = UbuntuMcpPresets.parseFlags(json)
        assertEquals(setOf("memory"), back.installed)
        assertEquals(setOf("memory"), back.autostart)
        // autostart=null 不写该键（保持旧格式形态）
        assertFalse(UbuntuMcpPresets.flagsToJson(setOf("a"), null).contains("autostart"))
        // 坏数据一律空 flags
        val bad = UbuntuMcpPresets.parseFlags("not json")
        assertTrue(bad.installed.isEmpty())
        assertNull(bad.autostart)
        assertTrue(UbuntuMcpPresets.parseFlags("").installed.isEmpty())
        assertTrue(UbuntuMcpPresets.parseFlags("""{"installed":"filesystem"}""").installed.isEmpty())
        assertTrue(UbuntuMcpPresets.parseFlags("""{"installed":[1,null,""]}""").installed.isEmpty())
    }
}
