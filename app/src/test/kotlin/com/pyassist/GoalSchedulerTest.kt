package com.pyassist

import com.pyassist.trigger.reflect.GoalScheduler
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GoalScheduler 每日推进精选（P2-11 自主面回收闸）纯逻辑用例：
 * 新鲜目标每日进 / 长期无进展降频仅周一 / 上限 6 / 最近活跃优先、无进展最久未动优先。
 * 与 pyext/goals.daily_pick 双端同构（tools/tests/test_goals.py 镜像同规则用例）。
 */
class GoalSchedulerTest {

    private val now = 1_800_000_000L  // 固定「现在」（秒）

    private fun goal(id: String, createdAgoSec: Long, noteAgoSec: Long? = null): JSONObject {
        val g = JSONObject()
            .put("id", id).put("title", "目标$id").put("status", "active")
            .put("created_at", now - createdAgoSec)
        if (noteAgoSec != null) {
            g.put("notes", JSONArray().put(JSONObject().put("ts", now - noteAgoSec).put("text", "x")))
        }
        return g
    }

    private fun arr(vararg goals: JSONObject) = JSONArray().apply { goals.forEach { put(it) } }
    private fun ids(list: List<JSONObject>) = list.map { it.getString("id") }

    @Test
    fun `新鲜目标工作日也进清单`() {
        val picked = GoalScheduler.selectDaily(arr(goal("a", 2 * 86400L)), now, monday = false)
        assertEquals(listOf("a"), ids(picked))
    }

    @Test
    fun `长期无进展工作日降频轮空`() {
        val picked = GoalScheduler.selectDaily(arr(goal("s", 30 * 86400L)), now, monday = false)
        assertTrue(picked.isEmpty())
    }

    @Test
    fun `长期无进展周一进清单`() {
        val picked = GoalScheduler.selectDaily(arr(goal("s", 30 * 86400L)), now, monday = true)
        assertEquals(listOf("s"), ids(picked))
    }

    @Test
    fun `14 天边界达到即判无进展`() {
        assertTrue(GoalScheduler.isStale(goal("b", 14 * 86400L), now))
        assertFalse(GoalScheduler.isStale(goal("f", 14 * 86400L - 3600), now))
    }

    @Test
    fun `近期备注刷新活跃度`() {
        assertFalse(GoalScheduler.isStale(goal("n", 30 * 86400L, noteAgoSec = 3 * 86400L), now))
    }

    @Test
    fun `时间线证据刷新活跃度`() {
        val g = JSONObject()
            .put("id", "e").put("title", "目标e").put("status", "active")
            .put("created_at", now - 30 * 86400L)
            .put("timeline", JSONArray().put(JSONObject().put("ts", now - 3 * 86400L)
                .put("type", "evidence").put("text", "证据")))
        assertFalse(GoalScheduler.isStale(g, now))
        assertTrue(GoalScheduler.lastActivitySec(g) == now - 3 * 86400L)
    }

    @Test
    fun `精选上限 6 且最近活跃优先`() {
        val gs = (1..8).map { goal("f$it", it * 86400L) }.toTypedArray()  // f1 最活跃
        val picked = GoalScheduler.selectDaily(arr(*gs), now, monday = false)
        assertEquals(listOf("f1", "f2", "f3", "f4", "f5", "f6"), ids(picked))
    }

    @Test
    fun `周一无进展目标排在新鲜目标之后且最久未动优先`() {
        val picked = GoalScheduler.selectDaily(
            arr(
                goal("fresh", 1 * 86400L),
                goal("s20", 20 * 86400L),
                goal("s40", 40 * 86400L),
                goal("s30", 30 * 86400L)
            ), now, monday = true
        )
        assertEquals(listOf("fresh", "s40", "s30", "s20"), ids(picked))
    }

    // ─── N3 目标自治闭环：白名单边界 ───

    @Test
    fun `晨间白名单持有排队面`() {
        assertTrue(GoalScheduler.GOAL_TOOLS.containsAll(listOf("job_enqueue", "job_list", "job_cancel")))
        assertTrue("晨间允许播报", GoalScheduler.GOAL_TOOLS.contains("notify"))
    }

    @Test
    fun `白天白名单不含队列与播报面`() {
        // 自繁殖链总量闸：白天任务不得再排队（只有晨间一次入口可排）；白天不 notify 打扰
        for (tool in listOf("job_enqueue", "job_list", "job_cancel", "notify")) {
            assertFalse("DAY_TOOLS 不得含 $tool", GoalScheduler.DAY_TOOLS.contains(tool))
        }
    }

    @Test
    fun `白天白名单保留目标写面与提案出口`() {
        assertTrue(
            GoalScheduler.DAY_TOOLS.containsAll(
                listOf("goal_list", "goal_update", "goal_archive", "submit_proposal", "run_script")
            )
        )
        // 白天白名单必须是晨间白名单的真子集（能力不越权）
        assertTrue(GoalScheduler.GOAL_TOOLS.containsAll(GoalScheduler.DAY_TOOLS))
    }
}
