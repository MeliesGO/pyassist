package com.pyassist

import com.pyassist.engine.JobOpsService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JobOpsService.injectHeadlessExtras 纯函数用例（N3 排队接线）：
 * agent 经 job_enqueue 入队的 internal:* 任务 extras 统一服务端注入 voice_config（恒覆盖）——
 * 无头通道引擎配置 = assistantConfigJson 唯一合法构造器，堵「裸传 silent 回落失效端点」类缺陷。
 * 源码级契约（internal: 门控在 handleEnqueue）由 tools/tests/test_goal_daily_loop.py 钉住。
 */
class JobOpsServiceInjectTest {

    private val vc = """{"silent":true,"api_key":"k","llm_engine":"openai"}"""

    @Test
    fun `空 extras 注入为仅含 voice_config 的对象`() {
        val out = JSONObject(JobOpsService.injectHeadlessExtras("", vc))
        assertEquals(vc, out.getString("voice_config"))
        assertEquals(1, out.length())
    }

    @Test
    fun `裸传 silent 的 voice_config 被覆盖为合法配置`() {
        val src = """{"voice_command":"干活","voice_config":{"silent":true}}"""
        val out = JSONObject(JobOpsService.injectHeadlessExtras(src, vc))
        assertEquals(vc, out.getString("voice_config"))
        assertEquals("干活", out.getString("voice_command"))
    }

    @Test
    fun `缺 voice_config 的 extras 补注入且原键保留`() {
        val src = """{"voice_command":"干活","skill_name":"目标日推进"}"""
        val out = JSONObject(JobOpsService.injectHeadlessExtras(src, vc))
        assertEquals(vc, out.getString("voice_config"))
        assertEquals("目标日推进", out.getString("skill_name"))
        assertEquals(3, out.length())
    }

    @Test
    fun `skill_tools 数组串等复杂值在注入后不丢`() {
        // skill_tools 是「JSON 数组再序列化成字符串」的双层结构，注入不得破坏
        val tools = """["goal_list","goal_update","run_script"]"""
        val src = JSONObject().put("voice_command", "干活").put("skill_tools", tools).toString()
        val out = JSONObject(JobOpsService.injectHeadlessExtras(src, vc))
        assertEquals(tools, out.getString("skill_tools"))
    }

    @Test
    fun `非法 JSON 原样透传不抛`() {
        val bad = "not-json{"
        assertEquals(bad, JobOpsService.injectHeadlessExtras(bad, vc))
    }

    @Test
    fun `非对象 JSON 原样透传不抛`() {
        assertEquals("[1,2]", JobOpsService.injectHeadlessExtras("[1,2]", vc))
    }

    @Test
    fun `注入结果可被 JobQueue_parseExtras 反解析`() {
        val src = """{"voice_command":"干活"}"""
        val out = JSONObject(JobOpsService.injectHeadlessExtras(src, vc))
        assertTrue(out.optString("voice_config").isNotBlank())
    }
}
