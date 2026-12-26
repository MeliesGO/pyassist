package com.pyassist

import com.pyassist.trigger.watch.WatchAction
import com.pyassist.trigger.watch.WatchConfig
import com.pyassist.trigger.watch.WatchCore
import com.pyassist.trigger.watch.WatchPolicy
import com.pyassist.trigger.watch.WatchPredicate
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WatchCore 纯逻辑（配置归一化/谓词/三语义状态机/冷却配额闸/模板展开）用例，契约见 docs/Watch运行时原语方案.md §3。 */
class WatchCoreTest {

    private val now = 1_700_000_000_000L
    private val today = "2026-10-05"
    private val fresh = WatchCore.MachineState(
        edgeState = false, firstTrueAt = 0, firedEpisode = false,
        lastFiredAt = 0, fireCount = 0, fireCountDate = "",
    )

    // ---- 资源 URI ----

    @Test
    fun `资源URI 解析与非法形态`() {
        assertEquals("device" to "battery", WatchCore.parseResource("device://battery"))
        assertEquals("dspace" to "notify", WatchCore.parseResource(" dspace://notify "))
        assertNull(WatchCore.parseResource("device://"))
        assertNull(WatchCore.parseResource("no-scheme"))
        assertNull(WatchCore.parseResource("Device://battery")) // kind 词表小写
    }

    // ---- 配置归一化 ----

    @Test
    fun `配置解析 合法配置与默认值`() {
        val json = """{"semantic":"remains","remainMinutes":10,
            "conditions":[{"key":"type","op":"eq","value":"wifi"}],
            "action":{"type":"notify","message":"网络变了"},"policy":{"cooldownMinutes":30}}"""
        val (cfg, err) = WatchCore.parseConfig(json)
        assertNull(err)
        cfg!!
        assertEquals(WatchCore.SEM_REMAINS, cfg.semantic)
        assertEquals(1, cfg.conditions.size)
        assertEquals("notify", cfg.action.type)
        assertEquals(30, cfg.policy.cooldownMinutes)
        assertEquals(5, cfg.policy.maxPerDay) // 默认
        assertFalse(cfg.policy.silent)
    }

    @Test
    fun `配置解析 整条拒绝的非法形态`() {
        assertNull(WatchCore.parseConfig("{不是json").first)
        assertNull(WatchCore.parseConfig("""{"semantic":"when"}""").first)                       // 未知语义
        assertNull(WatchCore.parseConfig("""{"semantic":"remains"}""").first)                    // remains 缺时长
        assertNull(WatchCore.parseConfig("""{"semantic":"remains","remainMinutes":1441}""").first)
        assertNull(WatchCore.parseConfig(
            """{"conditions":[{"key":"a","op":"like","value":1}]}""").first)                     // 未知 op
        assertNull(WatchCore.parseConfig(
            """{"conditions":[{"op":"eq","value":1}]}""").first)                                 // 缺 key
        assertNull(WatchCore.parseConfig(
            """{"conditions":[{"key":"a","op":"eq"}]}""").first)                                 // 缺 value
        assertNull(WatchCore.parseConfig("""{"action":{"type":"email"}}""").first)               // 未知动作
        assertNull(WatchCore.parseConfig("""{"action":{"type":"notify"}}""").first)              // notify 缺 message
        assertNull(WatchCore.parseConfig("""{"action":{"type":"script"}}""").first)              // script 缺 scriptId
        assertNull(WatchCore.parseConfig("""{"action":{"type":"workflow","workflowId":-1}}""").first)
        assertNull(WatchCore.parseConfig("""{"policy":{"cooldownMinutes":-5}}""").first)
        assertNull(WatchCore.parseConfig("""{"semantic_query":"${"长".repeat(501)}"}""").first) // 语义问题过长
        // exists 允许缺 value
        assertNull(WatchCore.parseConfig(
            """{"conditions":[{"key":"title","op":"exists"}],"action":{"type":"notify","message":"m"}}"""
        ).second)
    }

    // ---- 谓词评估 ----

    private fun p(key: String, op: String, value: String? = null) =
        WatchPredicate(key, op, value?.let { JsonPrimitive(it) })

