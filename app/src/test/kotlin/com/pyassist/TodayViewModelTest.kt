package com.pyassist

import com.pyassist.ui.today.greetingForHour
import com.pyassist.ui.today.parseActiveGoals
import org.junit.Assert.assertEquals
import org.junit.Test

/** 今日页纯逻辑单测：目标摘要解析与小时问候语。 */
class TodayViewModelTest {

    @Test
    fun `解析活跃目标并统计步骤进度`() {
        val json = """
            [
              {"id":"g1","title":"学 Kotlin","plan":[{"status":"done"},{"status":"pending"}]},
              {"id":"g2","title":"归档目标","status":"archived","plan":[{"status":"done"}]},
              {"id":"g3","title":"","plan":[]}
            ]
        """.trimIndent()
        val goals = parseActiveGoals(json)
        assertEquals(2, goals.size)
        assertEquals("g1", goals[0].id)
        assertEquals("学 Kotlin", goals[0].title)
        assertEquals(1, goals[0].done)
        assertEquals(2, goals[0].total)
        assertEquals("未命名目标", goals[1].title)
        assertEquals(0, goals[1].total)
    }

    @Test
    fun `细化任务优先统计任务进度与任务卡点`() {
        val json = """
            [
              {"id":"g1","title":"英语六级","next_action":"背单词","plan":[
                {"status":"in_progress","blocker":"步骤卡点","tasks":[
                  {"text":"单词","status":"done"},
                  {"text":"阅读","status":"pending","blocker":"题源不够"}
                ]}
              ]}
            ]
        """.trimIndent()
        val goals = parseActiveGoals(json)
        assertEquals(1, goals.size)
        assertEquals(1, goals[0].done)
        assertEquals(2, goals[0].total)
        assertEquals("背单词", goals[0].nextAction)
        assertEquals("题源不够", goals[0].blocker)
    }

    @Test
    fun `损坏 JSON 返回空表`() {
        assertEquals(emptyList<Any>(), parseActiveGoals("not-json"))
    }

    @Test
    fun `按小时返回问候语`() {
        assertEquals("早上好", greetingForHour(7))
        assertEquals("中午好", greetingForHour(12))
        assertEquals("下午好", greetingForHour(15))
        assertEquals("晚上好", greetingForHour(20))
        assertEquals("夜深了", greetingForHour(2))
    }
}
