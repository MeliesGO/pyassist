package com.pyassist

import com.pyassist.data.SkillTriggerSync
import com.pyassist.data.db.SkillEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.schedule.ScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 技能定时触发器哨兵直挂（E1）+ 生命周期联动（E3/E4）纯函数用例：
 * 迁移幂等 / 级联删除选择 / 启停联动计划 / 回滚快照刷新 / 新建不再借宿主脚本。
 */
class SkillTriggerSyncTest {

    private fun skill(
        id: Long, name: String = "晨报", cron: String = "0 8 * * *",
        enabled: Boolean = true, template: String = "汇总今日要点", tools: String = """["notify"]"""
    ) = SkillEntity(
        id = id, name = name, scheduleCron = cron, enabled = enabled,
        promptTemplate = template, allowedToolsJson = tools
    )

    private fun trigger(
        id: Long, scriptId: Long, type: String = TriggerManager.TYPE_SCHEDULE,
        configJson: String, enabled: Boolean = true, lastFiredAt: Long = 0L,
        targetType: String = "SCRIPT"
    ) = TriggerEntity(
        id = id, scriptId = scriptId, type = type, configJson = configJson,
        enabled = enabled, lastFiredAt = lastFiredAt, targetType = targetType
    )

    private fun skillCfg(skillId: Long, template: String = "汇总今日要点", name: String = "晨报") =
        """{"cron":"0 8 * * *","skill_id":$skillId,"skill_name":"$name","skill_template":"$template","skill_tools":"[]"}"""

    // ─── E1：存量迁移（宿主脚本 → scriptId=0 哨兵）幂等 ───

    @Test
    fun `迁移只摘挂在宿主脚本上的技能定时触发器，且重复执行为空`() {
        val legacy = trigger(id = 11, scriptId = 42, configJson = skillCfg(1))           // 旧宿主形态（待迁）
        val plainScript = trigger(id = 12, scriptId = 9, configJson = """{"cron":"0 7 * * *"}""")  // 普通脚本定时
        val sentinel = trigger(id = 13, scriptId = 0, configJson = skillCfg(2))           // 已迁哨兵
        val eventAgent = trigger(id = 14, scriptId = 0, type = "EVENT", configJson = skillCfg(3))  // 实时 agent
        val workflow = trigger(id = 15, scriptId = 5, configJson = skillCfg(4), targetType = "WORKFLOW")

        val migrated = SkillTriggerSync.legacyMigrations(listOf(legacy, plainScript, sentinel, eventAgent, workflow))
        assertEquals(listOf(11L), migrated.map { it.id })                // 只有 legacy 命中
        assertEquals(0L, migrated.first().scriptId)                      // 改挂哨兵
        assertEquals(legacy.configJson, migrated.first().configJson)     // 快照不动（执行链按 configJson 识别）
        assertEquals(legacy.enabled, migrated.first().enabled)

        // 应用后再跑：无命中（幂等，不产生重复改写）
        val applied = listOf(migrated.first(), plainScript, sentinel, eventAgent, workflow)
        assertTrue(SkillTriggerSync.legacyMigrations(applied).isEmpty())
    }

    // ─── 新建：哨兵直挂，不再借宿主脚本 ───

    @Test
    fun `新建带 cron 技能插一行 scriptId=0 哨兵触发器，快照五键齐全`() {
        val s = skill(id = 7, cron = "30 22 * * *", enabled = true)
        val plan = SkillTriggerSync.planSync(s, emptyList())
        assertEquals(1, plan.inserts.size)
        assertTrue(plan.updates.isEmpty() && plan.deletes.isEmpty())
        val ins = plan.inserts.first()
        assertEquals(0L, ins.scriptId)                                   // 哨兵直挂（E1 核心断言）
        assertEquals(TriggerManager.TYPE_SCHEDULE, ins.type)
        assertTrue(ins.enabled)
        assertEquals("30 22 * * *", ScheduleConfig.parse(ins.configJson)?.cron)
        assertEquals(7L, SkillTriggerSync.skillIdOf(ins.configJson))
        assertEquals("晨报", SkillTriggerSync.skillNameOf(ins.configJson))
        assertEquals("汇总今日要点", SkillTriggerSync.templateOf(ins.configJson))
        assertTrue(SkillTriggerSync.hasSkillTemplate(ins.configJson))
    }

    @Test
    fun `新建无 cron 技能不建触发器，已有则删（同步幂等）`() {
        val s = skill(id = 7, cron = "")
        assertTrue(SkillTriggerSync.planSync(s, emptyList()).let {
            it.inserts.isEmpty() && it.updates.isEmpty() && it.deletes.isEmpty()
        })
        // 已有触发器 + cron 清空 → 删除计划
        val existing = trigger(id = 21, scriptId = 0, configJson = skillCfg(7))
        val plan = SkillTriggerSync.planSync(s, listOf(existing))
        assertEquals(listOf(21L), plan.deletes.map { it.id })
        assertTrue(plan.inserts.isEmpty() && plan.updates.isEmpty())
    }

