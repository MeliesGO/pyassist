package com.pyassist

import com.pyassist.data.ActionAudit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行动审计纯逻辑契约（缺口① Step2）：actions/undo_log 解析、撤销态对账（最新回执覆盖）、
 * 可撤销判定（白名单+ref+未成功撤销）、筛选、日界分组。与 pyext/agent.py _journal_ref 双端对齐
 * （kind 集合漂移由 tools/tests/test_agent_journal_ref.py 钉死）。
 */
class ActionAuditTest {

    private fun entry(
        aid: String = "a1", ts: Long = 1000, tool: String = "create_trigger",
        ref: JSONObject? = JSONObject().put("kind", "trigger").put("id", "7")
    ) = ActionAudit.Entry(
        aid, ts, tool, "创建触发器", "1 SCHEDULE", "每日反思",
        ActionAudit.parseRef(ref)
    )

    private fun undo(aid: String, ts: Long, ok: Boolean, error: String = "") =
        ActionAudit.UndoRec(aid, ts, "trigger", "停用触发器", ok, error)

    // ─── 解析 ───

    @Test
    fun `parseEntry 全字段与 ref 解析`() {
        val data = JSONObject()
            .put("aid", "abc123").put("tool", "watch_create").put("label", "创建 Watch")
            .put("brief", "盯电量 device://battery").put("source", "每日反思")
            .put("ref", JSONObject().put("kind", "watch").put("id", "3"))
        val e = ActionAudit.parseEntry(5000, data)
        assertEquals("abc123", e.aid)
        assertEquals(5000, e.ts)
        assertEquals("watch_create", e.tool)
        assertEquals("创建 Watch", e.label)
        assertEquals("盯电量 device://battery", e.brief)
        assertEquals("每日反思", e.source)
        assertEquals(ActionAudit.Ref("watch", "3"), e.ref)
    }

    @Test
    fun `旧格式无 aid 无 ref 降级仅留痕`() {
        val e = ActionAudit.parseEntry(1000, JSONObject().put("tool", "notify").put("brief", "x"))
        assertEquals("", e.aid)
        assertNull(e.ref)
        assertEquals("notify", e.label) // label 缺省回落 tool
        assertFalse(ActionAudit.isUndoable(e, emptyList()))
    }

    @Test
    fun `parseRef 坏行归 null 不炸列表`() {
        assertNull(ActionAudit.parseRef(null))
        assertNull(ActionAudit.parseRef(JSONObject()))
        assertNull(ActionAudit.parseRef(JSONObject().put("kind", "trigger"))) // 缺 id
        assertNull(ActionAudit.parseRef(JSONObject().put("id", "7")))         // 缺 kind
        assertEquals(
            ActionAudit.Ref("ws_file", "shared/a.md", "20261222_101010_123"),
            ActionAudit.parseRef(
                JSONObject().put("kind", "ws_file").put("id", "shared/a.md")
                    .put("snap", "20261222_101010_123")
            )
        )
    }

    @Test
    fun `parseUndo 缺 aid 归 null`() {
        assertNull(ActionAudit.parseUndo(1000, JSONObject().put("ok", true)))
        val r = ActionAudit.parseUndo(
            2000,
            JSONObject().put("aid", "a1").put("kind", "trigger").put("op", "停用触发器")
                .put("ok", false).put("error", "触发器不存在")
        )!!
        assertEquals("a1", r.aid)
        assertFalse(r.ok)
        assertEquals("触发器不存在", r.error)
    }

    // ─── 撤销态对账 ───

    @Test
    fun `无回执为 NONE 成功回执为 DONE`() {
        val e = entry()
        assertEquals(ActionAudit.STATE_NONE, ActionAudit.undoState(e, emptyList()))
        assertEquals(ActionAudit.STATE_DONE, ActionAudit.undoState(e, listOf(undo("a1", 2000, true))))
        // 别的 aid 的回执不影响本条
        assertEquals(ActionAudit.STATE_NONE, ActionAudit.undoState(e, listOf(undo("other", 2000, true))))
    }

