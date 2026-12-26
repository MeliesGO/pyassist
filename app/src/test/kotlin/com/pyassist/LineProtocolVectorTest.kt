package com.pyassist

import com.pyassist.engine.AgentEventParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** __PA__ 行协议契约向量（tools/tests/vectors/line_protocol.json）Kotlin 侧消费：
 *  每条向量事件喂给 AgentEventParser，解析结果与 expect_* 对拍。
 *  Python 侧 test_line_protocol.py 同文件校验发射形状——改动事件 schema 必须同步
 *  向量文件与双端用例（docs/核心链路加固方案.md；加载路径先例 NotifyActionsTest）。 */
class LineProtocolVectorTest {

    @Test
    fun parserMatchesContractVector() {
        val f = java.io.File("../tools/tests/vectors/line_protocol.json")
        assertTrue("契约向量文件不存在：${f.absolutePath}", f.isFile)
        val vec = org.json.JSONObject(f.readText())
        val events = vec.getJSONArray("events")
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            val line = if (e.has("raw")) e.getString("raw")
            else "__PA__" + e.getJSONObject("emit").toString()
            val p = AgentEventParser.parse(line)
            if (e.isNull("expect_kind")) {
                assertNull("${e.getString("name")} 应不入库", p)
                continue
            }
            assertNotNull("${e.getString("name")} 应解析出事件", p)
            assertEquals(e.getString("name"), e.getString("expect_kind"), p!!.kind)
            if (e.has("expect_name")) {
                assertEquals(e.getString("name"), e.getString("expect_name"), p.name)
            }
            if (e.has("expect_brief")) {
                assertEquals(e.getString("name"), e.getString("expect_brief"), p.argsBrief)
            }
            if (e.has("expect_ok")) {
                assertEquals(e.getString("name"), e.getInt("expect_ok"), p.ok)
            }
        }
    }

    @Test
    fun statusMarksMatchParser() {
        // 向量的状态标记表必须与解析端 plan 格式化口径一致（防向量自相矛盾）
        val f = java.io.File("../tools/tests/vectors/line_protocol.json")
        assertTrue(f.isFile)
        val marks = org.json.JSONObject(f.readText()).getJSONObject("status_marks")
        val p = AgentEventParser.parse(
            """__PA__{"type": "step", "kind": "plan", "steps": [
               {"text": "a", "status": "done"},
               {"text": "b", "status": "in_progress"},
               {"text": "c", "status": "pending"}]}"""
        )!!
        val expect = "${marks.getString("done")} a\n${marks.getString("in_progress")} b\n${marks.getString("pending")} c"
        assertEquals(expect, p.argsBrief)
        assertEquals(marks.getString("delegate_prefix"), "[子代理] ")
    }
}
