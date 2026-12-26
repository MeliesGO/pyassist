package com.pyassist

import com.pyassist.data.ServiceSupervisorCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** ServiceSupervisorCore（服务定义解析/校验 + 重启退避 + 日志轮转 + 预设表）用例；与 upy_supervisor.py 双端契约对齐。 */
class ServiceSupervisorCoreTest {

    @Test
    fun `定义解析 缺省归一化`() {
        val def = ServiceSupervisorCore.parseDef("""{"name":"demo","cmd":"sleep 1"}""")
        assertEquals("demo", def.name)
        assertEquals(ServiceSupervisorCore.DEFAULT_WORKDIR, def.workdir)
        assertEquals(emptyMap<String, String>(), def.env)
        assertFalse(def.autostart)
        assertEquals(ServiceSupervisorCore.RestartPolicy.ON_FAILURE, def.restart)
        assertEquals("127.0.0.1", def.host)   // 安全默认：回环
    }

    @Test
    fun `定义解析 全字段 含显式对外 host`() {
        val def = ServiceSupervisorCore.parseDef(
            """{"name":"web-1","cmd":"python3 -m http.server","workdir":"/root",
               |"env":{"A":"b"},"autostart":true,"restart":"always","host":"0.0.0.0"}""".trimMargin()
        )
        assertEquals("0.0.0.0", def.host)
        assertEquals(ServiceSupervisorCore.RestartPolicy.ALWAYS, def.restart)
        assertTrue(def.autostart)
        assertEquals(mapOf("A" to "b"), def.env)
    }

