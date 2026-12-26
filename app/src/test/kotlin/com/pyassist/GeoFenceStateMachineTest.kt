package com.pyassist

import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.geofence.GeoFenceStateMachine
import com.pyassist.trigger.geofence.GeoFenceStateMachine.Position
import com.pyassist.trigger.geofence.GeoFenceStateMachine.Sample
import com.pyassist.trigger.geofence.GeoFenceStateMachine.Spec
import com.pyassist.trigger.geofence.GeoFenceStateMachine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * GeoFenceStateMachine 纯函数用例：首采样静默落位 / enter / exit / transition 过滤 /
 * dwell 停留确认（含挂起作废）/ 滞回死区边界抖动抑制 / config 序列化往返。
 */
class GeoFenceStateMachineTest {

    private val spec = Spec(radiusM = 100.0, transition = "both", dwellSec = 0)

    private fun sample(distM: Float, acc: Float = 10f, ts: Long = 1000L) =
        Sample(distanceMeters = distM, accuracyMeters = acc, timestampMs = ts)

    @Test
    fun `首采样静默落位不触发`() {
        // 建围栏时已在栏内/栏外都不补触发
        val inside = GeoFenceStateMachine.eval(State(), spec, sample(50f))
        assertEquals(Position.INSIDE, inside.state.position)
        assertNull(inside.transition)
        val outside = GeoFenceStateMachine.eval(State(), spec, sample(500f))
        assertEquals(Position.OUTSIDE, outside.state.position)
        assertNull(outside.transition)
    }

    @Test
    fun `进入触发enter_离开触发exit`() {
        var s = State(Position.OUTSIDE)
        val enter = GeoFenceStateMachine.eval(s, spec, sample(80f))
        assertEquals("enter", enter.transition)
        assertEquals(Position.INSIDE, enter.state.position)
        s = enter.state
        val exit = GeoFenceStateMachine.eval(s, spec, sample(500f))
        assertEquals("exit", exit.transition)
        assertEquals(Position.OUTSIDE, exit.state.position)
    }

    @Test
    fun `transition过滤_状态迁移但不触发`() {
        // 只关注 enter：exit 静默迁移，之后的 enter 仍正常触发（不重复）
        val enterOnly = spec.copy(transition = "enter")
        val exit = GeoFenceStateMachine.eval(State(Position.INSIDE), enterOnly, sample(500f))
        assertNull(exit.transition)
        assertEquals(Position.OUTSIDE, exit.state.position)
        val enter = GeoFenceStateMachine.eval(exit.state, enterOnly, sample(50f))
        assertEquals("enter", enter.transition)
        // exit 同理
        val exitOnly = spec.copy(transition = "exit")
        val r = GeoFenceStateMachine.eval(State(Position.OUTSIDE), exitOnly, sample(50f))
        assertNull(r.transition)
        assertEquals(Position.INSIDE, r.state.position)
    }

    @Test
    fun `半径边界值算inside`() {
        val r = GeoFenceStateMachine.eval(State(Position.OUTSIDE), spec, sample(100f))
        assertEquals("enter", r.transition)
    }

    @Test
    fun `dwell停留确认_到点才触发`() {
        val dwellSpec = spec.copy(dwellSec = 60)
        var s = State(Position.OUTSIDE)
        // 首次进入采样：开始挂起，不触发
        val t0 = GeoFenceStateMachine.eval(s, dwellSpec, sample(50f, ts = 10_000L))
        assertNull(t0.transition)
        assertEquals(Position.OUTSIDE, t0.state.position)  // 确认态不变
        assertEquals(10_000L, t0.state.pendingSinceMs)
        // dwell 未到（30s 后）：仍不触发
        val t1 = GeoFenceStateMachine.eval(t0.state, dwellSpec, sample(50f, ts = 40_000L))
        assertNull(t1.transition)
        assertEquals(10_000L, t1.state.pendingSinceMs)
        // dwell 到点（70s 后）：触发 enter
        val t2 = GeoFenceStateMachine.eval(t1.state, dwellSpec, sample(50f, ts = 70_001L))
        assertEquals("enter", t2.transition)
        assertEquals(Position.INSIDE, t2.state.position)
        assertEquals(0L, t2.state.pendingSinceMs)
    }

