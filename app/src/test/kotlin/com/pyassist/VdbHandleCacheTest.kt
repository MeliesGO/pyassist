package com.pyassist

import com.pyassist.engine.zvec.VdbHandleCache
import com.pyassist.engine.zvec.ZvecEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * VdbHandleCache（P1 句柄进程级缓存 + 2026-09-14 空闲释放/锁退避）纯 JVM 用例：
 * 构造注入假 opener/dirKey/clock，autoSweep=false 不起后台线程；
 * 假句柄不调 native 方法即安全（close 的 UnsatisfiedLinkError 被缓存层吞掉）。
 */
class VdbHandleCacheTest {

    private var nextHandle = 0L

    /** 假 opener：记录 (dir, dim) 开库序列，返回纯 Java 构造的 Collection（不碰 native）。 */
    private fun fakeOpener(opens: MutableList<Pair<String, Int>>): (String, Int) -> ZvecEngine.Collection =
        { dir, dim ->
            opens += dir to dim
            ZvecEngine.Collection(++nextHandle, dim)
        }

    private fun newCache(
        opens: MutableList<Pair<String, Int>>,
        fingerprint: () -> Any? = { "fp" },
        clock: () -> Long = { 0L },
        lockAttempts: Int = 40,
        lockRetryMs: Long = 0L,      // 单测不真睡
        idleReleaseMs: Long = 15_000L
    ) = VdbHandleCache(
        opener = fakeOpener(opens), dirKey = { fingerprint() }, clock = clock,
        idleReleaseMs = idleReleaseMs, lockAttempts = lockAttempts, lockRetryMs = lockRetryMs,
        autoSweep = false
    )

    @Test
    fun `同路径复用不重复 open`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        assertEquals("first", cache.withHandle("/a", 256) { "first" })
        assertEquals("second", cache.withHandle("/a", 256) { "second" })
        assertEquals(listOf("/a" to 256), opens)
        assertEquals(1, cache.size)
    }

    @Test
    fun `lock 错误失效后重开成功（保留重试节奏）`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        var calls = 0
        val r = cache.withHandle("/a", 256) {
            calls++
            if (calls == 1) throw RuntimeException("database is locked")
            "ok"
        }
        assertEquals("ok", r)
        assertEquals(2, calls)          // 失败 1 次 + 重试成功
        assertEquals(2, opens.size)     // 失效后重开
    }

    @Test
    fun `lock 错误持续到预算封顶则上抛`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens, lockAttempts = 5)
        var calls = 0
        try {
            cache.withHandle("/a", 256) {
                calls++
                throw RuntimeException("lock timeout")
            }
            fail("应上抛")
        } catch (e: RuntimeException) {
            assertTrue(e.message.orEmpty().contains("lock"))
        }
        assertEquals(5, calls)          // 注入预算 5 次封顶
        assertEquals(5, opens.size)
    }

    @Test
    fun `非 lock 错误失效后只重试一次再失败上抛`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        var calls = 0
        try {
            cache.withHandle("/a", 256) {
                calls++
                throw IOException("io boom")
            }
            fail("应上抛")
        } catch (e: IOException) {
            // 预期
        }
        assertEquals(2, calls)          // 原试 + 重试一次，不再多试
        assertEquals(2, opens.size)
    }

    @Test
    fun `dim 不一致失效重开（correctSemDims 配置纠正场景）`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        cache.withHandle("/a", 256) {}
        cache.withHandle("/a", 1024) {}   // 同路径换维度 = 配置被纠正过
        assertEquals(listOf("/a" to 256, "/a" to 1024), opens)
    }

    @Test
    fun `目录指纹变更失效重开（整删重建陈旧自愈）`() {
        val opens = mutableListOf<Pair<String, Int>>()
        var fp = "v1"
        val cache = newCache(opens, fingerprint = { fp })
        cache.withHandle("/a", 256) {}
        fp = "v2"                          // rmtree+重建后 inode 变化
        cache.withHandle("/a", 256) {}
        assertEquals(2, opens.size)
    }

    @Test
    fun `invalidateAll 后下次重开`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        cache.withHandle("/a", 256) {}
        cache.invalidateAll()
        assertEquals(0, cache.size)
        cache.withHandle("/a", 256) {}
        assertEquals(2, opens.size)
    }

    @Test
    fun `invalidate 单库只影响该库`() {
        val opens = mutableListOf<Pair<String, Int>>()
        val cache = newCache(opens)
        cache.withHandle("/a", 256) {}
        cache.withHandle("/b", 256) {}
        cache.invalidate("/a")
        cache.withHandle("/a", 256) {}    // 重开
        cache.withHandle("/b", 256) {}    // 复用
        assertEquals(3, opens.size)
        assertEquals(2, opens.count { it.first == "/a" })
        assertEquals(1, opens.count { it.first == "/b" })
    }

    // ─── 2026-09-14：空闲自动释放（多进程写锁互让，主进程永久持锁事故的修复） ───

    @Test
    fun `空闲超过阈值后下次取用重开（释放跨进程写锁）`() {
        val opens = mutableListOf<Pair<String, Int>>()
        var now = 1_000L
        val cache = newCache(opens, clock = { now })
        cache.withHandle("/a", 256) {}
        now += 15_000L                     // 越过 idleReleaseMs
        cache.withHandle("/a", 256) {}     // withHandle 入口顺带清扫 → 重开
        assertEquals(2, opens.size)
    }

    @Test
    fun `空闲未超阈值仍复用`() {
        val opens = mutableListOf<Pair<String, Int>>()
        var now = 1_000L
        val cache = newCache(opens, clock = { now })
        cache.withHandle("/a", 256) {}
        now += 14_999L                     // 未越阈值
        cache.withHandle("/a", 256) {}
        assertEquals(1, opens.size)
    }

    @Test
    fun `sweepIdle 主动清扫只清空闲项`() {
        val opens = mutableListOf<Pair<String, Int>>()
        var now = 1_000L
        val cache = newCache(opens, clock = { now })
        cache.withHandle("/a", 256) {}
        now += 100L
        cache.withHandle("/b", 256) {}     // b 在 now=1100 使用
        now = 1_000L + 15_000L             // a 空闲 15s+，b 空闲 14.9s
        cache.sweepIdle()
        assertEquals(1, cache.size)        // 只剩 b
        cache.withHandle("/a", 256) {}     // a 重开
        cache.withHandle("/b", 256) {}     // b 复用
        assertEquals(3, opens.size)
        assertEquals(2, opens.count { it.first == "/a" })
    }

    @Test
    fun `使用中不被清扫（取用刷新 lastUsedAt）`() {
        val opens = mutableListOf<Pair<String, Int>>()
        var now = 1_000L
        val cache = newCache(opens, clock = { now })
        cache.withHandle("/a", 256) {}
        now += 10_000L
        cache.withHandle("/a", 256) {}     // 复用并刷新 lastUsedAt=11000
        now += 10_000L                     // 距上次使用仅 10s < 15s
        cache.sweepIdle()
        assertEquals(1, cache.size)        // 未被清扫
        cache.withHandle("/a", 256) {}
        assertEquals(1, opens.size)        // 仍复用
    }
}
