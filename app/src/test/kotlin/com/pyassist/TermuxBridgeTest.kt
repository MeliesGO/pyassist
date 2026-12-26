package com.pyassist

import com.pyassist.api.TermuxBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TermuxBridge（路线 3 外挂互操作）纯逻辑用例：协议常量对拍 / 命令 extras 组装 /
 * 结果解析（含截断）/ 三态词映射。键名是线上协议（termux-shared 源码对拍），漂移即红。
 */
class TermuxBridgeTest {

    @Test
    fun `协议常量与 termux-shared 源码逐一对拍`() {
        // 来源：TermuxConstants v0.53.0（termux-app master）+ 官方 wiki RUN_COMMAND-Intent
        assertEquals("com.termux", TermuxBridge.PACKAGE)
        assertEquals("com.termux.app.RunCommandService", TermuxBridge.SERVICE_CLASS)
        assertEquals("com.termux.RUN_COMMAND", TermuxBridge.ACTION_RUN_COMMAND)
        assertEquals("com.termux.permission.RUN_COMMAND", TermuxBridge.PERMISSION)
        assertEquals("com.termux.RUN_COMMAND_PATH", TermuxBridge.EXTRA_PATH)
        assertEquals("com.termux.RUN_COMMAND_ARGUMENTS", TermuxBridge.EXTRA_ARGUMENTS)
        assertEquals("com.termux.RUN_COMMAND_WORKDIR", TermuxBridge.EXTRA_WORKDIR)
        assertEquals("com.termux.RUN_COMMAND_BACKGROUND", TermuxBridge.EXTRA_BACKGROUND)
        assertEquals("com.termux.RUN_COMMAND_PENDING_INTENT", TermuxBridge.EXTRA_PENDING_INTENT)
        // 结果 bundle（TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE 族）
        assertEquals("result", TermuxBridge.RESULT_BUNDLE)
        assertEquals("stdout", TermuxBridge.RESULT_STDOUT)
        assertEquals("stderr", TermuxBridge.RESULT_STDERR)
        assertEquals("stdout_original_length", TermuxBridge.RESULT_STDOUT_ORIG_LEN)
        assertEquals("stderr_original_length", TermuxBridge.RESULT_STDERR_ORIG_LEN)
        assertEquals("exitCode", TermuxBridge.RESULT_EXIT_CODE)
        assertEquals("err", TermuxBridge.RESULT_ERR)
        assertEquals("errmsg", TermuxBridge.RESULT_ERRMSG)
    }

    @Test
    fun `命令 extras 组装 sh -c 包装与缺省 workdir`() {
        val e = TermuxBridge.commandExtras("ffmpeg -version", null)
        assertEquals(TermuxBridge.TERMUX_SH, e[TermuxBridge.EXTRA_PATH])
        assertArrayEquals(
            arrayOf("-c", "ffmpeg -version"),
            e[TermuxBridge.EXTRA_ARGUMENTS] as Array<String>
        )
        assertEquals(TermuxBridge.TERMUX_HOME, e[TermuxBridge.EXTRA_WORKDIR])   // 缺省 Termux home
        assertEquals(true, e[TermuxBridge.EXTRA_BACKGROUND])                    // 背景执行不拉 UI
        // 自定义 workdir 生效；空白 workdir 回落缺省
        val e2 = TermuxBridge.commandExtras("pwd", "/sdcard/Download")
        assertEquals("/sdcard/Download", e2[TermuxBridge.EXTRA_WORKDIR])
        val e3 = TermuxBridge.commandExtras("pwd", "   ")
        assertEquals(TermuxBridge.TERMUX_HOME, e3[TermuxBridge.EXTRA_WORKDIR])
    }

    @Test
    fun `结果解析 err -1 即无内部错误 exitCode 非零不算失败`() {
        val r = TermuxBridge.parseResultMap(mapOf(
            "err" to -1, "errmsg" to "", "exitCode" to 0,
            "stdout" to "hello", "stderr" to "",
            "stdout_original_length" to 5, "stderr_original_length" to 0
        ))
        assertTrue(r.ok)
        assertEquals("hello", r.stdout)
        assertEquals(0, r.exitCode)
        assertFalse(r.truncated)
        // shell 失败是数据（exitCode≠0 仍 ok）
        val r2 = TermuxBridge.parseResultMap(mapOf("err" to -1, "exitCode" to 2, "stdout" to "x"))
        assertTrue(r2.ok)
        assertEquals(2, r2.exitCode)
    }

    @Test
    fun `结果解析 Termux 侧截断与我方截断都打标`() {
        // Termux 侧截断（original_length > 实际长度）
        val r = TermuxBridge.parseResultMap(mapOf(
            "err" to -1, "stdout" to "abc", "stdout_original_length" to 5000
        ))
        assertTrue(r.truncated)
        assertEquals("abc", r.stdout)
        // 我方 32KB 截断（留尾部）
        val big = "x".repeat(40 * 1024)
        val r2 = TermuxBridge.parseResultMap(mapOf("err" to -1, "stdout" to big))
        assertTrue(r2.truncated)
        assertEquals(TermuxBridge.MAX_OUTPUT_CHARS, r2.stdout.length)
        assertEquals(big.takeLast(10), r2.stdout.takeLast(10))
    }

    @Test
    fun `结果解析 err 非 -1 是 Termux 内部错误`() {
        val r = TermuxBridge.parseResultMap(mapOf(
            "err" to 1, "errmsg" to "starting command failed", "exitCode" to -1
        ))
        assertFalse(r.ok)
        assertTrue(r.error.contains("err=1"))
        assertTrue(r.error.contains("starting command failed"))
    }

    @Test
    fun `三态词映射稳定（桥 JSON 协议字段）`() {
        assertEquals("not_installed", TermuxBridge.stateName(TermuxBridge.State.NOT_INSTALLED))
        assertEquals("not_granted", TermuxBridge.stateName(TermuxBridge.State.NOT_GRANTED))
        assertEquals("ready", TermuxBridge.stateName(TermuxBridge.State.READY))
    }

    @Test
    fun `truncateOutput 短串直通 超长按尾部截断`() {
        assertEquals("abc" to false, TermuxBridge.truncateOutput("abc", 100))
        val (t, flag) = TermuxBridge.truncateOutput("0123456789", 4)
        assertTrue(flag)
        assertEquals("6789", t)
    }
}
