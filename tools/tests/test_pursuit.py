# test_pursuit.py —— 追求引擎（目标驱动自治）契约测试。
# 晨间计划 / 晚间复盘 / 找机会 / 目标摘要。
import json
import os
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestPursuit(unittest.TestCase):

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="pursuit_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("pursuit", "goals", "proactive", "persona_voice",
                                           "situation", "critic")):
                del sys.modules[m]
        from pyext import goals
        self.goals = goals
        from pyext import pursuit
        self.ps = pursuit
        # S3：pursuit 开口经 proactive.compose → critic（真实 LLM 外呼）。
        # 本测试只关心 pursuit 逻辑，把 critic 打成失败桩——compose 侧 fail-open 回落模板原文。
        from pyext import critic
        self._critic = critic
        self._orig_chat = critic._chat

        def _offline(messages, cfg, timeout):
            raise RuntimeError("offline stub")
        critic._chat = _offline

    def tearDown(self):
        self._critic._chat = self._orig_chat
        # HOME 存取对称：不恢复会污染 discover 后续模块（test_workspace 连环红）
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _add_goal(self, title, steps=None):
        return self.goals.add(title, detail="测试目标", steps=steps or ["步骤一", "步骤二"])

    def test_goals_summary(self):
        self._add_goal("考公上岸", ["整理错题", "刷题"])
        s = self.ps._goals_summary()
        self.assertEqual(1, len(s))
        self.assertEqual("考公上岸", s[0]["title"])
        self.assertEqual(0, s[0]["steps_done"])
        self.assertEqual(2, s[0]["steps_total"])

    def test_no_goals(self):
        s = self.ps._goals_summary()
        self.assertEqual(0, len(s))
        r = self.ps.morning_plan()
        self.assertTrue(r.get("ok"))
        self.assertIn("没有", r["text"])

    def test_morning_plan_with_goals(self):
        self._add_goal("考公上岸", ["整理错题"])
        t = time.mktime((2026, 9, 27, 7, 30, 0, 0, 0, 0))
        r = self.ps.morning_plan(now=t)
        self.assertTrue(r.get("ok"))
        self.assertIn("考公", r["text"])

    def test_evening_review_with_goals(self):
        self._add_goal("健身", ["跑步", "力量训练"])
        t = time.mktime((2026, 9, 27, 21, 30, 0, 0, 0, 0))
        r = self.ps.evening_review(now=t)
        self.assertTrue(r.get("ok"))
        self.assertIn("健身", r["text"])

    def test_scan_opportunities(self):
        self._add_goal("考公", ["刷题"])
        # 在家/通勤时有机会
        from pyext import situation
        situation.on_event("geofence_home", now=time.time())
        r = self.ps.scan_opportunities()
        self.assertTrue(r["ok"])
        # 刷题步骤 pending → 应发现机会
        self.assertGreaterEqual(len(r["found"]), 1)

    def test_scan_no_goals_safe(self):
        r = self.ps.scan_opportunities()
        self.assertTrue(r["ok"])
        self.assertEqual(0, len(r["found"]))

    def test_pursuit_summary(self):
        self._add_goal("读书", ["读第一章"])
        s = self.ps.pursuit_summary()
        self.assertIn("读书", s)
        self.assertIn("0/1", s)

    def test_progress_body_format(self):
        self._add_goal("目标X", ["做A"])
        gs = self.ps._goals_summary()
        body = self.ps._progress_body(gs)
        self.assertIn("目标X", body)
        self.assertIn("目标上", body)  # 人性化措辞（不再是「今日推进：」报表腔）

    def test_tomorrow_body_pending(self):
        self._add_goal("目标Y", ["做B", "做C"])
        gs = self.ps._goals_summary()
        body = self.ps._tomorrow_body(gs)
        self.assertIn("目标Y", body)
        self.assertIn("做B", body)  # 第一个 pending 步骤

    def test_today_body_is_today_not_tomorrow(self):
        # 晨间说「今天可以先弄」，不说「明天打算」
        self._add_goal("目标Z", ["做D"])
        gs = self.ps._goals_summary()
        body = self.ps._today_body(gs)
        self.assertIn("今天", body)
        self.assertIn("做D", body)
        self.assertNotIn("明天", body)


