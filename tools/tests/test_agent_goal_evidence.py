# test_agent_goal_evidence.py —— agent goal_* 工具的目标自治 2.0 契约用例。
# 钉住：goal_create 绑验收标准；goal_update 标 done 必须附 evidence；证据写回步骤并自动开跑；
# 卡点/下一步/清除卡点的工具入参语义。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-agent-goal-")

from pyext import agent, goals  # noqa: E402


class TestAgentGoalEvidenceTools(unittest.TestCase):

    def setUp(self):
        self._old_home = os.environ["HOME"]
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-agent-goal-case-")

    def tearDown(self):
        os.environ["HOME"] = self._old_home

    def test_goal_create_binds_acceptance_from_text(self):
        r = agent._ti_goal_create({
            "title": "行测冲刺",
            "steps": ["周末模考｜正确率≥70%", "错题复盘｜每周清零"],
        })
        self.assertTrue(r["ok"])
        plan = r["goal"]["plan"]
        self.assertEqual("周末模考", plan[0]["text"])
        self.assertEqual("正确率≥70%", plan[0]["acceptance"])

    def test_done_requires_evidence(self):
        gid = agent._ti_goal_create({"title": "背词", "steps": ["每天50个｜打卡截图"]})["goal"]["id"]
        denied = agent._ti_goal_update({
            "id": gid, "step_index": 0, "step_status": "done", "note": "完成了",
        })
        self.assertFalse(denied["ok"])
        self.assertIn("evidence", denied["error"])
        self.assertEqual("pending", goals.get(gid)["plan"][0]["status"])
        ok = agent._ti_goal_update({
            "id": gid, "step_index": 0, "step_status": "done",
            "evidence": {"kind": "metric", "summary": "今日 50/50", "ref": "打卡截图.png"},
            "note": "第1天完成",
        })
        self.assertTrue(ok["ok"])
        step = goals.get(gid)["plan"][0]
        self.assertEqual("done", step["status"])
        self.assertEqual("metric", step["evidence"][0]["kind"])
        self.assertEqual("今日 50/50", step["evidence"][0]["summary"])

    def test_done_allowed_after_evidence_recorded_earlier(self):
        gid = agent._ti_goal_create({"title": "整错题", "steps": ["整完50题"]})["goal"]["id"]
        r1 = agent._ti_goal_update({
            "id": gid, "step_index": 0,
            "evidence": {"kind": "query", "summary": "错题本 50 条已归档", "ref": "query_data:wrong"},
        })
        self.assertTrue(r1["ok"])
        self.assertEqual("in_progress", goals.get(gid)["plan"][0]["status"])
        r2 = agent._ti_goal_update({"id": gid, "step_index": 0, "step_status": "done"})
        self.assertTrue(r2["ok"])
        self.assertEqual("done", goals.get(gid)["plan"][0]["status"])

    def test_evidence_requires_step_index(self):
        gid = agent._ti_goal_create({"title": "t", "steps": ["a"]})["goal"]["id"]
        r = agent._ti_goal_update({
            "id": gid, "evidence": {"kind": "run", "summary": "没有归属步骤"},
        })
        self.assertFalse(r["ok"])
        self.assertIn("step_index", r["error"])

    def test_acceptance_blocker_next_action_via_tool(self):
        gid = agent._ti_goal_create({"title": "t", "steps": ["a"]})["goal"]["id"]
        self.assertTrue(agent._ti_goal_update({
            "id": gid, "step_index": 0, "acceptance": "输出≥3 条结论",
        })["ok"])
        self.assertTrue(agent._ti_goal_update({
            "id": gid, "step_index": 0, "blocker": "缺教材链接",
        })["ok"])
        self.assertTrue(agent._ti_goal_update({"id": gid, "blocker": "等报名开放"})["ok"])
        self.assertTrue(agent._ti_goal_update({"id": gid, "next_action": "明天先补第1章"})["ok"])
        g = goals.get(gid)
        self.assertEqual("输出≥3 条结论", g["plan"][0]["acceptance"])
        self.assertEqual("缺教材链接", g["plan"][0]["blocker"])
        self.assertEqual("等报名开放", g["blocker"])
        self.assertEqual("明天先补第1章", g["next_action"])
        self.assertTrue(agent._ti_goal_update({
            "id": gid, "step_index": 0, "clear_blocker": True,
        })["ok"])
        self.assertTrue(agent._ti_goal_update({
            "id": gid, "clear_blocker": True, "next_action": "",
        })["ok"])
        g = goals.get(gid)
        self.assertEqual("", g["plan"][0]["blocker"])
        self.assertEqual("", g["blocker"])
        self.assertEqual("", g["next_action"])

    def test_task_breakdown_and_task_level_evidence_via_tool(self):
        created = agent._ti_goal_create({
            "title": "省考冲刺",
            "steps": [{
                "text": "打底期｜完成基础课",
                "tasks": [{"text": "言语理解 10 题", "acceptance": "正确率≥70%", "due": "12-21"}],
            }],
        })
        self.assertTrue(created["ok"])
        gid = created["goal"]["id"]
        tasks = created["goal"]["plan"][0]["tasks"]
        self.assertEqual(1, len(tasks))
        self.assertEqual("12-21", tasks[0]["due"])
        added = agent._ti_goal_update({
            "id": gid, "step_index": 0, "add_tasks": ["判断推理 10 题｜全对"],
        })
        self.assertTrue(added["ok"])
        self.assertEqual(2, len(goals.get(gid)["plan"][0]["tasks"]))
        self.assertEqual("全对", goals.get(gid)["plan"][0]["tasks"][1]["acceptance"])

        missing_si = agent._ti_goal_update({"id": gid, "add_tasks": ["x"]})
        self.assertFalse(missing_si["ok"])
        self.assertIn("step_index", missing_si["error"])

        denied = agent._ti_goal_update({
            "id": gid, "step_index": 0, "task_index": 0, "step_status": "done",
        })
        self.assertFalse(denied["ok"])
        self.assertIn("evidence", denied["error"])

        ok0 = agent._ti_goal_update({
            "id": gid, "step_index": 0, "task_index": 0, "step_status": "done",
            "evidence": {"kind": "metric", "summary": "8/10=80%", "ref": "run#1"},
        })
        self.assertTrue(ok0["ok"])
        step = goals.get(gid)["plan"][0]
        self.assertEqual("done", step["tasks"][0]["status"])
        self.assertEqual("in_progress", step["status"])  # 任务2还未完成

        ok1 = agent._ti_goal_update({
            "id": gid, "step_index": 0, "task_index": 1, "step_status": "done",
            "evidence": {"kind": "metric", "summary": "10/10"},
        })
        self.assertTrue(ok1["ok"])
        step = goals.get(gid)["plan"][0]
        self.assertEqual("done", step["status"])
        self.assertEqual("done", step["tasks"][1]["status"])
        self.assertEqual(1, len(step["tasks"][1]["evidence"]))

        # 含细分任务的步骤不得绕过 tasks 直接标整步 done
        direct = agent._ti_goal_update({
            "id": gid, "step_index": 0, "step_status": "done",
            "evidence": {"kind": "metric", "summary": "想直接完成整步"},
        })
        self.assertFalse(direct["ok"])
        self.assertIn("task_index", direct["error"])


if __name__ == "__main__":
    unittest.main()
