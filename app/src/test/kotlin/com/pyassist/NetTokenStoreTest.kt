package com.pyassist

import com.pyassist.data.NetTokenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网口分权多 token（data/NetTokenStore.kt）纯逻辑单测：
 * 校验顺序（本口优先、旧共用兜底、皆空拒绝 fail-closed）/ 首启迁移计划（不覆盖已有键）/ token 生成形态 / 绑定地址解析。
 */
class NetTokenStoreTest {

    // ─── accept：校验顺序 ───

    @Test
    fun `本口 token 优先命中`() {
        assertTrue(NetTokenStore.accept("port-tok", "port-tok", "legacy-tok"))
        // 本口命中不看兜底；兜底不同值也不影响
        assertTrue(NetTokenStore.accept("port-tok", "port-tok", ""))
    }

    @Test
    fun `本口落空再试旧共用 token（存量客户端不断连）`() {
        assertTrue(NetTokenStore.accept("legacy-tok", "port-tok", "legacy-tok"))
        // 本口为空、只有旧共用时，旧共用照常工作（迁移前/被清除形态）
        assertTrue(NetTokenStore.accept("legacy-tok", "", "legacy-tok"))
    }

    @Test
    fun `错 token 与未提供一律拒绝`() {
        assertFalse(NetTokenStore.accept("wrong", "port-tok", "legacy-tok"))
        assertFalse(NetTokenStore.accept(null, "port-tok", "legacy-tok"))
        assertFalse(NetTokenStore.accept("", "port-tok", "legacy-tok"))
        // 空串不能撞开「本口空 + 兜底非空」的形态
        assertFalse(NetTokenStore.accept("", "", "legacy-tok"))
    }

    @Test
    fun `本口与旧共用皆空 = 拒绝访问（fail-closed）`() {
        assertFalse(NetTokenStore.accept(null, "", ""))
        assertFalse(NetTokenStore.accept("anything", "", ""))
        assertFalse(NetTokenStore.accept("", "", ""))
    }

    // ─── migrationPlan：首启迁移 ───

    @Test
    fun `迁移把旧共用 token 复制到全部未初始化键位`() {
        val plan = NetTokenStore.migrationPlan("legacy-tok", emptyMap())
        assertEquals(NetTokenStore.NetPort.entries.size, plan.size)
        NetTokenStore.NetPort.entries.forEach { assertEquals("legacy-tok", plan[it]) }
    }

    @Test
    fun `迁移不覆盖已存在的键（含已轮换值与空串）`() {
        val existing = mapOf(
            NetTokenStore.NetPort.HTTP_TRIGGER to "rotated-tok",
            NetTokenStore.NetPort.WEBIDE to "" // 明确清除过也是已初始化，不覆盖
        )
        val plan = NetTokenStore.migrationPlan("legacy-tok", existing)
        assertEquals(mapOf(NetTokenStore.NetPort.MCP to "legacy-tok"), plan)
    }

    @Test
    fun `迁移幂等：全部已初始化时计划为空`() {
        val existing = NetTokenStore.NetPort.entries.associateWith { "tok-${it.key}" }
        assertTrue(NetTokenStore.migrationPlan("legacy-tok", existing).isEmpty())
    }

    // ─── generateToken / parseBind ───

    @Test
    fun `token 生成形态（32 位十六进制 且 两次不同）`() {
        val a = NetTokenStore.generateToken()
        val b = NetTokenStore.generateToken()
        assertTrue(a.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals(a, b)
    }

    @Test
    fun `绑定地址解析（缺省与非法回落仅本机）`() {
        assertEquals(NetTokenStore.BindAddr.LOOPBACK, NetTokenStore.parseBind("127.0.0.1"))
        assertEquals(NetTokenStore.BindAddr.LAN, NetTokenStore.parseBind("0.0.0.0"))
        assertEquals(NetTokenStore.BindAddr.LOOPBACK, NetTokenStore.parseBind(null))
        assertEquals(NetTokenStore.BindAddr.LOOPBACK, NetTokenStore.parseBind("garbage"))
    }
}
