# test_butler.py —— 管家张罗（感官 S3）契约测试。
# 触发器健康巡检 / 小事先斩后奏汇报 / 异常才提建议。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestButlerHealth(unittest.TestCase):

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="butler_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("butler"):
                del sys.modules[m]
        from pyext import butler
        self.bt = butler

    def tearDown(self):
        # HOME 存取对称：不恢复会污染 discover 后续模块（test_workspace 连环红 23 例）
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _fake_module(self, bridge):
        """属性级校验桩：假模块上只有 get_bridge()/extras() 两个真模块函数。
        真桥对象必须经 get_bridge() 拿——若代码再直访 _bridge.chat 这类模块属性，
        spec 限制会直接 AttributeError 使测试红（防回归）。"""
        fake_mod = mock.Mock(spec=["get_bridge", "extras"])
        fake_mod.get_bridge.return_value = bridge
        fake_mod.extras.return_value = {}
        return fake_mod

    def _mock_triggers(self, items):
        """构造假桥对象：agent.listTriggers() 返回 items JSON。"""
        fake_bridge = mock.MagicMock()
        fake_bridge.agent.listTriggers.return_value = json.dumps(items)
        fake_bridge.chat.post.return_value = json.dumps({"ok": True})
        return fake_bridge

    def test_never_fired_flagged(self):
        import time
        old = (time.time() - 10 * 86400) * 1000  # 10 天前创建
        items = [{"id": 1, "name": "定时备份", "type": "SCHEDULE",
                  "enabled": True, "lastFiredAt": 0, "createdAt": old}]
        fake = self._mock_triggers(items)
        mod = self._fake_module(fake)
        with mock.patch("pyassist._bridge", mod):
            r = self.bt.check_trigger_health()
        self.assertTrue(r["ok"])
        self.assertTrue(mod.get_bridge.called, "巡检必须经 get_bridge() 拿真桥对象")
        self.assertEqual(1, len(r["issues"]))
        self.assertEqual("never_fired", r["issues"][0]["type"])
        self.assertIn("从未触发", r["summary"])

    def test_idle_flagged(self):
        import time
        very_old = (time.time() - 40 * 86400) * 1000
        items = [{"id": 2, "name": "旧触发器", "type": "EVENT",
                  "enabled": True, "lastFiredAt": very_old, "createdAt": very_old}]
        with mock.patch("pyassist._bridge", self._fake_module(self._mock_triggers(items))):
            r = self.bt.check_trigger_health()
        self.assertEqual(1, len(r["issues"]))
        self.assertEqual("idle", r["issues"][0]["type"])

    def test_healthy_no_issues(self):
        import time
        now_fired = time.time() * 1000
        items = [{"id": 3, "name": "正常", "type": "SCHEDULE",
                  "enabled": True, "lastFiredAt": now_fired, "createdAt": now_fired}]
        with mock.patch("pyassist._bridge", self._fake_module(self._mock_triggers(items))):
            r = self.bt.check_trigger_health()
        self.assertEqual(0, len(r["issues"]))
        self.assertIn("健康", r["summary"])

    def test_disabled_reported(self):
        items = [{"id": 4, "name": "已停用", "type": "SCHEDULE",
                  "enabled": False, "lastFiredAt": 0, "createdAt": 0}]
        with mock.patch("pyassist._bridge", self._fake_module(self._mock_triggers(items))):
            r = self.bt.check_trigger_health()
        self.assertEqual("disabled", r["issues"][0]["type"])

    def test_report_action_posts(self):
        fake = self._mock_triggers([])
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r = self.bt.report_action("修好了 XX 脚本")
        self.assertTrue(r["ok"])
        fake.chat.post.assert_called_once()

    def test_module_stub_blocks_direct_attr(self):
        """防回归：假模块 spec 只留 get_bridge/extras，直访 _bridge.chat 必须 AttributeError。"""
        mod = self._fake_module(self._mock_triggers([]))
        with self.assertRaises(AttributeError):
            mod.chat.post("x")
        with self.assertRaises(AttributeError):
            mod.agent.listTriggers()

    def test_propose_cleanup_submits(self):
        import time
        old = (time.time() - 10 * 86400) * 1000
        issues = [{"type": "never_fired", "id": 1, "name": "X", "detail": "从未触发"}]
        fake = self._mock_triggers([])
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            n = self.bt.propose_cleanup(issues)
        self.assertEqual(1, n)
        fake.agent.submitProposal.assert_called_once()

    def test_propose_cleanup_skips_disabled(self):
        issues = [{"type": "disabled", "id": 1, "name": "X", "detail": "已停用"}]
        with mock.patch("pyassist._bridge", self._fake_module(self._mock_triggers([]))):
            n = self.bt.propose_cleanup(issues)
        self.assertEqual(0, n)

    def test_empty_report_safe(self):
        r = self.bt.report_action("")
        self.assertFalse(r["ok"])


