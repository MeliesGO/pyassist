package com.pyassist

import com.pyassist.data.db.SkillEntity
import com.pyassist.trigger.voice.SkillTriggerMatch
import com.pyassist.trigger.voice.VoiceCommandDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 技能触发词匹配加固（B3/B4 评审修复，P1 批 2）纯函数用例：
 * 否定/疑问过滤 / 中文子串保留 / 最长优先 / 空触发词跳过；
 * B4 顺序（技能拦截先于本地快速意图）由 tools/tests/test_voice_skill_gate.py 源码级钉死。
 */
class SkillTriggerMatchTest {

    private fun skill(name: String, trigger: String) =
        SkillEntity(name = name, triggerPhrase = trigger, promptTemplate = "模板")

    @Test
    fun `否定句整单跳过技能拦截`() {
        val skills = listOf(skill("打卡", "打卡"))
        assertNull(SkillTriggerMatch.pick(skills, "我不要打卡了"))
        assertNull(SkillTriggerMatch.pick(skills, "别打卡了"))
        assertNull(SkillTriggerMatch.pick(skills, "不用打卡"))
        assertNull(SkillTriggerMatch.pick(skills, "取消打卡"))
    }

    @Test
    fun `疑问句整单跳过技能拦截`() {
        val skills = listOf(skill("打卡", "打卡"))
        assertNull(SkillTriggerMatch.pick(skills, "打卡怎么用"))
        assertNull(SkillTriggerMatch.pick(skills, "为什么要打卡"))
    }

    @Test
    fun `正常指令中文子串命中`() {
        val skills = listOf(skill("打卡", "打卡"))
        assertEquals("打卡", SkillTriggerMatch.pick(skills, "我要打卡")?.name)
        assertEquals("打卡", SkillTriggerMatch.pick(skills, "打卡")?.name)
        assertEquals("打卡", SkillTriggerMatch.pick(skills, "帮我打卡一下")?.name)
    }

    @Test
    fun `最长触发词优先防短词抢跑`() {
        val skills = listOf(skill("打卡", "打卡"), skill("上班打卡", "上班打卡"))
        assertEquals("上班打卡", SkillTriggerMatch.pick(skills, "我要去上班打卡")?.name)
    }

    @Test
    fun `空触发词不参与匹配`() {
        val skills = listOf(skill("无触发词", ""))
        assertNull(SkillTriggerMatch.pick(skills, "我要打卡"))
    }

    @Test
    fun `无命中返回空`() {
        val skills = listOf(skill("打卡", "打卡"))
        assertNull(SkillTriggerMatch.pick(skills, "今天天气怎么样"))
    }

    @Test
    fun `本地停止词含否定标记天然不被技能遮蔽`() {
        // B4 技能前置后，「别跑了/别说了」含「别」被过滤 → 回落本地快速停止（安全出口不破）
        val skills = listOf(skill("跑步提醒", "跑"))
        assertNull(SkillTriggerMatch.pick(skills, "别跑了"))
        assertTrue(SkillTriggerMatch.isBlocked("别跑了"))
    }
}

/**
 * B1：本地快速停止词表扩充（「停掉它/别跑了」本地停止，不绕道 agent）。
 */
class VoiceLocalStopWordsTest {

    @Test
    fun `停止词表覆盖常见说法`() {
        for (w in listOf(
            "停止", "停", "停掉", "停下", "停一下",
            "别说了", "别做了", "别跑了", "别干了", "闭嘴",
            "停止任务", "取消任务", "stop"
        )) {
            assertTrue("停止词表缺 $w", w in VoiceCommandDispatcher.LOCAL_STOP_WORDS)
        }
    }

    @Test
    fun `词表不含空串防整词匹配误伤`() {
        assertTrue(VoiceCommandDispatcher.LOCAL_STOP_WORDS.all { it.isNotBlank() })
    }
}
