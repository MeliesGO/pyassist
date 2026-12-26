package com.pyassist

import com.pyassist.trigger.schedule.ResidencyHeartbeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ResidencyHeartbeat 纯逻辑（重活闸/零对象冻结判定）用例。 */
class ResidencyHeartbeatTest {

    @Test
    fun `重活闸 充电时 embedding 与 agent 全开`() {
        val g = ResidencyHeartbeat.heavyGate(charging = true, batteryPct = 0)
        assertTrue(g.embedding)   // embedding 钉充电
        assertTrue(g.agent)       // 充电即放行 agent（不看电量）
    }

    @Test
    fun `重活闸 未充电 embedding 恒关 agent 看电量阈值`() {
        // 电量恰到阈值（含等号）→ agent 开
        val at = ResidencyHeartbeat.heavyGate(false, ResidencyHeartbeat.AGENT_MIN_BATTERY_PCT)
        assertFalse(at.embedding)
        assertTrue(at.agent)
        // 阈值下一格 → agent 关
        val below = ResidencyHeartbeat.heavyGate(false, ResidencyHeartbeat.AGENT_MIN_BATTERY_PCT - 1)
        assertFalse(below.embedding)
        assertFalse(below.agent)
        // 高电量未充电 → agent 开、embedding 仍关
        val high = ResidencyHeartbeat.heavyGate(false, 100)
        assertFalse(high.embedding)
        assertTrue(high.agent)
        // 零电量未充电 → 全关
        val dead = ResidencyHeartbeat.heavyGate(false, 0)
        assertFalse(dead.embedding)
        assertFalse(dead.agent)
    }

    @Test
    fun `零对象冻结 四族全无活才冻结`() {
        assertFalse(ResidencyHeartbeat.hasWork(false, 0, 0, false))   // 全无 → 冻结
    }

    @Test
    fun `零对象冻结 任一族有活即需心跳`() {
        assertTrue(ResidencyHeartbeat.hasWork(true, 0, 0, false))    // 时间线权限
        assertTrue(ResidencyHeartbeat.hasWork(false, 1, 0, false))   // 启用 watch
        assertTrue(ResidencyHeartbeat.hasWork(false, 0, 1, false))   // 启用 watchlist
        assertTrue(ResidencyHeartbeat.hasWork(false, 0, 0, true))    // 时光机开关
        assertTrue(ResidencyHeartbeat.hasWork(true, 3, 2, true))     // 全有
    }

    @Test
    fun `心跳预算与电量阈值常量钉死`() {
        assertEquals(20, ResidencyHeartbeat.AGENT_MIN_BATTERY_PCT)
        assertEquals(6 * 60 * 1000L, ResidencyHeartbeat.WATCHLIST_BUDGET_MS)
    }
}