    // ─── E3：启停联动（disable 技能 = 触发器 disable） ───

    @Test
    fun `启停联动：停用技能产出 enabled=false 的更新计划，启用回true`() {
        val existing = trigger(id = 31, scriptId = 0, configJson = skillCfg(7), enabled = true)
        val offPlan = SkillTriggerSync.planSync(skill(id = 7, enabled = false), listOf(existing))
        assertEquals(1, offPlan.updates.size)
        assertFalse(offPlan.updates.first().enabled)                     // 关了技能触发器不照跑
        assertEquals(31L, offPlan.updates.first().id)
        assertTrue(offPlan.inserts.isEmpty() && offPlan.deletes.isEmpty())

        val onPlan = SkillTriggerSync.planSync(skill(id = 7, enabled = true), listOf(offPlan.updates.first()))
        assertTrue(onPlan.updates.first().enabled)
    }

    // ─── E4：编辑/回滚刷新触发器里的 skill_template 快照 ───

    @Test
    fun `编辑与回滚：已有触发器刷新为当前技能快照（保留行 id 与 lastFiredAt）`() {
        val existing = trigger(id = 41, scriptId = 0, configJson = skillCfg(7, template = "旧版模板"), lastFiredAt = 123L)
        // 编辑：新模板进更新计划
        val edited = skill(id = 7, template = "新版模板")
        val plan = SkillTriggerSync.planSync(edited, listOf(existing))
        assertEquals(1, plan.updates.size)
        val updated = plan.updates.first()
        assertEquals(41L, updated.id)
        assertEquals(123L, updated.lastFiredAt)                          // 触发记录不丢
        assertEquals("新版模板", SkillTriggerSync.templateOf(updated.configJson))
        assertNotEquals(existing.configJson, updated.configJson)
        // 回滚：同一 syncTrigger 语义把快照刷回旧版（rollback 复用 planSync）
        val rolledBack = skill(id = 7, template = "旧版模板")
        val rbPlan = SkillTriggerSync.planSync(rolledBack, listOf(updated))
        assertEquals("旧版模板", SkillTriggerSync.templateOf(rbPlan.updates.first().configJson))
    }

    // ─── 历史重复行收敛（一技能一触发器） ───

    @Test
    fun `同一技能多个历史触发器：首行更新其余删除，重复同步不增行`() {
        val dup1 = trigger(id = 51, scriptId = 0, configJson = skillCfg(7))
        val dup2 = trigger(id = 52, scriptId = 0, configJson = skillCfg(7))
        val plan = SkillTriggerSync.planSync(skill(id = 7), listOf(dup1, dup2))
        assertEquals(listOf(51L), plan.updates.map { it.id })
        assertEquals(listOf(52L), plan.deletes.map { it.id })
        assertTrue(plan.inserts.isEmpty())
        // 收敛后再同步：只更新不新增（幂等）
        val again = SkillTriggerSync.planSync(skill(id = 7), listOf(plan.updates.first()))
        assertTrue(again.inserts.isEmpty() && again.deletes.isEmpty())
        assertEquals(listOf(51L), again.updates.map { it.id })
    }

    // ─── E3：级联删除选择（delete 只摘本技能的 SCHEDULE 触发器） ───

    @Test
    fun `级联删除选择：只中本技能的 SCHEDULE 反链行，事件型与他技能不动`() {
        val mine = trigger(id = 61, scriptId = 0, configJson = skillCfg(7))
        val eventSameSkill = trigger(id = 62, scriptId = 0, type = "EVENT", configJson = skillCfg(7))
        val otherSkill = trigger(id = 63, scriptId = 0, configJson = skillCfg(8))
        val legacyHost = trigger(id = 64, scriptId = 42, configJson = skillCfg(7))  // 未迁旧形态也认
        val selected = SkillTriggerSync.forSkill(
            listOf(mine, eventSameSkill, otherSkill, legacyHost), 7
        )
        assertEquals(listOf(61L, 64L), selected.map { it.id })
    }

    // ─── 解析兜底 ───

    @Test
    fun `解析兜底：坏 JSON 与缺键不炸`() {
        assertNull(SkillTriggerSync.skillIdOf(""))
        assertNull(SkillTriggerSync.skillIdOf("{broken"))
        assertNull(SkillTriggerSync.skillIdOf("{}"))
        assertNull(SkillTriggerSync.skillNameOf("{}"))
        assertEquals("", SkillTriggerSync.templateOf("not json"))
        assertEquals("", SkillTriggerSync.templateOf("""{"skill_template":"  "}"""))
        assertFalse(SkillTriggerSync.hasSkillTemplate("""{"cron":"0 8 * * *"}"""))
        assertTrue(SkillTriggerSync.hasSkillTemplate(skillCfg(1)))
    }
}
