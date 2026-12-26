package com.pyassist

import com.pyassist.engine.AgentEventParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** AgentEventParser（分类日志 P1 行协议解析收敛点）纯函数用例。 */
class AgentEventParserTest {

    @Test
    fun parsesToolCallTextLine() {
        val p = AgentEventParser.parse("""[agent] 工具调用 vdb_search {"query": "观察摘要", "top_k": 3}""")!!
        assertEquals("tool_call", p.kind)
        assertEquals("vdb_search", p.name)
        assertEquals("""{"query": "观察摘要", "top_k": 3}""", p.argsBrief)
        assertEquals(-1, p.ok)
    }

    @Test
    fun parsesStepKinds() {
        val tool = AgentEventParser.parse("""__PA__{"kind": "tool", "id": 3, "name": "think", "label": "整理思路", "type": "step"}""")!!
        assertEquals("tool_call", tool.kind)
        assertEquals("think", tool.name)

        val done = AgentEventParser.parse("""__PA__{"kind": "tool_done", "id": 3, "ok": false, "brief": "✗ 整理思路", "type": "step"}""")!!
        assertEquals("tool_done", done.kind)
        assertEquals(0, done.ok)

        val thought = AgentEventParser.parse("""__PA__{"kind": "thought", "text": "先查事实", "type": "step"}""")!!
        assertEquals("thought", thought.kind)
        assertEquals("先查事实", thought.argsBrief)
    }

    @Test
    fun parsesStageAndSay_skipsStream() {
        val stage = AgentEventParser.parse("""__PA__{"name": "✓ 整理思路", "type": "stage"}""")!!
        assertEquals("stage", stage.kind)
        assertEquals("✓ 整理思路", stage.name)

        val say = AgentEventParser.parse("""__PA__{"content": "最终答复", "type": "say"}""")!!
        assertEquals("say", say.kind)
        assertEquals("最终答复", say.argsBrief)

        // stream 帧与垃圾行不入库
        assertNull(AgentEventParser.parse("""__PA__{"content": "流式中间帧", "type": "stream"}"""))
        assertNull(AgentEventParser.parse("普通输出一行"))
        assertNull(AgentEventParser.parse("__PA__{broken"))
    }

    @Test
    fun extractSay_picksLast() {
        val out = "noise\n" +
            """__PA__{"content": "第一版", "type": "say"}""" + "\n" +
            """__PA__{"content": "流式", "type": "stream"}""" + "\n" +
            """__PA__{"content": "最终版", "type": "say"}"""
        assertEquals("最终版", AgentEventParser.extractSay(out))
        assertNull(AgentEventParser.extractSay("no events"))
    }

    @Test
    fun parsesPlanStepsArray() {
        // P5 修复：发射端发 steps 数组（agent.py），此前解析端误读 text 导致持久化条目恒空
        val p = AgentEventParser.parse(
            """__PA__{"kind": "plan", "type": "step", "steps": [""" + "\n" +
                """{"text": "抓取页面", "status": "done"},""" + "\n" +
                """{"text": "提取正文", "status": "in_progress"},""" + "\n" +
                """{"text": "生成摘要", "status": "pending"}]}"""
        )!!
        assertEquals("plan", p.kind)
        assertEquals("✓ 抓取页面\n→ 提取正文\n○ 生成摘要", p.argsBrief)
    }

    @Test
    fun delegateEventsGetSourcePrefix() {
        // P5：delegate 子代理事件此前 Kotlin 不消费，主/子代理思维链混流无法区分
        val t = AgentEventParser.parse(
            """__PA__{"kind": "thought", "text": "子代理思考", "delegate": true, "type": "step"}"""
        )!!
        assertEquals("thought", t.kind)
        assertEquals("[子代理] 子代理思考", t.argsBrief)
        val main = AgentEventParser.parse(
            """__PA__{"kind": "thought", "text": "主代理思考", "type": "step"}"""
        )!!
        assertEquals("主代理思考", main.argsBrief)
    }

    @Test
    fun sayCapRelaxedTo4000() {
        // P5：say 持久化上限 500→4000（进程死亡恢复路径此前把长回答截半）
        val long = "长".repeat(4100)
        val p = AgentEventParser.parse("""__PA__{"content": "$long", "type": "say"}""")!!
        assertEquals(4000, p.argsBrief.length)
    }
}
