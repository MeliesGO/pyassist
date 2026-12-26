package com.pyassist

import com.pyassist.data.SkillRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SKILL.md 通用技能包解析（SkillRepository.parseSkillMd）用例。 */
class SkillMdTest {

    @Test
    fun `标准包解析全字段`() {
        val md = """
            ---
            name: 前端开发规范（WebApp）
            description: 容器开发规范助手
            trigger: 做个应用
            tools: create_webapp, run_webapp_script, read_webapp_file
            ---

            你是专家……正文指令
            第二行
        """.trimIndent()
        val s = SkillRepository.parseSkillMd(md)!!
        assertEquals("前端开发规范（WebApp）", s.name)
        assertEquals("容器开发规范助手", s.description)
        assertEquals("做个应用", s.triggerPhrase)
        assertTrue(s.promptTemplate.contains("第二行"))
        assertEquals("[\"create_webapp\",\"run_webapp_script\",\"read_webapp_file\"]", s.allowedToolsJson)
    }

    @Test
    fun `缺省字段容错与非法输入`() {
        // 只写必填
        val s = SkillRepository.parseSkillMd("---\nname: 极简\n---\n\n做点事")!!
        assertEquals("", s.triggerPhrase)
        assertEquals("", s.allowedToolsJson)
        // 无 frontmatter / 缺 name / 空正文 → null
        assertNull(SkillRepository.parseSkillMd("没有 frontmatter"))
        assertNull(SkillRepository.parseSkillMd("---\ndescription: 没名\n---\n\n正文"))
        assertNull(SkillRepository.parseSkillMd("---\nname: 空壳\n---\n\n"))
        assertNull(SkillRepository.parseSkillMd("---\nname: 没封口\n\n正文"))
    }

    @Test
    fun `tools 支持中文逗号与引号包裹`() {
        val s = SkillRepository.parseSkillMd(
            "---\nname: t\ntools: \"create_webapp， run_script\"\n---\n\n正文"
        )!!
        assertEquals("[\"create_webapp\",\"run_script\"]", s.allowedToolsJson)
    }
}
