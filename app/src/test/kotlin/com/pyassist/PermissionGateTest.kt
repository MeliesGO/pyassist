package com.pyassist

import com.pyassist.api.PermissionGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * PermissionGate 拦截矩阵（docs/插件化运行时施工方案.md §P1）：
 * 有/无上下文 × 有/无声明 × 收紧开关 × 高危七族。
 */
class PermissionGateTest {

    @After
    fun tearDown() {
        PermissionGate.unbind()
    }

    private val high = PermissionGate.HIGH_RISK

    // ─── 纯判定矩阵 ───

    @Test
    fun `无上下文 未收紧 放行`() {
        for (p in high) assertTrue(PermissionGate.allow(null, p, strict = false))
    }

    @Test
    fun `无上下文 收紧 拒绝高危`() {
        for (p in high) assertFalse(PermissionGate.allow(null, p, strict = true))
    }

    @Test
    fun `有上下文 声明了 放行`() {
        val ctx = PermissionGate.Ctx("n8n-board", high)
        for (p in high) assertTrue(PermissionGate.allow(ctx, p, strict = false))
        for (p in high) assertTrue(PermissionGate.allow(ctx, p, strict = true))
    }

    @Test
    fun `有上下文 未声明 拒绝（fail-closed）`() {
        val ctx = PermissionGate.Ctx("evil", emptySet())
        for (p in high) assertFalse(PermissionGate.allow(ctx, p, strict = false))
        for (p in high) assertFalse(PermissionGate.allow(ctx, p, strict = true))
    }

    @Test
    fun `有上下文 部分声明 只放行已声明`() {
        val ctx = PermissionGate.Ctx("part", setOf("notify", "clipboard"))
        assertTrue(PermissionGate.allow(ctx, "notify", strict = true))
        assertTrue(PermissionGate.allow(ctx, "clipboard", strict = true))
        assertFalse(PermissionGate.allow(ctx, "a11y", strict = true))
        assertFalse(PermissionGate.allow(ctx, "remote", strict = true))
    }

    @Test
    fun `非高危族 一律放行`() {
        val ctx = PermissionGate.Ctx("x", emptySet())
        for (p in listOf("files", "net", "tts", "sound", "vdb", "docker", "services", "triggers", "skills")) {
            assertTrue(PermissionGate.allow(null, p, strict = true))
            assertTrue(PermissionGate.allow(ctx, p, strict = true))
        }
    }

    @Test
    fun highRiskIsSevenFamilies() {
        assertEquals(
            setOf("a11y", "notify", "clipboard", "popup", "shizuku", "termux", "remote"),
            high
        )
    }

    // ─── bind/check 线程本地 ───

    @Test
    fun `bind 后 check 按声明判`() {
        PermissionGate.bind(PermissionGate.Ctx("p1", setOf("notify")), strict = false)
        PermissionGate.check("notify") // 不抛
        try {
            PermissionGate.check("a11y")
            fail("未声明 a11y 应抛")
        } catch (e: PermissionGate.PermissionDeniedException) {
            assertTrue(e.message!!.contains("p1"))
            assertTrue(e.message!!.contains("a11y"))
        }
    }

    @Test
    fun `未 bind 且收紧 check 拒绝`() {
        // 不 bind = 无上下文；strict 只能经 bind 注入，故这里 bind(null, strict=true)
        PermissionGate.bind(null, strict = true)
        try {
            PermissionGate.check("remote")
            fail("收紧下无上下文应抛")
        } catch (e: PermissionGate.PermissionDeniedException) {
            assertTrue(e.message!!.contains("收紧"))
        }
    }

    @Test
    fun `未 bind 默认放行（strict=false）`() {
        // tls 未写入时 strict 视为 false
        PermissionGate.unbind()
        PermissionGate.check("a11y") // 不抛
    }

    @Test
    fun `unbind 后回到无上下文`() {
        PermissionGate.bind(PermissionGate.Ctx("p", setOf("a11y")), strict = true)
        PermissionGate.check("a11y")
        PermissionGate.unbind()
        // strict 丢失 → 默认 false → 放行
        PermissionGate.check("a11y")
    }

    @Test
    fun `线程隔离 两线程互不串味`() {
        val t1Ok = AtomicReference<Boolean>()
        val t2Ok = AtomicReference<Boolean>()
        val latch = CountDownLatch(2)
        val t1 = Thread {
            PermissionGate.bind(PermissionGate.Ctx("t1", setOf("notify")), strict = false)
            try {
                PermissionGate.check("notify")
                t1Ok.set(true)
            } catch (_: Throwable) {
                t1Ok.set(false)
            } finally {
                PermissionGate.unbind()
                latch.countDown()
            }
        }
        val t2 = Thread {
            // t2 有自己的上下文，未声明 notify
            PermissionGate.bind(PermissionGate.Ctx("t2", emptySet()), strict = false)
            try {
                PermissionGate.check("notify")
                t2Ok.set(false) // 不该过
            } catch (_: PermissionGate.PermissionDeniedException) {
                t2Ok.set(true)
            } finally {
                PermissionGate.unbind()
                latch.countDown()
            }
        }
        t1.start(); t2.start()
        latch.await()
        assertEquals(true, t1Ok.get())
        assertEquals(true, t2Ok.get())
    }

    @Test
    fun `current 返回绑定上下文`() {
        assertNullSafe(PermissionGate.current())
        val ctx = PermissionGate.Ctx("z", setOf("popup"))
        PermissionGate.bind(ctx, strict = true)
        assertEquals(ctx, PermissionGate.current())
        assertTrue(PermissionGate.currentStrict())
    }

    private fun assertNullSafe(v: Any?) {
        assertTrue(v == null)
    }
}
