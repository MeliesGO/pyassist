package com.pyassist

import com.pyassist.data.QuotaDecision
import com.pyassist.data.SpaceQuota
import com.pyassist.data.VectorDbQuota
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 向量库空间配额决策单测（VectorDbQuota 纯 JVM 逻辑）。 */
class VectorDbQuotaTest {

    @Test
    fun `未满配额放行`() {
        val q = SpaceQuota(maxEntries = 500)
        assertEquals(QuotaDecision.Accept, VectorDbQuota.decide(0, q))
        assertEquals(QuotaDecision.Accept, VectorDbQuota.decide(499, q))
    }

    @Test
    fun `reject 策略超限拒写`() {
        val q = SpaceQuota(maxEntries = 100, policy = SpaceQuota.POLICY_REJECT)
        assertEquals(QuotaDecision.Reject, VectorDbQuota.decide(100, q))
        assertEquals(QuotaDecision.Reject, VectorDbQuota.decide(150, q))
    }

    @Test
    fun `evict 策略按超出量淘汰`() {
        val q = SpaceQuota(maxEntries = 100, policy = SpaceQuota.POLICY_EVICT_LRU)
        assertEquals(QuotaDecision.Evict(1), VectorDbQuota.decide(100, q))
        assertEquals(QuotaDecision.Evict(5), VectorDbQuota.decide(104, q))
    }

    @Test
    fun `淘汰候选按 hits 少优先再按最旧`() {
        val entries = listOf(
            Triple("a", 5L, 100L),   // hits 多 → 留
            Triple("b", 0L, 200L),   // hits 少但新 → 次出
            Triple("c", 0L, 50L),    // hits 少且最旧 → 先出
            Triple("d", 2L, 10L)
        )
        assertEquals(listOf("c", "b"), VectorDbQuota.evictCandidates(entries, 2))
    }

    @Test
    fun `space 白名单拦截 filter 注入`() {
        assertTrue(VectorDbQuota.isValidSpace("agent"))
        assertTrue(VectorDbQuota.isValidSpace("script:42"))
        assertTrue(VectorDbQuota.isValidSpace("shared:我的空间"))
        assertFalse(VectorDbQuota.isValidSpace("a\" OR 1=1"))
        assertFalse(VectorDbQuota.isValidSpace("x y"))
        assertFalse(VectorDbQuota.isValidSpace(""))
        assertFalse(VectorDbQuota.isValidSpace("a".repeat(65)))
    }

    @Test
    fun `webappSpace 消毒映射——产物必过白名单`() {
        // 干净 appId 原样保留
        assertEquals("webapp:3D天气示例", VectorDbQuota.webappSpace("3D天气示例"))
        // 目录名常见字符（空格/括号/斜杠）折叠为 _
        assertEquals("webapp:冒烟应用_2_", VectorDbQuota.webappSpace("冒烟应用(2)"))
        assertEquals("webapp:a_b_c", VectorDbQuota.webappSpace("a b/c"))
        // 全非法字符逐字折叠（"()"→"__"）；空 appId 兜底 "_"；任意输入产物都合法（防 filter 注入的面不变）
        assertEquals("webapp:__", VectorDbQuota.webappSpace("()"))
        assertEquals("webapp:_", VectorDbQuota.webappSpace(""))
        listOf("x y", "a\"b", "带 空格 的 名字", "z".repeat(100), "..\\evil").forEach {
            assertTrue("产物必须过白名单：$it", VectorDbQuota.isValidSpace(VectorDbQuota.webappSpace(it)))
            assertTrue(VectorDbQuota.webappSpace(it).length <= 64)
        }
        // 确定性：同 appId 永远同空间
        assertEquals(VectorDbQuota.webappSpace("天气(2)"), VectorDbQuota.webappSpace("天气(2)"))
    }

    @Test
    fun `quota JSON 往返与默认值`() {
        val q = SpaceQuota(300, SpaceQuota.POLICY_REJECT)
        val back = SpaceQuota.fromJson(q.toJson())
        assertEquals(300, back.maxEntries)
        assertEquals(SpaceQuota.POLICY_REJECT, back.policy)
        // 非法/缺省回落默认
        assertEquals(SpaceQuota.DEFAULT_MAX_ENTRIES, SpaceQuota.fromJson(null).maxEntries)
        assertEquals(SpaceQuota.POLICY_EVICT_LRU, SpaceQuota.fromJson(null).policy)
    }
}
