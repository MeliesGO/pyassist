package com.pyassist

import com.pyassist.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** AI 中枢抽屉技能投影单测（P3：抽屉「技能」分区与 ✨ 快捷面板同一 activeSkills 投影）。 */
class AiHubSkillProjectionTest {

    private fun skill(name: String, enabled: Boolean = true, template: String = "做…") =
        SkillEntity(name = name, enabled = enabled, promptTemplate = template)

    @Test
    fun `只收启用且模板非空的技能（顺序保持）`() {
        val all = listOf(
            skill("晨报"),
            skill("停用的", enabled = false),
            skill("空模板", template = ""),
            skill("空白模板", template = "  "),   // isNotBlank 语义：纯空白也滤掉
            skill("复盘")
        )
        val out = com.pyassist.ui.ai.activeSkills(all)
        assertEquals(listOf("晨报", "复盘"), out.map { it.name })
    }

    @Test
    fun `空表与全停用都返回空`() {
        assertEquals(emptyList<SkillEntity>(), com.pyassist.ui.ai.activeSkills(emptyList()))
        assertEquals(
            emptyList<SkillEntity>(),
            com.pyassist.ui.ai.activeSkills(listOf(skill("a", enabled = false)))
        )
    }
}