class TestPursuitAct(unittest.TestCase):
    """N2 主动做事：scan 机会 → B3 执行单（先做后说），入队失败回退开口问。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="pursuit_act_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("pursuit", "goals", "proactive", "persona_voice",
                                           "situation", "critic", "butler")):
                del sys.modules[m]
        from pyext import goals
        self.goals = goals
        from pyext import pursuit
        self.ps = pursuit
        from pyext import critic
        self._critic = critic
        self._orig_chat = critic._chat

        def _offline(messages, cfg, timeout):
            raise RuntimeError("offline stub")
        critic._chat = _offline

    def tearDown(self):
        self._critic._chat = self._orig_chat
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _add_goal(self, title, steps=None):
        return self.goals.add(title, detail="测试目标", steps=steps or ["步骤一", "步骤二"])

    def _fake_bridge_module(self, bridge):
        mod = mock.Mock(spec=["get_bridge", "extras"])
        mod.get_bridge.return_value = bridge
        mod.extras.return_value = {"action": "scan"}
        return mod

    def _found(self):
        self._add_goal("考公上岸", ["整理错题", "刷题"])
        from pyext import situation
        situation.on_event("geofence_home", now=time.time())
        r = self.ps.scan_opportunities()
        self.assertTrue(r["found"])
        return r["found"]

    def test_scan_found_carries_goal_id_and_pending(self):
        found = self._found()
        it = found[0]
        self.assertTrue(str(it.get("goal_id", "")).startswith("g_"), "执行单幂等键要靠 goal_id")
        self.assertEqual("整理错题", it.get("pending"))

    def test_scan_enqueues_act_instead_of_asking(self):
        found = self._found()
        bridge = mock.MagicMock()
        bridge.agent.jobEnqueue.return_value = json.dumps({"ok": True, "id": 9})
        bridge.chat.post.return_value = json.dumps({"ok": True})
        with mock.patch("pyassist._bridge", self._fake_bridge_module(bridge)):
            self.ps.main()
        bridge.agent.jobEnqueue.assert_called_once()
        args = bridge.agent.jobEnqueue.call_args.args
        self.assertEqual("task", args[0])
        self.assertEqual("internal:butler", args[1])
        self.assertEqual(0, args[3], "delaySec=0：尽快跑（仍受窗口约束）")
        self.assertEqual(8 * 60, args[4])   # 窗口 08:00 起（不深夜打扰）
        self.assertEqual(22 * 60, args[5])  # 窗口 22:00 止
        self.assertEqual(0, args[6], "机会单不重试（过期作废）")
        self.assertTrue(str(args[8]).startswith("pursuit_act:g_"), "幂等键=每目标每天最多 1 单")
        extras = json.loads(args[10])
        self.assertEqual("act", extras.get("action"))
        self.assertIn("考公上岸", extras.get("task") or "", "任务书要带上目标与下一步")
        # N2 分寸：动手了就不再问「要不要推进」
        bridge.chat.post.assert_not_called()

    def test_scan_enqueue_failure_falls_back_to_speak(self):
        found = self._found()
        bridge = mock.MagicMock()
        bridge.agent.jobEnqueue.return_value = json.dumps({"ok": False, "error": "队列满"})
        bridge.chat.post.return_value = json.dumps({"ok": True})
        with mock.patch("pyassist._bridge", self._fake_bridge_module(bridge)):
            self.ps.main()
        bridge.agent.jobEnqueue.assert_called_once()
        # 降级：回退开口路径（critic 离线桩 → compose fail-open 模板 → chat.post）
        bridge.chat.post.assert_called_once()

    def test_enqueue_act_without_goal_id_safe(self):
        r = self.ps._enqueue_act([{"goal": "X", "kind": "free_time"}])
        self.assertFalse(r, "缺 goal_id 的机会条目不得入队（幂等键无法构造）")
        r = self.ps._enqueue_act([])
        self.assertFalse(r)


if __name__ == "__main__":
    unittest.main()
