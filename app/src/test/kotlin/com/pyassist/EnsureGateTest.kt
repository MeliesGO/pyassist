package com.pyassist

import com.pyassist.webide.EnsureGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** EnsureGate（按需拉起门闸）用例：并发只 spawn 一次、活值复用、死值重放、失败不缓存、remove 摘除。 */
class EnsureGateTest {

    @Test
    fun `并发 ensure 只放行一次 factory 结果共享`() = runBlocking {
        val calls = AtomicInteger()
        val gate = EnsureGate<String, String>(alive = { true })
        val results = (1..20).map {
            async(Dispatchers.IO) {
                gate.ensure("svc") {
                    calls.incrementAndGet()
                    Thread.sleep(50)   // 慢 factory 放大竞态窗口
                    "runtime"
                }
            }
        }.awaitAll()
        assertEquals(1, calls.get())
        results.forEach { assertEquals("runtime", it) }
    }

    @Test
    fun `活值复用 死值清尸重放`() = runBlocking {
        var procAlive = true
        val gate = EnsureGate<String, Int>(alive = { procAlive })
        val calls = AtomicInteger()
        assertEquals(1, gate.ensure("k") { calls.incrementAndGet() })
        assertEquals(1, gate.ensure("k") { calls.incrementAndGet() })   // 活值复用
        assertEquals(1, calls.get())
        procAlive = false   // 进程死了 → 下次 ensure 重新拉起
        assertEquals(2, gate.ensure("k") { calls.incrementAndGet() })
        assertEquals(2, calls.get())
    }

    @Test
    fun `factory 失败 null 不缓存 下次重试`() = runBlocking {
        val gate = EnsureGate<String, Int>(alive = { true })
        val calls = AtomicInteger()
        assertNull(gate.ensure("k") { calls.incrementAndGet(); null })
        assertNull(gate.peek("k"))
        assertEquals(7, gate.ensure("k") { calls.incrementAndGet(); 7 })
        assertEquals(2, calls.get())
        assertEquals(7, gate.peek("k"))
    }

    @Test
    fun `remove 摘除缓存值 后续 ensure 重造`() = runBlocking {
        val gate = EnsureGate<String, Int>(alive = { true })
        val calls = AtomicInteger()
        assertEquals(1, gate.ensure("k") { calls.incrementAndGet() })
        assertEquals(1, gate.remove("k"))
        assertNull(gate.peek("k"))
        assertEquals(2, gate.ensure("k") { calls.incrementAndGet() })
        assertEquals(2, calls.get())
    }

    @Test
    fun `不同 key 并发 ensure 互不阻塞（每 key 锁——慢冷启不堵别的服务）`() = runBlocking {
        val gate = EnsureGate<String, String>(alive = { true })
        val t0 = System.currentTimeMillis()
        (1..4).map { i ->
            async<String?>(Dispatchers.IO) {
                gate.ensure("svc-$i") {
                    Thread.sleep(150)   // 每个 key 都慢：全局锁时代会串成 600ms+
                    "rt-$i"
                }
            }
        }.awaitAll()
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("4 个不同 key 的慢 factory 应并发（耗时 $elapsed ms 应 < 450ms）", elapsed < 450)
    }
}