    @Test
    fun `谓词 数值与字符串双轨比较`() {
        val snap = mapOf("level" to "45", "type" to "wifi", "title" to "发票 PDF")
        assertTrue(p("level", "eq", "45").eval(snap))
        assertTrue(p("level", "eq", "45.0").eval(snap))          // 数值等值跨形态
        assertFalse(p("level", "eq", "45.0").eval(mapOf("level" to "w45")))
        assertTrue(p("level", "ne", "20").eval(snap))
        assertTrue(p("level", "lt", "50").eval(snap))
        assertTrue(p("level", "lte", "45").eval(snap))
        assertTrue(p("level", "gt", "44.5").eval(snap))
        assertTrue(p("level", "gte", "45").eval(snap))
        assertFalse(p("type", "gt", "wifi").eval(snap))          // 非数值走不了大小比较
        assertTrue(p("title", "contains", "PDF").eval(snap))
        assertTrue(p("title", "exists").eval(snap))
        assertFalse(p("missing", "exists").eval(snap))
        assertFalse(p("missing", "eq", "1").eval(snap))          // 键缺失一律 false
        assertFalse(p("type", "eq", "WIFI").eval(snap))          // 字符串精确比较区分大小写
        assertTrue(p("ok", "eq", "true").eval(mapOf("ok" to "true")))
    }

    @Test
    fun `谓词 AND 与首败摘要`() {
        val snap = mapOf("level" to "45", "charging" to "false")
        val conds = listOf(p("charging", "eq", "true"), p("level", "lt", "20"))
        val (ok, why) = WatchCore.evalPredicates(conds, snap)
        assertFalse(ok)
        assertTrue(why.contains("charging"))
        assertTrue(WatchCore.evalPredicates(emptyList(), snap).first) // 空条件=真
    }

    // ---- becomes 语义 ----

    private val batteryCfg = WatchConfig(
        semantic = WatchCore.SEM_BECOMES,
        conditions = listOf(WatchPredicate("level", "lt", JsonPrimitive(20))),
        action = WatchAction(type = "notify", message = "电量 {level}%"),
    )

    @Test
    fun `becomes 只在上升沿触发`() {
        val low = mapOf("level" to "15")
        val ok = mapOf("level" to "80")
        var d = WatchCore.evaluate(batteryCfg, low, emptyMap(), fresh, now, today)
        assertTrue(d.fire)
        assertEquals(1, d.fireCountDelta)
        // 沿已消耗：条件持续成立不重复触发
        d = WatchCore.evaluate(batteryCfg, low, low, fresh.copy(edgeState = true), now, today)
        assertFalse(d.fire)
        // 回落复位后再次跨越才再触发
        d = WatchCore.evaluate(batteryCfg, low, ok, fresh.copy(edgeState = false), now, today)
        assertTrue(d.fire)
        // 条件未满足给人类可读原因
        d = WatchCore.evaluate(batteryCfg, ok, low, fresh, now, today)
        assertFalse(d.fire)
        assertTrue(d.reason.contains("level"))
    }

    @Test
    fun `becomes 沿被冷却消耗不补发`() {
        val low = mapOf("level" to "15")
        // 冷却期内首次跨越：不 fire，但边沿照常推进
        val d1 = WatchCore.evaluate(
            batteryCfg, low, emptyMap(), fresh.copy(lastFiredAt = now - 60_000L), now, today
        )
        assertFalse(d1.fire)
        assertTrue(d1.edgeState)
        assertTrue(d1.reason.contains("冷却"))
        // 冷却过后条件仍成立：边沿已 true，不再触发
        val d2 = WatchCore.evaluate(
            batteryCfg, low, low, fresh.copy(edgeState = true, lastFiredAt = now - 60_000L),
            now + 3600_000L, today
        )
        assertFalse(d2.fire)
    }

    // ---- remains 语义 ----

    private val remainsCfg = WatchConfig(
        semantic = WatchCore.SEM_REMAINS,
        remainMinutes = 10,
        conditions = listOf(WatchPredicate("level", "lt", JsonPrimitive(20))),
        action = WatchAction(type = "notify", message = "电量持续偏低"),
    )

