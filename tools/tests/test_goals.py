# test_goals.py —— 目标引擎注册表（pyext/goals.py）契约用例。
# 钉住：立项/计划整表替换/步骤状态/备注 cap/归档；HOME 隔离不碰真机。
# P2-11 自主面回收闸：活跃目标硬上限/同名近重复转 update/每日推进精选与降频。
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-goals-")

from pyext import goals  # noqa: E402


class TestGoals(unittest.TestCase):

    def test_add_and_list_active(self):
        r = goals.add("两个月行测上70", detail="模考为准", steps=["每天看正确率", "每周整错题", "月底模考"])
        self.assertTrue(r["ok"])
        g = r["goal"]
        self.assertTrue(g["id"].startswith("g_"))
        self.assertEqual(3, len(g["plan"]))
        self.assertEqual("pending", g["plan"][0]["status"])
        self.assertEqual([g["id"]], [x["id"] for x in goals.list_active()])
        self.assertEqual(g["id"], goals.get(g["id"])["id"])

    def test_add_requires_title(self):
        self.assertFalse(goals.add("")["ok"])

    def test_set_plan_and_update_step(self):
        gid = goals.add("t", steps=["a", "b"])["goal"]["id"]
        r = goals.update_step(gid, 0, "in_progress")
        self.assertTrue(r["ok"])
        self.assertEqual("in_progress", goals.get(gid)["plan"][0]["status"])
        self.assertFalse(goals.update_step(gid, 5, "done")["ok"])  # 越界
        self.assertFalse(goals.update_step(gid, 0, "bad")["ok"])   # 非法状态
        r2 = goals.set_plan(gid, [{"text": "新步骤", "status": "done"}, {"text": " ", "status": "pending"}])
        self.assertTrue(r2["ok"])
        self.assertEqual(1, len(goals.get(gid)["plan"]))  # 空文本被过滤
        self.assertFalse(goals.set_plan(gid, [])["ok"])

    def test_append_note_cap(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        for i in range(25):
            goals.append_note(gid, "进展 %d" % i)
        notes = goals.get(gid)["notes"]
        self.assertEqual(20, len(notes))
        self.assertEqual("进展 24", notes[-1]["text"])
        self.assertEqual("进展 5", notes[0]["text"])  # 最旧的被挤出
        self.assertFalse(goals.append_note(gid, "  ")["ok"])

    def test_archive(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        r = goals.archive(gid, done=True)
        self.assertTrue(r["ok"])
        # 该 id 不再出现在活跃清单（其他用例建的目标不受影响）
        self.assertNotIn(gid, [g["id"] for g in goals.list_active()])
        self.assertEqual("archived_done", goals.get(gid)["status"])
        self.assertGreater(goals.get(gid)["archived_at"], 0)

    def test_missing_goal(self):
        self.assertFalse(goals.update_step("g_none", 0, "done")["ok"])
        self.assertIsNone(goals.get("g_none"))


class _HomeIsolated(unittest.TestCase):
    """每个用例独立 HOME：goals.json 不落模块级共享目录，用例间互不污染。"""

    def setUp(self):
        self._old_home = os.environ["HOME"]
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-goals-gate-")

    def tearDown(self):
        os.environ["HOME"] = self._old_home


class TestGoalCap(_HomeIsolated):
    """自主面回收闸：活跃目标硬上限 + 同名/近重复转 update。"""

    def test_active_cap_blocks_new_and_guides_archive(self):
        for i in range(goals.ACTIVE_CAP):
            r = goals.add("目标%d" % i)
            self.assertTrue(r["ok"], "第 %d 个目标应能立" % i)
        r = goals.add("溢出目标")
        self.assertFalse(r["ok"])
        self.assertIn("上限", r["error"])
        self.assertIn("归档", r["error"])
        # 归档一个不占用上限后即可再立
        goals.archive(goals.list_active()[0]["id"])
        self.assertTrue(goals.add("新目标")["ok"])

    def test_dup_title_merges_instead_of_add(self):
        g1 = goals.add("健身", detail="减脂", steps=["跑步"])["goal"]
        r = goals.add(" 健 身 ", detail="每周三次", steps=["跑步", "游泳"])
        self.assertTrue(r["ok"])
        self.assertTrue(r.get("merged"))
        self.assertEqual(g1["id"], r["goal"]["id"])
        self.assertEqual(1, len(goals.list_active()))  # 未新增
        g = goals.get(g1["id"])
        self.assertEqual("每周三次", g["detail"])              # detail 覆盖
        self.assertEqual(["跑步", "游泳"], [s["text"] for s in g["plan"]])  # 计划整表替换

    def test_near_dup_containment_merges(self):
        g1 = goals.add("两个月行测上70")["goal"]
        r = goals.add("行测上70")
        self.assertTrue(r.get("merged"))
        self.assertEqual(g1["id"], r["goal"]["id"])
        self.assertEqual(1, len(goals.list_active()))

    def test_merge_without_steps_keeps_plan(self):
        g1 = goals.add("背单词", steps=["每天50个"])["goal"]
        r = goals.add("背单词", detail="六级")
        self.assertTrue(r.get("merged"))
        g = goals.get(g1["id"])
        self.assertEqual(["每天50个"], [s["text"] for s in g["plan"]])  # 未给 steps 不动计划
        self.assertEqual("六级", g["detail"])

    def test_merge_bypasses_cap(self):
        goals.add("健身")
        for i in range(goals.ACTIVE_CAP - 1):
            goals.add("占位%d" % i)
        self.assertEqual(goals.ACTIVE_CAP, len(goals.list_active()))
        r = goals.add("健身", detail="已满员但同名合并")  # 转 update 不受上限拦
        self.assertTrue(r["ok"])
        self.assertTrue(r.get("merged"))
        self.assertEqual(goals.ACTIVE_CAP, len(goals.list_active()))

    def test_archived_same_title_allows_new(self):
        g1 = goals.add("旧目标")["goal"]
        goals.archive(g1["id"])
        r = goals.add("旧目标")
        self.assertTrue(r["ok"])
        self.assertNotEqual(g1["id"], r["goal"]["id"])
        self.assertFalse(r.get("merged", False))
        self.assertEqual([r["goal"]["id"]], [g["id"] for g in goals.list_active()])


class TestGoalEvidenceLoop(_HomeIsolated):
    """目标自治 2.0：验收标准/步骤证据/卡点/下一步/时间线与旧目标向前兼容。"""

    def test_add_binds_acceptance_from_text_and_dict(self):
        r = goals.add("行测冲刺", steps=["周末模考｜正确率≥70%", {"text": "整错题", "acceptance": "错题本清零"}])
        self.assertTrue(r["ok"])
        plan = goals.get(r["goal"]["id"])["plan"]
        self.assertEqual("周末模考", plan[0]["text"])
        self.assertEqual("正确率≥70%", plan[0]["acceptance"])
        self.assertEqual("错题本清零", plan[1]["acceptance"])
        self.assertEqual([], plan[0]["evidence"])
        self.assertEqual("", plan[0]["blocker"])
        self.assertEqual("", r["goal"]["next_action"])
        self.assertEqual("", r["goal"]["blocker"])
        self.assertTrue(any(e["type"] == "create" for e in r["goal"]["timeline"]))

    def test_record_evidence_auto_progresses_and_timeline(self):
        gid = goals.add("背词", steps=["每天 50 个｜连续 7 天打卡截图"])["goal"]["id"]
        r = goals.record_evidence(gid, 0, "metric", "今日 50/50，连续 3 天", "打卡截图 day3.png")
        self.assertTrue(r["ok"])
        g = goals.get(gid)
        step = g["plan"][0]
        self.assertEqual("in_progress", step["status"])  # pending 有证据自动开跑
        self.assertEqual(1, len(step["evidence"]))
        ev = step["evidence"][0]
        self.assertEqual("metric", ev["kind"])
        self.assertEqual("今日 50/50，连续 3 天", ev["summary"])
        self.assertEqual("打卡截图 day3.png", ev["ref"])
        self.assertTrue(any(e["type"] == "evidence" and "步骤1 证据[metric]" in e["text"] for e in g["timeline"]))
        self.assertFalse(goals.record_evidence(gid, 0, "metric", "  ")["ok"])
        self.assertFalse(goals.record_evidence(gid, 5, "metric", "越界")["ok"])

    def test_evidence_cap_per_step_keeps_latest(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        for i in range(12):
            self.assertTrue(goals.record_evidence(gid, 0, "run", "证据 %d" % i)["ok"])
        ev = goals.get(gid)["plan"][0]["evidence"]
        self.assertEqual(goals._STEP_EVIDENCE_CAP, len(ev))
        self.assertEqual("证据 11", ev[-1]["summary"])
        self.assertEqual("证据 4", ev[0]["summary"])

    def test_done_clears_step_blocker_and_marks_timeline_action(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        self.assertTrue(goals.set_blocker(gid, "等报名开放", 0)["ok"])
        self.assertEqual("等报名开放", goals.get(gid)["plan"][0]["blocker"])
        r = goals.update_step(gid, 0, "done")
        self.assertTrue(r["ok"])
        g = goals.get(gid)
        self.assertEqual("", g["plan"][0]["blocker"])
        done_events = [e for e in g["timeline"] if e.get("type") == "step" and e.get("action") == "done"]
        self.assertEqual(1, len(done_events))
        self.assertEqual(0, done_events[0]["step_index"])

    def test_acceptance_blocker_next_action_setters(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        self.assertTrue(goals.set_acceptance(gid, 0, "输出≥3 条结论")["ok"])
        self.assertEqual("输出≥3 条结论", goals.get(gid)["plan"][0]["acceptance"])
        self.assertTrue(goals.set_blocker(gid, "缺教材链接")["ok"])
        self.assertEqual("缺教材链接", goals.get(gid)["blocker"])
        self.assertTrue(goals.set_next_action(gid, "先补第 1 章")["ok"])
        g = goals.get(gid)
        self.assertEqual("先补第 1 章", g["next_action"])
        self.assertGreater(g["next_action_at"], 0)
        self.assertTrue(goals.set_blocker(gid, "")["ok"])
        self.assertTrue(goals.set_next_action(gid, "")["ok"])
        g = goals.get(gid)
        self.assertEqual("", g["blocker"])
        self.assertEqual("", g["next_action"])
        self.assertEqual(0, g["next_action_at"])
        self.assertFalse(goals.set_acceptance(gid, 9, "x")["ok"])

    def test_set_plan_preserves_evidence_and_acceptance_for_same_text(self):
        gid = goals.add("t", steps=["a｜标准A", "b"])["goal"]["id"]
        goals.record_evidence(gid, 0, "query", "查到 10 条", "query_data:x")
        goals.set_blocker(gid, "卡点A", 0)
        r = goals.set_plan(gid, [{"text": "a"}, {"text": "c", "acceptance": "标准C"}])
        self.assertTrue(r["ok"])
        plan = goals.get(gid)["plan"]
        self.assertEqual("标准A", plan[0]["acceptance"])
        self.assertEqual(1, len(plan[0]["evidence"]))
        self.assertEqual("卡点A", plan[0]["blocker"])
        self.assertEqual("标准C", plan[1]["acceptance"])

    def test_old_goal_shape_backfill_and_evidence_refreshes_stale(self):
        from pyext import statestore
        now = int(time.time())
        old = {"id": "g_old", "title": "旧目标", "detail": "", "status": "active",
               "plan": [{"text": "旧步骤", "status": "pending"}],
               "notes": [{"ts": now - 30 * 86400, "text": "旧备注"}],
               "created_at": now - 30 * 86400, "archived_at": 0}
        statestore.put_json("goals", [old])
        g = goals.get("g_old")
        self.assertEqual("", g["plan"][0]["acceptance"])
        self.assertEqual([], g["plan"][0]["evidence"])
        self.assertEqual("", g["next_action"])
        self.assertTrue(any(e["type"] == "note" for e in g["timeline"]))
        self.assertTrue(goals.is_stale(g, now=now))
        goals.record_evidence("g_old", 0, "run", "重新跑通", "log#1")
        self.assertFalse(goals.is_stale(goals.get("g_old"), now=now))

    def test_timeline_capped(self):
        gid = goals.add("t", steps=["a"])["goal"]["id"]
        for i in range(goals._TIMELINE_CAP + 20):
            goals.append_note(gid, "n%d" % i)
        self.assertEqual(goals._TIMELINE_CAP, len(goals.get(gid)["timeline"]))


class TestGoalTasks(unittest.TestCase):
    """目标自治 2.1 细分颗粒度：步骤下 tasks 细化任务（due/验收/证据/卡点）与步骤状态自动汇总。"""

    def setUp(self):
        self._old_home = os.environ["HOME"]
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-goals-tasks-")

    def tearDown(self):
        os.environ["HOME"] = self._old_home

    def test_add_supports_dict_steps_with_tasks_and_due(self):
        r = goals.add("省考冲刺", steps=[{
            "text": "打底期｜完成基础课",
            "tasks": [
                {"text": "言语理解 10 题", "acceptance": "正确率≥70%", "due": "2026-12-21"},
                "判断推理 10 题｜全对",
            ],
        }])
        self.assertTrue(r["ok"])
        step = r["goal"]["plan"][0]
        self.assertEqual("完成基础课", step["acceptance"])
        self.assertEqual(2, len(step["tasks"]))
        t0, t1 = step["tasks"]
        self.assertEqual("言语理解 10 题", t0["text"])
        self.assertEqual("正确率≥70%", t0["acceptance"])
        self.assertEqual("2026-12-21", t0["due"])
        self.assertEqual("pending", t0["status"])
        self.assertEqual([], t0["evidence"])
        self.assertEqual("判断推理 10 题", t1["text"])
        self.assertEqual("全对", t1["acceptance"])
        self.assertEqual("", t1["due"])

    def test_task_evidence_updates_step_rollup_and_clears_blockers(self):
        gid = goals.add("省考冲刺", steps=[{
            "text": "打底期",
            "tasks": ["言语 10 题｜正确率≥70%", "判断 10 题｜全对"],
        }])["goal"]["id"]
        self.assertTrue(goals.record_task_evidence(
            gid, 0, 0, "metric", "8/10=80%", "run#1"
        )["ok"])
        g = goals.get(gid)
        step = g["plan"][0]
        t0 = step["tasks"][0]
        self.assertEqual("in_progress", t0["status"])
        self.assertEqual("in_progress", step["status"])
        self.assertEqual("metric", t0["evidence"][0]["kind"])
        self.assertTrue(any(e["type"] == "task" and e.get("task_index") == 0 for e in g["timeline"]))
        self.assertTrue(any(e["type"] == "evidence" and "任务1.1 证据[metric]" in e["text"]
                            for e in g["timeline"]))
        self.assertTrue(goals.set_task_blocker(gid, 0, 0, "题源不够")["ok"])
        self.assertEqual("题源不够", goals.get(gid)["plan"][0]["tasks"][0]["blocker"])
        self.assertTrue(goals.update_task(gid, 0, 0, "done")["ok"])
        g = goals.get(gid)
        self.assertEqual("", g["plan"][0]["tasks"][0]["blocker"])
        self.assertEqual("in_progress", g["plan"][0]["status"])  # 任务2仍 pending
        self.assertTrue(goals.record_task_evidence(gid, 0, 1, "metric", "10/10")["ok"])
        self.assertTrue(goals.update_task(gid, 0, 1, "done")["ok"])
        g = goals.get(gid)
        self.assertEqual("done", g["plan"][0]["status"])
        self.assertTrue(any(e["type"] == "step" and e.get("action") == "done" for e in g["timeline"]))
        self.assertEqual(2, len([e for e in g["timeline"]
                                 if e["type"] == "task" and e.get("action") == "done"]))

    def test_set_tasks_preserves_progress_and_add_tasks_dedupes(self):
        gid = goals.add("t", steps=[{"text": "阶段", "tasks": ["a", "b"]}])["goal"]["id"]
        goals.record_task_evidence(gid, 0, 0, "query", "已有 8 条", "query:x")
        goals.set_task_blocker(gid, 0, 0, "等资料")
        r = goals.set_tasks(gid, 0, [{"text": "a"}, {"text": "c", "due": "12-22"}])
        self.assertTrue(r["ok"])
        tasks = goals.get(gid)["plan"][0]["tasks"]
        self.assertEqual(["a", "c"], [t["text"] for t in tasks])
        self.assertEqual(1, len(tasks[0]["evidence"]))
        self.assertEqual("等资料", tasks[0]["blocker"])
        self.assertEqual("12-22", tasks[1]["due"])
        self.assertTrue(goals.add_tasks(gid, 0, ["c", "d｜验收D"])["ok"])
        tasks = goals.get(gid)["plan"][0]["tasks"]
        self.assertEqual(["a", "c", "d"], [t["text"] for t in tasks])
        self.assertEqual("验收D", tasks[2]["acceptance"])
        dup = goals.add_tasks(gid, 0, ["a"])
        self.assertFalse(dup["ok"])
        self.assertIn("没有新增", dup["error"])

    def test_step_with_tasks_rejects_step_level_status_and_bounds(self):
        gid = goals.add("t", steps=[{"text": "阶段", "tasks": ["a"]}])["goal"]["id"]
        denied = goals.update_step(gid, 0, "done")
        self.assertFalse(denied["ok"])
        self.assertIn("task_index", denied["error"])
        self.assertFalse(goals.update_task(gid, 0, 5, "done")["ok"])
        self.assertFalse(goals.update_task(gid, 3, 0, "done")["ok"])
        self.assertFalse(goals.set_tasks(gid, 0, [])["ok"])
        self.assertTrue(goals.set_task_acceptance(gid, 0, 0, "输出≥2 条")["ok"])

    def test_set_plan_preserves_tasks_for_same_text(self):
        gid = goals.add("t", steps=[{"text": "阶段", "tasks": ["a"]}])["goal"]["id"]
        goals.record_task_evidence(gid, 0, 0, "metric", "5/5")
        r = goals.set_plan(gid, [{"text": "阶段", "acceptance": "阶段验收"}, "新阶段"])
        self.assertTrue(r["ok"])
        plan = goals.get(gid)["plan"]
        self.assertEqual(1, len(plan[0]["tasks"]))
        self.assertEqual(1, len(plan[0]["tasks"][0]["evidence"]))
        self.assertEqual("阶段验收", plan[0]["acceptance"])
        self.assertEqual([], plan[1]["tasks"])


class TestDailyPick(unittest.TestCase):
    """每日推进精选（daily_pick）：新鲜每日进 / 长期无进展仅周一 / 上限 6 / 排序规则。"""

    MONDAY = int(time.mktime((2026, 9, 21, 8, 0, 0, 0, 0, -1)))   # tm_wday == 0
    TUESDAY = int(time.mktime((2026, 9, 15, 8, 0, 0, 0, 0, -1)))  # tm_wday == 1
    DAY = 86400

    @staticmethod
    def _g(gid, now, age_days, note_age_days=None, status="active"):
        g = {"id": gid, "title": "目标%s" % gid, "detail": "", "status": status,
             "plan": [], "notes": [], "created_at": now - age_days * TestDailyPick.DAY,
             "archived_at": 0}
        if note_age_days is not None:
            g["notes"] = [{"ts": now - note_age_days * TestDailyPick.DAY, "text": "x"}]
        return g

    def _ids(self, picked):
        return [g["id"] for g in picked]

    def test_fresh_goal_picked_on_weekday(self):
        picked = goals.daily_pick([self._g("a", self.TUESDAY, 2)], now=self.TUESDAY)
        self.assertEqual(["a"], self._ids(picked))

    def test_stale_goal_skipped_on_weekday(self):
        picked = goals.daily_pick([self._g("s", self.TUESDAY, 30)], now=self.TUESDAY)
        self.assertEqual([], self._ids(picked))

    def test_stale_goal_picked_on_monday(self):
        picked = goals.daily_pick([self._g("s", self.MONDAY, 30)], now=self.MONDAY)
        self.assertEqual(["s"], self._ids(picked))

    def test_stale_boundary_14_days(self):
        at_boundary = self._g("b", self.TUESDAY, 14)         # 恰好 14 天 = 无进展
        just_fresh = self._g("f", self.TUESDAY, 14, note_age_days=13)  # 13 天前有备注 = 新鲜
        self.assertTrue(goals.is_stale(at_boundary, now=self.TUESDAY))
        self.assertFalse(goals.is_stale(just_fresh, now=self.TUESDAY))

    def test_recent_note_refreshes_activity(self):
        g = self._g("n", self.TUESDAY, 30, note_age_days=3)  # 建得早但 3 天前有进展
        self.assertFalse(goals.is_stale(g, now=self.TUESDAY))

    def test_cap_and_recent_first_order(self):
        gs = [self._g("f%d" % i, self.TUESDAY, i) for i in range(1, 9)]  # 8 个新鲜，f1 最活跃
        picked = goals.daily_pick(gs, now=self.TUESDAY)
        self.assertEqual(["f1", "f2", "f3", "f4", "f5", "f6"], self._ids(picked))

    def test_monday_stale_oldest_first_and_after_fresh(self):
        gs = [self._g("fresh", self.MONDAY, 1),
              self._g("s20", self.MONDAY, 20),
              self._g("s40", self.MONDAY, 40),
              self._g("s30", self.MONDAY, 30)]
        picked = goals.daily_pick(gs, now=self.MONDAY)
        self.assertEqual(["fresh", "s40", "s30", "s20"], self._ids(picked))

    def test_archived_never_picked(self):
        gs = [self._g("done", self.MONDAY, 1, status="archived_done")]
        self.assertEqual([], goals.daily_pick(gs, now=self.MONDAY))


if __name__ == "__main__":
    unittest.main()
