package com.pyassist

import com.pyassist.trigger.watch.WatchConfig
import com.pyassist.trigger.watch.WatchCore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Watch configJson 契约向量（tools/tests/vectors/watch_config.json）Kotlin 侧消费：
 *  valid 逐条 parse 成功 + expect 字段对拍 + encode/parse round-trip 幂等；
 *  invalid 逐条整条拒绝且错误信息含 error_contains。
 *  Python 侧 test_watch_tools.py 校验同一文件与工具契约描述——改 WatchConfig 契约必须同步
 *  向量文件与双端用例（docs/Watch运行时原语方案.md §3.2）。 */
class WatchConfigVectorTest {

    private val vec: JSONObject by lazy {
        val f = java.io.File("../tools/tests/vectors/watch_config.json")
        assertTrue("契约向量文件不存在：${f.absolutePath}", f.isFile)
        JSONObject(f.readText())
    }

    @Test
    fun validVectorsParseAndRoundTrip() {
        val arr = vec.getJSONArray("valid")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val json = v.getJSONObject("json").toString()
            val (cfg, err) = WatchCore.parseConfig(json)
            assertNull("${v.getString("name")} 应合法，实际拒绝：$err", err)
            cfg!!
            val e = v.getJSONObject("expect")
            if (e.has("semantic")) assertEquals(e.getString("semantic"), cfg.semantic)
            if (e.has("remainMinutes")) assertEquals(e.getInt("remainMinutes"), cfg.remainMinutes)
            if (e.has("conditionCount")) assertEquals(e.getInt("conditionCount"), cfg.conditions.size)
            if (e.has("op")) assertEquals(e.getString("op"), cfg.conditions[0].op)
            if (e.has("actionType")) assertEquals(e.getString("actionType"), cfg.action.type)
            if (e.has("cooldownMinutes")) assertEquals(e.getInt("cooldownMinutes"), cfg.policy.cooldownMinutes)
            if (e.has("maxPerDay")) assertEquals(e.getInt("maxPerDay"), cfg.policy.maxPerDay)
            if (e.has("silent")) assertEquals(e.getBoolean("silent"), cfg.policy.silent)
            if (e.has("semanticQueryNonEmpty")) assertEquals(e.getBoolean("semanticQueryNonEmpty"), cfg.semanticQuery.isNotBlank())
            // 归一化 round-trip 幂等：encode → parse 得到等价配置（落库恒存规范形的依据）
            assertEquals(cfg, WatchCore.parseConfig(WatchCore.encodeConfig(cfg)).first)
        }
    }

    @Test
    fun invalidVectorsRejectedWithReason() {
        val arr = vec.getJSONArray("invalid")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val json = v.getJSONObject("json").toString()
            val (cfg, err) = WatchCore.parseConfig(json)
            assertNull("${v.getString("name")} 应整条拒绝", cfg)
            assertNotNull("拒绝应带原因：${v.getString("name")}", err)
            assertTrue(
                "错误信息应含「${v.getString("error_contains")}」，实际：$err",
                err!!.contains(v.getString("error_contains"))
            )
        }
    }

    @Test
    fun encodeDropsUnknownKeys() {
        // 未知键（前向兼容容忍解析）在规范形中不回传
        val json = """{"semantic":"changes","future_field":1,"action":{"type":"notify","message":"m","x":2}}"""
        val cfg = WatchCore.parseConfig(json).first!!
        val encoded = WatchCore.encodeConfig(cfg)
        assertEquals(cfg, WatchCore.parseConfig(encoded).first)
        assertTrue("规范形不应携带未知键 future_field", !encoded.contains("future_field"))
    }
}
