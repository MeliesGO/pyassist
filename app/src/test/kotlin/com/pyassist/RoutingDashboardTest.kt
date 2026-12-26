package com.pyassist

import com.pyassist.data.ModelRoutingConfig
import com.pyassist.ui.settings.RoutingDashboard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * RoutingDashboard 纯解析函数用例（R2 完整版）：档位覆盖/埋点聚合/模型卡解析/
 * 实验账解析（含信号计数）/消化健康。Android 文件依赖经 TemporaryFolder 隔离。
 */
class RoutingDashboardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeFile(rel: String, content: String): String {
        val f = tmp.newFile(rel)
        f.writeText(content)
        return f.absolutePath
    }

    @Test
    fun `overrides 解析与档位覆盖判定`() {
        val f = tmp.newFile("routing.json")
        f.writeText("""{"overrides":{"mind_digest":"rule","chat_agent":"local_big"}}""")
        val ov = RoutingDashboard.parseOverrides(f)
        assertEquals("rule", ov["mind_digest"])
        val (tier, isOverride) = RoutingDashboard.tierOf(ov, "mind_digest", "local_small")
        assertEquals("rule", tier)
        assertTrue(isOverride)
        val (t2, o2) = RoutingDashboard.tierOf(ov, "critic", "local_small")
        assertEquals("local_small", t2)
        assertEquals(false, o2)
        assertEquals(emptyMap<String, String>(), RoutingDashboard.parseOverrides(null))
    }

    @Test
    fun `routing 单写入口 保留其它字段且基线摘除覆盖`() {
        val f = tmp.newFile("routing.json")
        f.writeText("""{"overrides":{"chat_agent":"cloud","custom":"x"},"note":"keep"}""")
        ModelRoutingConfig.setOverrideIn(f, "chat_agent", "cloud", "cloud")
        val parsed = JSONObject(f.readText())
        assertEquals("keep", parsed.optString("note"))
        assertFalse(parsed.getJSONObject("overrides").has("chat_agent"))
        ModelRoutingConfig.setOverrideIn(f, "reflection", "local_small", "local_big")
        assertEquals("local_small", ModelRoutingConfig.parseOverrides(f)["reflection"])
        assertEquals("keep", JSONObject(f.readText()).optString("note"))
        assertTrue(File(f.parentFile, "routing.json.lock").exists())
    }

    @Test
    fun `埋点聚合按 fn 计数与成功率（纯函数）`() {
        val rows = listOf(
            RoutingDashboard.RawCall("mind_digest", 1000, true),
            RoutingDashboard.RawCall("mind_digest", 2000, true),
            RoutingDashboard.RawCall("mind_digest", 3000, false),
            RoutingDashboard.RawCall("notify_score", 2500, true))
        val agg = RoutingDashboard.aggregateRows(rows)
        assertEquals(3, agg["mind_digest"]!!.calls)
        assertEquals(2.0 / 3, agg["mind_digest"]!!.okRate!!, 1e-9)
        assertEquals(3000L, agg["mind_digest"]!!.lastTs)
        assertEquals(1, agg["notify_score"]!!.calls)
        assertTrue(RoutingDashboard.aggregateRows(emptyList()).isEmpty())
    }

    @Test
    fun `模型卡解析`() {
        val f = tmp.newFile("registry.json")
        f.writeText("""{"notify_importance":{"version":2,"trained_at":123,
            "n_samples":800,"dims":256,
            "metrics":{"f1":0.87,"accuracy":0.91}}}""")
        val cards = RoutingDashboard.parseRegistry(f)
        assertEquals(1, cards.size)
        val c = cards[0]
        assertEquals("notify_importance", c.name)
        assertEquals(2, c.version)
        assertEquals(0.87, c.f1, 1e-9)
        assertEquals(800, c.nSamples)
        assertEquals(emptyList<RoutingDashboard.ModelCard>(), RoutingDashboard.parseRegistry(null))
    }

    @Test
    fun `实验账解析含信号计数与采纳值`() {
        val f = tmp.newFile("experiments.json")
        f.writeText(JSONArray().put(
            JSONObject()
                .put("id", "exp_1").put("param", "recall_min").put("status", "adopted")
                .put("arms", JSONObject().put("a", 0.3).put("b", 0.4))
                .put("ends_at", 999).put("adopted_value", 0.4)
                .put("result", JSONObject().put("winner", "b").put("conclusion", "建议采纳臂 b"))
        ).toString())
        val sig = tmp.newFile("lab_signals.jsonl")
        sig.writeText("""{"id":"exp_1","arm":"a","ok":true}
{"id":"exp_1","arm":"b","ok":true}
{"id":"exp_1","arm":"b","ok":false}
{"id":"exp_2","arm":"a","ok":true}""")
        val exps = RoutingDashboard.parseExperiments(f, sig)
        assertEquals(1, exps.size)
        val e = exps[0]
        assertEquals("adopted", e.status)
        assertEquals(1, e.signalsA)
        assertEquals(2, e.signalsB)
        assertEquals("b", e.winner)
        assertEquals("0.4", e.adoptedValue)
        assertTrue(RoutingDashboard.parseExperiments(null, null).isEmpty())
    }

    @Test
    fun `消化健康解析 via 覆盖率与坏批率`() {
        val home = tmp.newFolder("home")
        java.io.File(home, "mind_state.json").writeText(
            """{"last_batch":555,"quiet_batches":1,"last_distill":777,
               "digest_health":{"recent":[1,1,0,1]}}""")
        java.io.File(home, "mind_now.json").writeText(
            """{"digest_via":"llm","attention":["取件码 735021"]}""")
        java.io.File(home, "mind_digests.jsonl").writeText(
            """{"via":"llm"}
{"via":"llm"}
{"via":"rule"}
{"via":"rule_throttled"}""")
        val mh = RoutingDashboard.parseMindHealth(home)!!
        assertEquals(555, mh.lastBatch)
        assertEquals(0.25, mh.badRate!!, 1e-9)
        assertEquals(1, mh.quietBatches)
        assertEquals(777, mh.lastDistill)
        assertEquals(listOf("取件码 735021"), mh.attentionTop)
        assertEquals(0.5, mh.llmCoverage!!, 1e-9)   // llm 2 / 总 4（throttled 归 rule 侧）
        assertEquals(null, RoutingDashboard.parseMindHealth(tmp.newFolder("empty")))
    }

    @Test
    fun `消化健康 JSON 解析供 state db 真相源使用`() {
        val digest = tmp.newFile("mind_digests_state.jsonl")
        digest.writeText("""{"via":"llm"}
{"via":"rule"}""")
        val mh = RoutingDashboard.parseMindHealthJson(
            """{"last_batch":888,"quiet_batches":2,"last_distill":999,
                "digest_health":{"recent":[1,0,1,1,1]}}""",
            """{"digest_via":"rule","attention":["事项B","事项C"]}""",
            digest
        )!!
        assertEquals(888, mh.lastBatch)
        assertEquals(2, mh.quietBatches)
        assertEquals(listOf("事项B", "事项C"), mh.attentionTop)
        assertEquals(0.2, mh.badRate!!, 1e-9)
        assertEquals(0.5, mh.llmCoverage!!, 1e-9)
        assertEquals(null, RoutingDashboard.parseMindHealthJson(null, "{}", null))
    }
}
