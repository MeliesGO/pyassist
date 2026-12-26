package com.pyassist

import com.pyassist.api.ShizukuBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * ShizukuBridge（改进方向 8，完全可选 shell 级执行）纯逻辑用例：
 * 状态词映射 / 命令参数校验 / 超时钳制 / 有界读取截断 / 错误文案口径 / 结果 JSON 形态。
 * 不碰 Shizuku 类与 Android 框架（那些路径真机自测），保证 JVM 直跑。
 */
class ShizukuBridgeTest {

    @Test
    fun `状态四态词映射稳定（桥 JSON 协议字段）`() {
        assertEquals("not_installed", ShizukuBridge.stateName(ShizukuBridge.State.NOT_INSTALLED))
        assertEquals("not_running", ShizukuBridge.stateName(ShizukuBridge.State.NOT_RUNNING))
        assertEquals("not_authorized", ShizukuBridge.stateName(ShizukuBridge.State.NOT_AUTHORIZED))
        assertEquals("ready", ShizukuBridge.stateName(ShizukuBridge.State.READY))
    }

    @Test
    fun `命令校验 空白超长NUL拒绝 正常放行`() {
        assertEquals("命令为空", ShizukuBridge.validateCommand(""))
        assertEquals("命令为空", ShizukuBridge.validateCommand("   \n "))
        assertEquals(
            "命令过长（>${ShizukuBridge.MAX_COMMAND_CHARS} 字符；大输入请落文件后引用路径）",
            ShizukuBridge.validateCommand("x".repeat(ShizukuBridge.MAX_COMMAND_CHARS + 1))
        )
        assertEquals("命令含非法 NUL 字符", ShizukuBridge.validateCommand("echo a\u0000b"))
        // 合法命令（含空格/管道/引号/中文）放行
        assertNull(ShizukuBridge.validateCommand("settings put global animator_duration_scale 0.5"))
        assertNull(ShizukuBridge.validateCommand("echo '你好' | grep 你"))
        assertNull(ShizukuBridge.validateCommand("x".repeat(ShizukuBridge.MAX_COMMAND_CHARS)))
    }

    @Test
    fun `超时钳制 1秒到10分钟`() {
        assertEquals(1_000L, ShizukuBridge.coerceTimeoutMs(0))
        assertEquals(1_000L, ShizukuBridge.coerceTimeoutMs(-5))
        assertEquals(30_000L, ShizukuBridge.coerceTimeoutMs(30_000))
        assertEquals(600_000L, ShizukuBridge.coerceTimeoutMs(Long.MAX_VALUE))
    }

    @Test
    fun `有界读取 短输出直通 超长截头保留且排空不卡死`() {
        // 短输出：完整保留，不截断
        val small = ShizukuBridge.BoundedReader(ByteArrayInputStream("hello".toByteArray()), 16)
        small.readAll()
        assertEquals("hello", small.text())
        assertFalse(small.truncated)

        // 超长（1MB 有限流，上限 256B）：留前 256 字节，读完全部（排空），truncated 打标
        val big = ByteArray(1024 * 1024) { 'a'.code.toByte() }
        big[255] = 'Z'.code.toByte()
        val capped = ShizukuBridge.BoundedReader(ByteArrayInputStream(big), 256)
        capped.readAll()
        assertTrue(capped.truncated)
        assertEquals(256, capped.text().length)
        assertTrue(capped.text().endsWith("Z"))

        // 恰等上限不算截断
        val exact = ShizukuBridge.BoundedReader(ByteArrayInputStream(ByteArray(256)), 256)
        exact.readAll()
        assertFalse(exact.truncated)

        // UTF-8 中文按字节截断不抛异常（畸形字节替换）
        val cn = "你好".toByteArray(Charsets.UTF_8)  // 6 字节
        val half = ShizukuBridge.BoundedReader(ByteArrayInputStream(cn), 4)
        half.readAll()
        assertTrue(half.truncated)
        assertTrue(half.text().startsWith("你"))     // 前 3 字节完整成字，第 4 字节畸形被替换
    }

    @Test
    fun `错误文案口径 四态与开关未开都可操作`() {
        assertTrue(ShizukuBridge.errorForState(ShizukuBridge.State.NOT_INSTALLED, false).contains("未安装 Shizuku"))
        assertTrue(ShizukuBridge.errorForState(ShizukuBridge.State.NOT_RUNNING, false).contains("未运行"))
        assertTrue(ShizukuBridge.errorForState(ShizukuBridge.State.NOT_AUTHORIZED, false).contains("去授权"))
        assertTrue(ShizukuBridge.errorForState(ShizukuBridge.State.READY, false).contains("允许脚本使用 Shizuku"))
        assertEquals("", ShizukuBridge.errorForState(ShizukuBridge.State.READY, true))
    }

    @Test
    fun `结果 JSON 形态 成功带exitCode 失败带state 超时带timeout`() {
        val ok = ShizukuBridge.Result(ok = true, stdout = "out", stderr = "err", exitCode = 0).toJsonObject()
        assertTrue(ok.getBoolean("ok"))
        assertEquals(0, ok.getInt("exitCode"))
        assertFalse(ok.getBoolean("truncated"))
        assertFalse(ok.has("timeout"))
        assertFalse(ok.has("state"))

        val denied = ShizukuBridge.Result(
            ok = false, error = "未授权", state = "not_authorized"
        ).toJsonObject()
        assertFalse(denied.getBoolean("ok"))
        assertEquals("not_authorized", denied.getString("state"))

        val timeout = ShizukuBridge.Result(
            ok = false, error = "超时", stdout = "partial", timeout = true
        ).toJsonObject()
        assertTrue(timeout.getBoolean("timeout"))
        assertEquals("partial", timeout.getString("stdout"))
    }

    @Test
    fun `协议常量钉死`() {
        assertEquals("moe.shizuku.privileged.api", ShizukuBridge.PACKAGE)
        assertEquals(256 * 1024, ShizukuBridge.MAX_OUTPUT_BYTES)
        assertEquals(600_000L, ShizukuBridge.MAX_TIMEOUT_MS)
    }
}
