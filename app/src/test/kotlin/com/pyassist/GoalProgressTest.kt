package com.pyassist

import com.pyassist.ui.tools.GoalViewModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** 目标自治 2.0/2.1 纯逻辑单测：字段解析、细分 tasks 与任务证据、旧目标时间线兜底、今日落地摘要与近 7 天活跃统计。 */
class GoalProgressTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun dayStartMs(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(utc).apply {
            set(year, month - 1, day, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun `解析 2_0 字段与步骤证据`() {
        val start = dayStartMs(2026, 12, 20)
        val tsToday = (start / 1000L) + 3600
        val goalObj = JSONObject()
            .put("id", "g1").put("title", "备考").put("detail", "英语六级")
            .put("status", "active").put("created_at", tsToday)
            .put("next_action", "先做一套模考").put("blocker", "等资料")
            .put("plan", JSONArray().put(JSONObject()
                .put("text", "模考").put("status", "in_progress")
                .put("acceptance", "正确率≥70%").put("blocker", "缺真题")
                .put("evidence", JSONArray().put(JSONObject()
                    .put("ts", tsToday).put("kind", "metric")
                    .put("summary", "68%").put("ref", "log#1")))))
            .put("notes", JSONArray())
            .put("timeline", JSONArray()
                .put(JSONObject().put("ts", tsToday).put("type", "step")
                    .put("text", "步骤1 完成：模考").put("action", "done").put("step_index", 0))
                .put(JSONObject().put("ts", tsToday).put("type", "evidence")
                    .put("text", "步骤1 证据[metric]：68%").put("action", "metric")))
        val goals = GoalViewModel.parseGoalsJson(JSONArray().put(goalObj).toString())
        assertEquals(1, goals.size)
        val g = goals[0]
        assertEquals("先做一套模考", g.nextAction)
        assertEquals("等资料", g.blocker)
        assertEquals("正确率≥70%", g.plan[0].acceptance)
        assertEquals("缺真题", g.plan[0].blocker)
        assertEquals(1, g.plan[0].evidence.size)
        assertEquals("metric", g.plan[0].evidence[0].kind)
        assertEquals("68%", g.plan[0].evidence[0].summary)
        assertEquals("done", g.timeline[0].action)
        assertEquals(2, g.timeline.size)

        val summary = GoalViewModel.dailySummary(g, start + 12 * 3600 * 1000L, utc)
        assertEquals(1, summary.doneSteps)
        assertEquals(1, summary.evidenceCount)
    }

    @Test
    fun `旧目标缺 timeline 用 notes 兜底且字段有默认值`() {
        val json = """
            [
              {"id":"g_old","title":"旧目标","status":"active","created_at":100,
               "plan":[{"text":"旧步骤","status":"pending"}],
               "notes":[{"ts":120,"text":"旧备注"}]},
              {"id":"","title":"无id应忽略"}
            ]
        """.trimIndent()
        val goals = GoalViewModel.parseGoalsJson(json)
        assertEquals(1, goals.size)
        val g = goals[0]
        assertEquals("", g.nextAction)
        assertEquals("", g.blocker)
        assertEquals("", g.plan[0].acceptance)
        assertTrue(g.plan[0].evidence.isEmpty())
        assertTrue(g.plan[0].tasks.isEmpty())
        assertEquals(1, g.timeline.size)
        assertEquals("note", g.timeline[0].type)
        assertEquals("旧备注", g.timeline[0].text)
    }

    @Test
    fun `新建目标输入支持缩进细分任务`() {
        val plan = GoalViewModel.buildPlan(
            """
            打底期｜完成基础课
              单词 20 个｜正确率≥70%｜2026-12-21
              - 阅读 2 篇｜全对
            冲刺期
                模考｜正确率≥75%｜12-28
            """.trimIndent()
        )
        assertEquals(2, plan.length())
        val s0 = plan.getJSONObject(0)
        assertEquals("打底期", s0.getString("text"))
        assertEquals("完成基础课", s0.getString("acceptance"))
        val t0 = s0.getJSONArray("tasks")
        assertEquals(2, t0.length())
        assertEquals("单词 20 个", t0.getJSONObject(0).getString("text"))
        assertEquals("正确率≥70%", t0.getJSONObject(0).getString("acceptance"))
        assertEquals("2026-12-21", t0.getJSONObject(0).getString("due"))
        assertEquals("阅读 2 篇", t0.getJSONObject(1).getString("text"))
        assertEquals("全对", t0.getJSONObject(1).getString("acceptance"))
        val s1 = plan.getJSONObject(1)
        assertEquals("冲刺期", s1.getString("text"))
        assertEquals(1, s1.getJSONArray("tasks").length())
        assertEquals("12-28", s1.getJSONArray("tasks").getJSONObject(0).getString("due"))
    }

    @Test
    fun `解析细分 tasks 并统计任务完成与任务证据`() {
        val start = dayStartMs(2026, 12, 20)
        val tsToday = (start / 1000L) + 3600
        val goalObj = JSONObject()
            .put("id", "g2").put("title", "英语六级").put("status", "active")
            .put("plan", JSONArray().put(JSONObject()
                .put("text", "打底期").put("status", "in_progress")
                .put("tasks", JSONArray()
                    .put(JSONObject().put("text", "单词20个").put("status", "done")
                        .put("acceptance", "正确率≥70%").put("due", "2026-12-21")
                        .put("evidence", JSONArray().put(JSONObject()
                            .put("ts", tsToday).put("kind", "metric")
                            .put("summary", "8/10").put("ref", "run#1"))))
                    .put(JSONObject().put("text", "阅读2篇").put("status", "in_progress")
                        .put("blocker", "题源不够")))))
            .put("timeline", JSONArray()
                .put(JSONObject().put("ts", tsToday).put("type", "task")
                    .put("text", "任务1.1 完成：单词20个").put("action", "done")
                    .put("step_index", 0).put("task_index", 0))
                .put(JSONObject().put("ts", tsToday).put("type", "task")
                    .put("text", "任务1.2 开始：阅读2篇").put("action", "in_progress")))
        val g = GoalViewModel.parseGoalsJson(JSONArray().put(goalObj).toString())[0]
        assertEquals(2, g.plan[0].tasks.size)
        val t0 = g.plan[0].tasks[0]
        assertEquals("done", t0.status)
        assertEquals("正确率≥70%", t0.acceptance)
        assertEquals("2026-12-21", t0.due)
        assertEquals(1, t0.evidence.size)
        assertEquals("8/10", t0.evidence[0].summary)
        assertEquals("题源不够", g.plan[0].tasks[1].blocker)

        val s = GoalViewModel.dailySummary(g, start + 12 * 3600 * 1000L, utc)
        assertEquals(0, s.doneSteps)
        assertEquals(1, s.doneTasks)
        assertEquals(1, s.evidenceCount)
    }

    @Test
    fun `今日摘要只统计本地自然日内的事件与证据`() {
        val start = dayStartMs(2026, 12, 20)
        val tsToday = (start / 1000L) + 3600
        val tsYesterday = (start / 1000L) - 3600
        val goalObj = JSONObject()
            .put("id", "g1").put("title", "t").put("status", "active")
            .put("plan", JSONArray()
                .put(JSONObject().put("text", "a").put("status", "done")
                    .put("evidence", JSONArray()
                        .put(JSONObject().put("ts", tsToday).put("summary", "今日证据"))
                        .put(JSONObject().put("ts", tsYesterday).put("summary", "昨日证据"))))
                .put(JSONObject().put("text", "b").put("status", "done")
                    .put("evidence", JSONArray().put(JSONObject()
                        .put("ts", tsToday).put("summary", "今日证据2")))))
            .put("timeline", JSONArray()
                .put(JSONObject().put("ts", tsToday).put("type", "step").put("text", "今天完成").put("action", "done"))
                .put(JSONObject().put("ts", tsYesterday).put("type", "step").put("text", "昨天完成").put("action", "done"))
                .put(JSONObject().put("ts", tsToday).put("type", "step").put("text", "今天开始").put("action", "in_progress")))
        val g = GoalViewModel.parseGoalsJson(JSONArray().put(goalObj).toString())[0]
        val s = GoalViewModel.dailySummary(g, start + 12 * 3600 * 1000L, utc)
        assertEquals(1, s.doneSteps)
        assertEquals(2, s.evidenceCount)
    }

    @Test
    fun `近 7 天活跃按天分桶且旧于 7 天不计`() {
        val start = dayStartMs(2026, 12, 20)
        fun sec(daysAgo: Int, hour: Int = 10): Long {
            val cal = Calendar.getInstance(utc).apply {
                timeInMillis = start
                add(Calendar.DAY_OF_YEAR, -daysAgo)
                set(Calendar.HOUR_OF_DAY, hour)
            }
            return cal.timeInMillis / 1000L
        }
        val goalObj = JSONObject()
            .put("id", "g1").put("title", "t").put("status", "active")
            .put("timeline", JSONArray()
                .put(JSONObject().put("ts", sec(0)).put("type", "evidence").put("text", "今天"))
                .put(JSONObject().put("ts", sec(2)).put("type", "note").put("text", "两天前"))
                .put(JSONObject().put("ts", sec(2, 11)).put("type", "note").put("text", "两天前2"))
                .put(JSONObject().put("ts", sec(6)).put("type", "step").put("text", "六天前"))
                .put(JSONObject().put("ts", sec(7)).put("type", "step").put("text", "七天前不计")))
        val g = GoalViewModel.parseGoalsJson(JSONArray().put(goalObj).toString())[0]
        assertEquals(listOf(1, 0, 0, 0, 2, 0, 1), GoalViewModel.weeklyActivity(g, start + 12 * 3600 * 1000L, utc))
    }
}