    @Test
    fun `remains 持续达时长才触发且每周期一次`() {
        val low = mapOf("level" to "15")
        // 首次观察到成立：记起点，不触发
        var d = WatchCore.evaluate(remainsCfg, low, emptyMap(), fresh, now, today)
        assertFalse(d.fire)
        assertEquals(now, d.firstTrueAt)
        // 9 分钟：未达时长
        d = WatchCore.evaluate(remainsCfg, low, low, fresh.copy(edgeState = true, firstTrueAt = now), now + 9 * 60_000L, today)
        assertFalse(d.fire)
        // 10 分钟整：触发
        d = WatchCore.evaluate(remainsCfg, low, low, fresh.copy(edgeState = true, firstTrueAt = now), now + 10 * 60_000L, today)
        assertTrue(d.fire)
        // 已触发过：同周期不重复
        d = WatchCore.evaluate(remainsCfg, low, low,
            fresh.copy(edgeState = true, firstTrueAt = now, firedEpisode = true), now + 20 * 60_000L, today)
        assertFalse(d.fire)
        // 回落清零重来
        val ok = mapOf("level" to "80")
        d = WatchCore.evaluate(remainsCfg, ok, low, fresh.copy(edgeState = true, firstTrueAt = now, firedEpisode = true), now + 21 * 60_000L, today)
        assertFalse(d.fire)
        assertEquals(0, d.firstTrueAt)
        assertFalse(d.firedEpisode)
    }

    @Test
    fun `remains 冷却拦截不消耗成立周期`() {
        val low = mapOf("level" to "15")
        // 达时长但正处冷却：不触发且 firedEpisode 不置位（冷却过后仍成立则补发）
        val d1 = WatchCore.evaluate(
            remainsCfg, low, low,
            fresh.copy(edgeState = true, firstTrueAt = now - 10 * 60_000L, lastFiredAt = now - 60_000L),
            now, today
        )
        assertFalse(d1.fire)
        assertFalse(d1.firedEpisode)
        // 冷却过后仍成立：补发
        val d2 = WatchCore.evaluate(
            remainsCfg, low, low,
            fresh.copy(edgeState = true, firstTrueAt = now - 10 * 60_000L, lastFiredAt = now - 60_000L),
            now + 3600_000L, today
        )
        assertTrue(d2.fire)
    }

    // ---- changes 语义 ----

    private val changesCfg = WatchConfig(
        semantic = WatchCore.SEM_CHANGES,
        conditions = listOf(WatchPredicate("type", "exists")),
        action = WatchAction(type = "notify", message = "网络类型变了：{type}"),
    )

    @Test
    fun `changes 只看条件键且首观察不触发`() {
        // 首次观察（无上次快照）：不触发
        var d = WatchCore.evaluate(changesCfg, mapOf("type" to "wifi"), emptyMap(), fresh, now, today)
        assertFalse(d.fire)
        // 条件键变化：触发
        d = WatchCore.evaluate(changesCfg, mapOf("type" to "cellular"), mapOf("type" to "wifi"), fresh, now, today)
        assertTrue(d.fire)
        assertTrue(d.reason.contains("type"))
        // 无条件：任意键变化都触发（但 ts 除外——dspace/notify 快照自带 ts，每轮必变，
        // 不排除会让 changes 退化成"每轮必发"）
        val anyKey = changesCfg.copy(conditions = emptyList())
        d = WatchCore.evaluate(anyKey, mapOf("level" to "2"), mapOf("level" to "1"), fresh, now, today)
        assertTrue(d.fire)
        d = WatchCore.evaluate(anyKey, mapOf("ts" to "2"), mapOf("ts" to "1"), fresh, now, today)
        assertFalse(d.fire)
    }

    // ---- 冷却与当日配额 ----