    @Test
    fun `dwell挂起期间回到原态_挂起作废重新计时`() {
        val dwellSpec = spec.copy(dwellSec = 60)
        var s = State(Position.OUTSIDE)
        val t0 = GeoFenceStateMachine.eval(s, dwellSpec, sample(50f, ts = 10_000L))
        // 挂起期间又出栏：挂起作废
        val t1 = GeoFenceStateMachine.eval(t0.state, dwellSpec, sample(500f, ts = 30_000L))
        assertNull(t1.transition)
        assertEquals(0L, t1.state.pendingSinceMs)
        // 再进栏：重新计时，旧挂起时间不能沿用
        val t2 = GeoFenceStateMachine.eval(t1.state, dwellSpec, sample(50f, ts = 80_000L))
        assertNull(t2.transition)
        assertEquals(80_000L, t2.state.pendingSinceMs)
    }

    @Test
    fun `滞回死区_边界抖动不反复触发`() {
        // 栏内状态下，距离在 radius..radius+max(精度,20m) 死区内波动不迁移
        var s = State(Position.INSIDE)
        // 精度 10m → 死区 20m：105m/119m 都维持
        var r = GeoFenceStateMachine.eval(s, spec, sample(105f, acc = 10f))
        assertNull(r.transition)
        assertEquals(Position.INSIDE, r.state.position)
        r = GeoFenceStateMachine.eval(r.state, spec, sample(119f, acc = 10f))
        assertNull(r.transition)
        assertEquals(Position.INSIDE, r.state.position)
        // 来回穿越半径边界（95↔110）全程零触发
        repeat(10) { i ->
            r = GeoFenceStateMachine.eval(r.state, spec, sample(if (i % 2 == 0) 95f else 110f, acc = 10f))
            assertNull(r.transition)
        }
        assertEquals(Position.INSIDE, r.state.position)
        // 超出死区（>120m）才 exit
        r = GeoFenceStateMachine.eval(r.state, spec, sample(121f, acc = 10f))
        assertEquals("exit", r.transition)
    }

    @Test
    fun `死区宽度跟随定位精度`() {
        // 精度差（100m）时死区放宽到 100m：栏内 150m 不迁移，201m 才 exit
        var s = State(Position.INSIDE)
        var r = GeoFenceStateMachine.eval(s, spec, sample(150f, acc = 100f))
        assertNull(r.transition)
        r = GeoFenceStateMachine.eval(r.state, spec, sample(201f, acc = 100f))
        assertEquals("exit", r.transition)
    }

    @Test
    fun `geofence事件config序列化往返与旧格式兼容`() {
        val json = EventConfig(
            event = EventConfig.GEOFENCE,
            lat = 31.230416, lng = 121.473701,
            radiusM = 500, transition = "enter", dwellSec = 120
        ).toJson()
        val parsed = EventConfig.parse(json)
        assertEquals(EventConfig.GEOFENCE, parsed?.event)
        assertEquals(31.230416, parsed!!.lat, 1e-6)
        assertEquals(121.473701, parsed.lng, 1e-6)
        assertEquals(500, parsed.radiusM)
        assertEquals("enter", parsed.transition)
        assertEquals(120, parsed.dwellSec)
        // 旧 configJson（无围栏字段）解析不破坏，缺省值安全
        val legacy = EventConfig.parse("""{"event":"geofence","lat":1.5,"lng":2.5}""")
        assertEquals(0, legacy?.radiusM)
        assertEquals("both", legacy?.transition)
        assertEquals(0, legacy?.dwellSec)
        // 既有事件不受新字段影响
        val power = EventConfig.parse("""{"event":"power_connected"}""")
        assertEquals(0.0, power!!.lat, 1e-9)
    }

    @Test
    fun `geofence事件已登记分类与标签`() {
        assertEquals("地理围栏", EventConfig.labelOf(EventConfig.GEOFENCE))
        val categories = EventConfig.CATEGORIES.toMap()
        assertEquals(listOf(EventConfig.GEOFENCE), categories["位置"])
    }
}
