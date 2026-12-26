package com.pyassist

import com.pyassist.trigger.TriggerManager
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 核心链路加固 P0（docs/核心链路加固方案.md）：
 * ① 测试基建自检（JUnit 接线验证）；② 链路 A1：触发来源映射全类型覆盖。
 */
class CoreChainP0Test {

    @Test
    fun `infra smoke - junit wired`() {
        assertEquals(4, 2 + 2)
    }

    @Test
    fun `defaultTriggerValue maps every manual trigger type`() {
        val expected = mapOf(
            TriggerManager.TYPE_MANUAL_RUN to TriggerManager.TRIGGER_MANUAL_RUN,
            TriggerManager.TYPE_MANUAL_SHORTCUT to TriggerManager.TRIGGER_SHORTCUT,
            TriggerManager.TYPE_MANUAL_WIDGET to TriggerManager.TRIGGER_WIDGET,
            TriggerManager.TYPE_MANUAL_TILE to TriggerManager.TRIGGER_TILE,
            TriggerManager.TYPE_MANUAL_SHARE to TriggerManager.TRIGGER_SHARE,
            TriggerManager.TYPE_MANUAL_FLOATING to TriggerManager.TRIGGER_FLOATING,
            TriggerManager.TYPE_SCHEDULE to TriggerManager.TRIGGER_SCHEDULE,
            TriggerManager.TYPE_EVENT to TriggerManager.TRIGGER_EVENT,
            TriggerManager.TYPE_NOTIFICATION to TriggerManager.TRIGGER_NOTIFICATION,
            TriggerManager.TYPE_HTTP to TriggerManager.TRIGGER_HTTP,
        )
        expected.forEach { (type, trigger) ->
            assertEquals("triggerType=$type 映射错误", trigger, TriggerManager.defaultTriggerValue(type))
        }
    }

    @Test
    fun `defaultTriggerValue falls back to lowercase for unmapped types`() {
        // 未登记类型（如 PY_EVENT / MANUAL_INTENT）走 else 分支小写化——固化现状行为防静默漂移
        assertEquals("py_event", TriggerManager.defaultTriggerValue(TriggerManager.TYPE_PY_EVENT))
        assertEquals("manual_intent", TriggerManager.defaultTriggerValue(TriggerManager.TYPE_MANUAL_INTENT))
    }

    // ─── P2：AI 触发条件（TYPE_LLM）契约 ───

    @Test
    fun `llm condition serializes with prompt and round-trips`() {
        val cond = com.pyassist.trigger.condition.TriggerCondition(
            com.pyassist.trigger.condition.TriggerCondition.TYPE_LLM, prompt = "这是重要的工作通知吗"
        )
        val json = com.pyassist.trigger.condition.TriggerCondition.listToJson(listOf(cond))
        val back = com.pyassist.trigger.condition.TriggerCondition.parseList(json)
        assertEquals(1, back.size)
        assertEquals("llm", back[0].type)
        assertEquals("这是重要的工作通知吗", back[0].prompt)
        // 摘要进触发器列表 chips
        assertEquals("「这是重要的工作通知吗」答是才执行", back[0].summary())
        // 类型下拉里 LLM 在列
        assertEquals(
            "AI 判断（LLM）",
            com.pyassist.trigger.condition.TriggerCondition.ALL.first { it.first == "llm" }.second
        )
    }

    @Test
    fun `llm condition parse tolerates missing prompt`() {
        // 旧数据/手写 JSON 缺 prompt 不炸（评估时空 prompt 不放行，ConditionChecker 侧语义）
        val back = com.pyassist.trigger.condition.TriggerCondition.parseList("""[{"type":"llm"}]""")
        assertEquals(1, back.size)
        assertEquals(null, back[0].prompt)
    }
}