    @Test
    fun `定义解析 非法字段逐个拒绝`() {
        val cases = listOf(
            """{"cmd":"x"}""",
            """{"name":"带中文","cmd":"x"}""",
            """{"name":"${"a".repeat(33)}","cmd":"x"}""",
            """{"name":"ok","cmd":"x","workdir":"relative/dir"}""",
            """{"name":"ok","cmd":"x","restart":"sometimes"}""",
            """{"name":"ok","cmd":"x","host":"192.168.1.1"}""",
            """{"name":"ok","cmd":"x","env":{"A":1}}""",
            // noexec 闸：命令位落 /root/shared 的定义在解析即拒（bins 字段才是正解）
            """{"name":"ok","cmd":"/root/shared/services/bin/frpc -c x.toml"}""",
            """{"name":"ok","cmd":"./x.sh","workdir":"/root/shared/services"}""",
            // bins 形态：非工作区路径 / 含 .. 上跳都拒
            """{"name":"ok","cmd":"sleep 1","bins":["/usr/local/x"]}""",
            """{"name":"ok","cmd":"sleep 1","bins":["/root/shared/../x"]}"""
        )
        cases.forEach { json ->
            try {
                ServiceSupervisorCore.parseDef(json)
                fail("应当拒绝：$json")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun `noexec 风险检测 与 Python 侧同规`() {
        // 与 tools/tests/vectors/service_def.json 的 noexec_cases 双端同规（漂移两边同改）
        // 风险命中：命令位在 /root/shared（绝对/相对/包装器前缀）
        ServiceSupervisorCore.noexecRisk("/root/shared/services/bin/frpc -c x.toml", "/root/shared")
            .let { assertTrue(it != null && "noexec" in it) }
        assertNotNull(ServiceSupervisorCore.noexecRisk("./x.sh", "/root/shared/services"))
        assertNotNull(ServiceSupervisorCore.noexecRisk("../bin/x", "/root/shared/services"))
        assertNotNull(ServiceSupervisorCore.noexecRisk("nohup /root/shared/x &", "/root"))
        assertNotNull(ServiceSupervisorCore.noexecRisk("VAR=1 exec /root/shared/x", "/root"))
        // 无风险：解释器调用 / 路径只是参数 / 命令在 rootfs / 裸名走 PATH
        assertNull(ServiceSupervisorCore.noexecRisk("python3 /root/shared/x.py", "/root/shared"))
        assertNull(ServiceSupervisorCore.noexecRisk("bash x.sh", "/root/shared"))
        assertNull(ServiceSupervisorCore.noexecRisk("frpc -c /root/shared/services/frpc.toml", "/root/shared"))
        assertNull(ServiceSupervisorCore.noexecRisk("./alist server", "/usr/local/alist"))
        assertNull(ServiceSupervisorCore.noexecRisk("node /root/shared/mcp/dist/index.js", "/root/shared"))
        assertNull(ServiceSupervisorCore.noexecRisk("sleep 100", "/root/shared"))
        // alist 预设多行形态（含花括号组/timeout/exec）不误拦
        val alistCmd = "[ -f data/config.json ] || { timeout 8 ./alist server --data ./data >/dev/null 2>&1 || true; }\n" +
            "python3 -c \"pass\" || true\nexec ./alist server --data ./data"
        assertNull(ServiceSupervisorCore.noexecRisk(alistCmd, "/usr/local/alist"))
    }

    @Test
    fun `bins 登台字段 解析 校验 往返`() {
        val def = ServiceSupervisorCore.parseDef(
            """{"name":"demo","cmd":"frpc -c x.toml","bins":["/root/shared/services/bin/frpc"]}"""
        )
        assertEquals(listOf("/root/shared/services/bin/frpc"), def.bins)
        // 往返不丢字段
        assertEquals(def, ServiceSupervisorCore.parseDef(ServiceSupervisorCore.defToJson(def)))
        // 空 bins 不写键（旧格式形态），解析回落空表
        val noBins = ServiceSupervisorCore.ServiceDef(name = "a", cmd = "sleep 1")
        assertFalse(ServiceSupervisorCore.defToJson(noBins).contains("bins"))
    }

    @Test
    fun `定义 JSON 往返一致`() {
        val def = ServiceSupervisorCore.ServiceDef(
            name = "alist", cmd = "./alist server", workdir = "/usr/local/alist",
            env = mapOf("X" to "1"), autostart = true,
            restart = ServiceSupervisorCore.RestartPolicy.ALWAYS, host = "0.0.0.0"
        )
        assertEquals(def, ServiceSupervisorCore.parseDef(ServiceSupervisorCore.defToJson(def)))
    }

    @Test
    fun `重启退避 指数翻倍封顶 超限放弃`() {
        // 双端契约：与 upy_supervisor.backoff_delay 同序列
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L),
            (1..8).map { ServiceSupervisorCore.backoffDelayMs(it) }
        )
        assertFalse(ServiceSupervisorCore.shouldGiveUp(5))  // 第 5 次仍重起
        assertTrue(ServiceSupervisorCore.shouldGiveUp(6))   // 第 6 次进 failed
    }

    @Test
    fun `日志轮转 阈值与命名`() {
        assertFalse(ServiceSupervisorCore.shouldRotate(0L, 10))                       // 空文件不轮
        assertFalse(ServiceSupervisorCore.shouldRotate(1_048_000L, 500))              // 未超
        assertTrue(ServiceSupervisorCore.shouldRotate(1_048_000L, 1_000))             // 写后超 1MB
        assertEquals("demo.log", ServiceSupervisorCore.logFileName("demo"))
        assertEquals("demo.log.1", ServiceSupervisorCore.rotatedLogName("demo"))
        assertEquals(1_048_576L, ServiceSupervisorCore.LOG_MAX_BYTES)
    }

    @Test
    fun `运行时长格式化`() {
        assertEquals("9s", ServiceSupervisorCore.formatUptime(9))
        assertEquals("5m", ServiceSupervisorCore.formatUptime(300))
        assertEquals("2h3m", ServiceSupervisorCore.formatUptime(7_380))
        assertEquals("1d2h", ServiceSupervisorCore.formatUptime(93_600))
    }

    @Test
    fun `状态字 wire 映射`() {
        assertEquals(
            ServiceSupervisorCore.ServiceState.RUNNING,
            ServiceSupervisorCore.ServiceState.of("running")
        )
        assertEquals(
            ServiceSupervisorCore.ServiceState.DEF_ERROR,
            ServiceSupervisorCore.ServiceState.of("def_error")
        )
        assertEquals(ServiceSupervisorCore.ServiceState.UNKNOWN, ServiceSupervisorCore.ServiceState.of("???"))
    }

    @Test
    fun `预设表 四预设 id 唯一 定义皆合法 不占 MCP 端口段`() {
        val presets = ServiceSupervisorCore.PRESETS
        assertEquals(listOf("frpc", "alist", "nonebot2", "custom"), presets.map { it.id })
        assertEquals(4, presets.map { it.id }.toSet().size)
        presets.forEach { p ->
            assertTrue(p.name.isNotBlank() && p.desc.isNotBlank())
            // 端口若给出须避开 MCP 托管段 8851-8856
            p.port?.let { assertTrue(it !in 8851..8856) }
        }
        // 可安装预设（非 custom）的服务定义必须过自家校验；custom 是引导占位，走新建对话框
        presets.filter { it.installCmd != null }.forEach { p ->
            assertNull(p.id, ServiceSupervisorCore.validateDef(p.def))
            assertNotNull(p.def.name)
        }
        assertNull(presets.first { it.id == "custom" }.installCmd)
        // alist/nonebot2 默认绑回环由预设语义保证（host 字段为默认 127.0.0.1）
        presets.filter { it.installCmd != null }.forEach { p ->
            assertEquals("127.0.0.1", p.def.host)
        }
    }
}