    @Test
    fun `同 aid 取最新回执 重试成功覆盖旧失败`() {
        val e = entry()
        val recs = listOf(undo("a1", 2000, false, "被占用"), undo("a1", 3000, true))
        assertEquals(ActionAudit.STATE_DONE, ActionAudit.undoState(e, recs))
        assertEquals("", ActionAudit.undoError(e, recs))
        // 最新是失败 → FAILED + 错误详情
        val recs2 = listOf(undo("a1", 2000, true), undo("a1", 3000, false, "目标不存在"))
        assertEquals(ActionAudit.STATE_FAILED, ActionAudit.undoState(e, recs2))
        assertEquals("目标不存在", ActionAudit.undoError(e, recs2))
    }

    @Test
    fun `旧格式 aid 空恒 NONE 不可撤销`() {
        val e = entry(aid = "")
        assertEquals(ActionAudit.STATE_NONE, ActionAudit.undoState(e, listOf(undo("", 2000, true))))
        assertFalse(ActionAudit.isUndoable(e, listOf(undo("", 2000, true))))
    }

    // ─── 可撤销判定 ───

    @Test
    fun `白名单九族全可撤销 族外仅留痕`() {
        val kinds = listOf("trigger", "watch", "skill", "job", "goal", "followup", "script", "ws_file", "memory")
        assertEquals(kinds.toSet(), ActionAudit.UNDOABLE_KINDS)
        kinds.forEach { k ->
            val e = entry(ref = JSONObject().put("kind", k).put("id", "1"))
            assertTrue("$k 应可撤销", ActionAudit.isUndoable(e, emptyList()))
        }
        listOf("webapp_file", "mcp", "notify", "").forEach { k ->
            val e = entry(ref = JSONObject().put("kind", k).put("id", "1"))
            assertFalse("$k 不应可撤销", ActionAudit.isUndoable(e, emptyList()))
        }
    }

    @Test
    fun `已撤销不再可撤销 失败态允许重试`() {
        val e = entry()
        assertFalse(ActionAudit.isUndoable(e, listOf(undo("a1", 2000, true))))
        assertTrue(ActionAudit.isUndoable(e, listOf(undo("a1", 2000, false, "x"))))
    }

    @Test
    fun `opLabel 停用优先语义`() {
        assertEquals("停用触发器", ActionAudit.opLabel("trigger"))
        assertEquals("停用观察", ActionAudit.opLabel("watch"))
        assertEquals("停用技能", ActionAudit.opLabel("skill"))
        assertEquals("取消任务", ActionAudit.opLabel("job"))
        assertEquals("归档目标", ActionAudit.opLabel("goal"))
        assertEquals("标记已处理", ActionAudit.opLabel("followup"))
        assertEquals("回滚上一版", ActionAudit.opLabel("script"))
        assertEquals("恢复改前快照", ActionAudit.opLabel("ws_file"))
        assertEquals("删除该记忆", ActionAudit.opLabel("memory"))
    }

    // ─── 筛选与分组 ───

    @Test
    fun `筛选 全部_可撤销_已撤销`() {
        val undoable = entry(aid = "a1")
        val done = entry(aid = "a2")
        val plain = entry(aid = "a3", ref = null)
        val all = listOf(undoable, done, plain)
        val undos = listOf(undo("a2", 2000, true))
        assertEquals(all, ActionAudit.applyFilter(all, undos, ActionAudit.FILTER_ALL))
        assertEquals(listOf(undoable), ActionAudit.applyFilter(all, undos, ActionAudit.FILTER_UNDOABLE))
        assertEquals(listOf(done), ActionAudit.applyFilter(all, undos, ActionAudit.FILTER_DONE))
    }

    @Test
    fun `日界分组 天外到新 组内新到旧`() {
        val dayMs = 24L * 60 * 60 * 1000
        val today = ActionAudit.dayStartOf(System.currentTimeMillis())
        val e1 = entry(aid = "x1", ts = today + 3600_000)          // 今天 01:00
        val e2 = entry(aid = "x2", ts = today + 7200_000)          // 今天 02:00
        val e3 = entry(aid = "x3", ts = today - dayMs + 3600_000)  // 昨天 01:00
        val groups = ActionAudit.groupByDay(listOf(e1, e3, e2))
        assertEquals(2, groups.size)
        assertEquals(today, groups[0].first)
        assertEquals(listOf(e2, e1), groups[0].second)
        assertEquals(today - dayMs, groups[1].first)
        assertEquals(listOf(e3), groups[1].second)
        assertEquals(emptyList<Pair<Long, List<ActionAudit.Entry>>>(), ActionAudit.groupByDay(emptyList()))
    }
}