    @Test
    fun `当日配额与跨日重置`() {
        val cfg = batteryCfg.copy(policy = WatchPolicy(cooldownMinutes = 0, maxPerDay = 2))
        val low = mapOf("level" to "15")
        // 两次命中后配额用尽（沿需要回落再跨越，用变化语义等价验证配额本身）
        val s1 = WatchCore.evaluate(batteryCfg, low, emptyMap(), fresh, now, today)
        assertEquals(1, s1.fireCountDelta)
        val s2 = WatchCore.evaluate(cfg, low, emptyMap(), fresh.copy(edgeState = false), now, today)
        assertEquals(1, s2.fireCountDelta)
        val blocked = WatchCore.evaluate(
            cfg.copy(semantic = WatchCore.SEM_CHANGES, conditions = emptyList()),
            mapOf("level" to "16"), mapOf("level" to "15"),
            fresh.copy(fireCount = 2, fireCountDate = today), now, today
        )
        assertFalse(blocked.fire)
        assertTrue(blocked.reason.contains("配额"))
        // 跨日重置
        val nextDay = WatchCore.evaluate(
            cfg.copy(semantic = WatchCore.SEM_CHANGES, conditions = emptyList()),
            mapOf("level" to "16"), mapOf("level" to "15"),
            fresh.copy(fireCount = 2, fireCountDate = "2026-10-04"), now, today
        )
        assertTrue(nextDay.fire)
        assertEquals(1, nextDay.fireCountDelta) // 新的一天从 0 计
    }

    // ---- 事件观察匹配 ----

    @Test
    fun `eventMatches 通知通配与精确`() {
        assertTrue(WatchCore.eventMatches("notify://all", "notify", "com.tencent.mm"))
        assertTrue(WatchCore.eventMatches("notify://com.tencent.mm", "notify", "com.tencent.mm"))
        assertFalse(WatchCore.eventMatches("notify://com.tencent.mm", "notify", "com.instagram.android"))
        assertFalse(WatchCore.eventMatches("notify://com.tencent.mm", "file", "ws/Downloads"))
        assertFalse(WatchCore.eventMatches("device://battery", "notify", "com.tencent.mm")) // 无事件通路
        assertFalse(WatchCore.eventMatches("坏 URI", "notify", "com.tencent.mm"))
    }

    @Test
    fun `eventMatches 文件目录与子树`() {
        assertTrue(WatchCore.eventMatches("file://ws/Downloads", "file", "ws/Downloads"))
        assertTrue(WatchCore.eventMatches("file://ws/", "file", "ws/Downloads/a.pdf"))   // 子树（递归预留）
        assertFalse(WatchCore.eventMatches("file://ws/Downloads", "file", "ws/Documents/a.pdf"))
        assertFalse(WatchCore.eventMatches("file://ws/Downloads", "notify", "com.tencent.mm"))
        // 前缀撞车不算子树：ws/Down 不匹配 ws/Downloads 事件
        assertFalse(WatchCore.eventMatches("file://ws/Down", "file", "ws/Downloads/a.pdf"))
        // 绝对路径形态（系统下载目录观察）
        assertTrue(WatchCore.eventMatches("file:///sdcard/Download", "file", "/sdcard/Download"))
        assertFalse(WatchCore.eventMatches("file:///sdcard/Download", "file", "/sdcard/Movies"))
    }

    // ---- 引擎预计算条件入口（语义条件/web 巡查共用） ----

    @Test
    fun `evaluateWithCond 与 evaluate 同形`() {
        val low = mapOf("level" to "15")
        // 谓词通过 + 语义通过 == evaluate 的结果
        val viaEvaluate = WatchCore.evaluate(batteryCfg, low, emptyMap(), fresh, now, today)
        val viaCond = WatchCore.evaluateWithCond(batteryCfg, true, "", low, emptyMap(), fresh, now, today)
        assertEquals(viaEvaluate, viaCond)
        // 语义判定未通过：条件视为未满足，becomes 沿不推进
        val denied = WatchCore.evaluateWithCond(batteryCfg, false, "语义判定未通过", low, emptyMap(), fresh, now, today)
        assertFalse(denied.fire)
        assertFalse(denied.edgeState)
        assertTrue(denied.reason.contains("语义"))
        // 语义通过但 web 巡查摘要作未满足原因（web:// 路径的 condFailReason 透传）
        val web = WatchCore.evaluateWithCond(batteryCfg, false, "页面需要登录", low, emptyMap(), fresh, now, today)
        assertTrue(web.reason.contains("页面需要登录"))
    }

    // ---- 模板展开 ----

    @Test
    fun `模板展开 快照替换与缺键保留`() {
        val snap = mapOf("level" to "15", "type" to "wifi")
        assertEquals("电量 15%，网络 wifi", WatchCore.expandTemplate("电量 {level}%，网络 {type}", snap))
        assertEquals("缺键 {nope} 保留", WatchCore.expandTemplate("缺键 {nope} 保留", snap))
    }
}