class TestButlerAct(unittest.TestCase):
    """N2 主动做事：低风险自主执行单（先斩后奏的「动手」半边）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="butler_act_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("butler"):
                del sys.modules[m]
        from pyext import butler
        self.bt = butler

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _fake_module(self, bridge):
        fake_mod = mock.Mock(spec=["get_bridge", "extras"])
        fake_mod.get_bridge.return_value = bridge
        fake_mod.extras.return_value = {}
        return fake_mod

    def _mock_bridge(self):
        fake = mock.MagicMock()
        fake.chat.post.return_value = json.dumps({"ok": True})
        return fake

    def test_act_whitelist_is_autonomous_zone(self):
        # 分寸闸：白名单=自主区（修/跑/整理/记录/提案），不含造新/自繁殖/打扰面
        for t in ("run_script", "update_script", "goal_update", "submit_proposal"):
            self.assertIn(t, self.bt.ACT_TOOLS, "自主区白名单缺 %s" % t)
        for t in ("create_script", "create_trigger", "job_enqueue", "notify"):
            self.assertNotIn(t, self.bt.ACT_TOOLS, "执行单不得持有 %s" % t)

    def test_act_runs_agent_and_reports_done(self):
        fake = self._mock_bridge()
        with mock.patch("pyassist._bridge", self._fake_module(fake)), \
             mock.patch("pyext.agent.run", return_value="整理完成，错题本新增 3 条") as run:
            r = self.bt.act("整理错题本", config={"openai_api_key": "k"})
        self.assertTrue(r["ok"])
        self.assertIn("整理完成", r["final"])
        run.assert_called_once()
        kwargs = run.call_args.kwargs
        tools = kwargs.get("allowed_tools") or set()
        self.assertIn("run_script", tools)
        self.assertNotIn("notify", tools)
        self.assertNotIn("job_enqueue", tools)
        self.assertTrue(kwargs.get("headless"), "执行单必须 headless（需确认工具短路不弹窗）")
        self.assertEqual("管家·动手", kwargs.get("source"))
        # 先斩后奏：办成了主动说一声（不静默）
        fake.chat.post.assert_called_once()
        self.assertIn("办完了", fake.chat.post.call_args.args[0])

    def test_act_failure_reports_honestly_and_silent(self):
        fake = self._mock_bridge()
        with mock.patch("pyassist._bridge", self._fake_module(fake)), \
             mock.patch("pyext.agent.run", return_value="任务执行出错了：余额不足"):
            r = self.bt.act("跑一个脚本", config={})
        self.assertFalse(r["ok"])
        fake.chat.post.assert_called_once()
        self.assertIn("没办成", fake.chat.post.call_args.args[0])

    def test_act_agent_exception_safe(self):
        fake = self._mock_bridge()
        with mock.patch("pyassist._bridge", self._fake_module(fake)), \
             mock.patch("pyext.agent.run", side_effect=RuntimeError("boom")):
            r = self.bt.act("干点活", config={})
        self.assertFalse(r["ok"])
        self.assertIn("执行出错", r["final"])
        fake.chat.post.assert_called_once()

    def test_act_empty_task_rejected(self):
        fake = self._mock_bridge()
        with mock.patch("pyassist._bridge", self._fake_module(fake)), \
             mock.patch("pyext.agent.run") as run:
            r = self.bt.act("  ")
        self.assertFalse(r["ok"])
        run.assert_not_called()
        fake.chat.post.assert_not_called()

    def test_main_act_reads_injected_voice_config(self):
        # B3 派发侧（JobOpsService）对 internal:* 任务注入 voice_config JSON 串——main 的 act
        # 分支负责解析并传给 act()
        fake = self._mock_bridge()
        mod = self._fake_module(fake)
        mod.extras.return_value = {
            "action": "act", "task": "整理文件",
            "voice_config": json.dumps({"openai_api_key": "k", "silent": True}),
        }
        with mock.patch("pyassist._bridge", mod), \
             mock.patch("pyext.agent.run", return_value="好了") as run:
            self.bt.main()
        kwargs = run.call_args.kwargs
        self.assertEqual("k", kwargs.get("api_key"), "注入的 voice_config 必须映射进 agent.run")
        self.assertIn("好了", fake.chat.post.call_args.args[0])


if __name__ == "__main__":
    unittest.main()
