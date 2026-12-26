package com.pyassist

import com.pyassist.data.SmartTaskTemplates
import com.pyassist.data.db.SkillEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 智能任务数据面单测：任务行过滤/触发器反链、cron 人类可读、模板清单完整性。 */
class SmartTaskTemplatesTest {

    private fun skill(id: Long, name: String, cron: String = "", enabled: Boolean = true) =
        SkillEntity(id = id, name = name, description = "d-$name", scheduleCron = cron, enabled = enabled)

    private fun skillTrigger(id: Long, skillId: Long, enabled: Boolean = true, lastFired: Long = 0L) =
        TriggerEntity(
            id = id, scriptId = 99L, type = TriggerManager.TYPE_SCHEDULE,
            configJson = """{"cron":"0 8 * * *","skill_id":$skillId}""",
            enabled = enabled, lastFiredAt = lastFired
        )

    @Test
    fun `任务过滤（只收带 cron 的技能）与触发器反链`() {
        val skills = listOf(skill(1, "晨报", "0 8 * * *"), skill(2, "无定时技能"), skill(3, "复盘", "30 22 * * *"))
        val triggers = listOf(
            skillTrigger(11, 1, lastFired = 123456L),
            // 非 SCHEDULE 类型里混一个带 skill_id 的（事件型），不应被反链
            TriggerEntity(id = 12, scriptId = 99L, type = "EVENT", configJson = """{"skill_id":3}""")
        )
        val rows = SmartTaskTemplates.selectRows(skills, triggers)
        assertEquals(listOf("复盘", "晨报"), rows.map { it.name })   // 名称序
        val morning = rows.first { it.skillId == 1L }
        assertEquals(11L, morning.triggerId)
        assertEquals(123456L, morning.lastFiredAt)
        assertEquals(99L, morning.assistantScriptId)
        val nightly = rows.first { it.skillId == 3L }
        assertNull(nightly.triggerId)                                 // EVENT 型不算反链
        assertEquals(0L, nightly.lastFiredAt)
    }

    @Test
    fun `cron 人类可读（每天 每周 工作日 复杂表达式与农历原样）`() {
        assertEquals("每天 08:00", SmartTaskTemplates.cronHuman("0 8 * * *"))
        assertEquals("每天 22:30", SmartTaskTemplates.cronHuman("30 22 * * *"))
        assertEquals("周日 20:00", SmartTaskTemplates.cronHuman("0 20 * * 0"))
        assertEquals("周一~周五 09:00", SmartTaskTemplates.cronHuman("0 9 * * 1-5"))
        assertEquals("*/30 8-18 * * 1-5", SmartTaskTemplates.cronHuman("*/30 8-18 * * 1-5"))  // 复杂原样
        assertEquals("lunar:8-15 09:00", SmartTaskTemplates.cronHuman("lunar:8-15 09:00"))    // 农历原样
        assertEquals("bad cron", SmartTaskTemplates.cronHuman("bad cron"))
    }

    @Test
    fun `模板清单完整且 cron 合法（4 个模板 名称非空 prompt 非空）`() {
        assertEquals(4, SmartTaskTemplates.ALL.size)
        val names = SmartTaskTemplates.ALL.map { it.name }
        assertEquals(listOf("每日晨报", "睡前复盘", "每周总结", "午间资讯"), names)
        SmartTaskTemplates.ALL.forEach { t ->
            assertTrue(t.name.isNotBlank() && t.promptTemplate.isNotBlank())
            assertTrue(t.triggerPhrase.isNotBlank())
            // cron 合法且能转人类可读（不写回原文 = 被识别）
            assertTrue(com.pyassist.webide.McpTools.validateCron5(t.scheduleCron))
            assertTrue(SmartTaskTemplates.cronHuman(t.scheduleCron).contains(":"))
        }
        // 午间资讯声明联网需求（外部调用方/用户知情）
        assertTrue(SmartTaskTemplates.ALL.first { it.name == "午间资讯" }.description.contains("联网"))
    }

    @Test
    fun `skillIdOf 解析（坏 JSON 与缺键兜底 null）`() {
        assertNull(SmartTaskTemplates.skillIdOf(""))
        assertNull(SmartTaskTemplates.skillIdOf("{broken"))
        assertNull(SmartTaskTemplates.skillIdOf("{}"))
        assertEquals(7L, SmartTaskTemplates.skillIdOf("""{"skill_id":7}"""))
    }
}
