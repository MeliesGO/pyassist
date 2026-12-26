# test_job_tool.py —— B3 任务队列 agent 工具契约测试。
# 钉住：① 注册（TOOLS 全集 + jobs 组 + 组中文别名 + _DISPATCH 直调）
# ② 参数校验（kind 枚举/script target 数字/window 形态/extras_json/chain 形状）
# ③ window 解析（空=不限/普通/跨夜/非法）
# ④ 桥形状对齐（_bridge_tool("jobEnqueue", ...) 参数序与 AgentApi.jobEnqueue 签名一致）
# ⑤ 确认弹窗族：job_enqueue 入 mid（持久自动化面，对齐 goal_create）；job_list/job_cancel 不入表=low
# ⑥ 行动留痕：job_enqueue 在 _JOURNAL_TOOLS（与 create_trigger 同族）
import json
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestJobTool(unittest.TestCase):

    def setUp(self):
        from pyext import agent
        self.agent = agent

    def test_registered_in_tools_and_jobs_group(self):
        names = [t["function"]["name"] for t in self.agent.TOOLS]
        for t in ("job_enqueue", "job_list", "job_cancel"):
            self.assertIn(t, names)
            self.assertIn(t, self.agent._DISPATCH)
        self.assertEqual(("job_enqueue", "job_list", "job_cancel"),
                         self.agent._TOOL_GROUPS["jobs"][1])
        # 组中文别名（任务队列/排队/重试）注册且不误指别组
        self.assertEqual(("任务队列", "排队", "重试"), self.agent._GROUP_CN_ALIAS["jobs"])
        self.assertEqual("jobs", self.agent._GROUP_ALIASES["排队"])
        self.assertEqual("jobs", self.agent._GROUP_ALIASES["重试"])
        # 组描述带五大能力关键词（延迟执行/退避重试/运行窗口/幂等/任务链）
        desc = self.agent._TOOL_GROUPS["jobs"][0]
        for kw in ("延迟执行", "退避重试", "运行窗口", "幂等", "任务链"):
            self.assertIn(kw, desc, "组描述能力关键词不得丢：%s" % kw)

    def test_window_parse(self):
        p = self.agent._parse_job_window
        self.assertEqual((-1, -1), p(""))
        self.assertEqual((-1, -1), p("  "))
        self.assertEqual((600, 720), p("10:00-12:00"))
        self.assertEqual((1320, 420), p("22:00-07:00"), "跨夜窗口原样解析（起>止=过夜）")
        self.assertEqual((0, 1439), p("0:00-23:59"))
        self.assertIsNone(p("10:00"), "缺起止段")
        self.assertIsNone(p("25:00-26:00"), "越界分钟")
        self.assertIsNone(p("abc-def"), "形态非法")
        self.assertIsNone(p("10:00-12:60"), "分钟越界")

    def test_enqueue_param_validation(self):
        d = self.agent._DISPATCH
        r = d["job_enqueue"]({"kind": "workflow", "target": "1"})
        self.assertFalse(r["ok"])
        self.assertIn("script|task", r["error"])
        r = d["job_enqueue"]({"kind": "script", "target": ""})
        self.assertFalse(r["ok"])
        r = d["job_enqueue"]({"kind": "script", "target": "abc"})
        self.assertFalse(r["ok"])
        self.assertIn("脚本 id", r["error"])
        r = d["job_enqueue"]({"kind": "task", "target": "internal:xxx", "window": "bad"})
        self.assertFalse(r["ok"])
        self.assertIn("window", r["error"])
        r = d["job_enqueue"]({"kind": "task", "target": "internal:xxx", "extras_json": "{oops"})
        self.assertFalse(r["ok"])
        self.assertIn("extras_json", r["error"])
        r = d["job_enqueue"]({"kind": "task", "target": "internal:xxx", "chain": "{bad"})
        self.assertFalse(r["ok"])
        r = d["job_enqueue"]({"kind": "task", "target": "internal:xxx",
                              "chain": '{"kind":"script"}'})
        self.assertFalse(r["ok"])
        self.assertIn("targetKey", r["error"])

    def test_enqueue_bridge_shape(self):
        """桥参数序对齐 AgentApi.jobEnqueue(kind,target,displayName,delaySec,windowStartMin,
        windowEndMin,retry,backoffSec,idemKey,chain,extrasJson)；window 解析成起止分钟。"""
        calls = []

        class FakeApi(object):
            def jobEnqueue(self, *args):
                calls.append(args)
                return json.dumps({"ok": True, "id": 7})

            def jobList(self, *args):
                calls.append(("list",) + args)
                return json.dumps({"ok": True, "jobs": []})

            def jobCancel(self, *args):
                calls.append(("cancel",) + args)
                return json.dumps({"ok": True})

        with mock.patch.object(self.agent, "_agent_api", return_value=FakeApi()):
            r = self.agent._DISPATCH["job_enqueue"]({
                "kind": "script", "target": "42", "display_name": "晚间批量",
                "delay_sec": 300, "window": "22:00-07:00", "retry": 3,
                "backoff_sec": 120, "idem_key": "nightly-1",
                "chain": '{"kind":"task","targetKey":"internal:xxx","delaySec":10}',
                "extras_json": '{"k":"v"}'})
            self.assertTrue(r["ok"], r)
            self.assertEqual(1, len(calls))
            args = calls[0]
            self.assertEqual(("script", "42", "晚间批量", 300, 1320, 420, 3, 120,
                              "nightly-1",
                              '{"kind":"task","targetKey":"internal:xxx","delaySec":10}',
                              '{"k":"v"}'), args)
            r = self.agent._DISPATCH["job_list"]({"status": "PENDING"})
            self.assertTrue(r["ok"], r)
            self.assertEqual(("list", "PENDING"), calls[1])
            r = self.agent._DISPATCH["job_list"]({})
            self.assertEqual(("list", ""), calls[2], "status 缺省=空串=全部")
            r = self.agent._DISPATCH["job_cancel"]({"job_id": 9})
            self.assertTrue(r["ok"], r)
            self.assertEqual(("cancel", 9), calls[3])

    def test_enqueue_defaults(self):
        calls = []

        class FakeApi(object):
            def jobEnqueue(self, *args):
                calls.append(args)
                return json.dumps({"ok": True, "id": 1})

        with mock.patch.object(self.agent, "_agent_api", return_value=FakeApi()):
            r = self.agent._DISPATCH["job_enqueue"]({"kind": "task", "target": "internal:assistant"})
            self.assertTrue(r["ok"], r)
            self.assertEqual(("task", "internal:assistant", "", 0, -1, -1, 0, 60, "", "", ""),
                             calls[0], "全缺省：立即/不限窗口/不重试/backoff 60/无幂等/无链/无 extras")

    def test_chain_accepts_dict(self):
        calls = []

        class FakeApi(object):
            def jobEnqueue(self, *args):
                calls.append(args)
                return json.dumps({"ok": True, "id": 2})

        with mock.patch.object(self.agent, "_agent_api", return_value=FakeApi()):
            r = self.agent._DISPATCH["job_enqueue"]({
                "kind": "script", "target": "1",
                "chain": {"kind": "script", "targetKey": "2"}})
            self.assertTrue(r["ok"], r)
            self.assertEqual('{"kind": "script", "targetKey": "2"}', calls[0][9])

    def test_danger_level_mid_aligned_with_goal_create(self):
        # B3 决策：入队=持久自动化面（延迟/重试/任务链会自主烧资源）——mid 任务内一次，对齐 goal_create
        self.assertEqual("mid", self.agent._DANGER_LEVEL["job_enqueue"])
        self.assertEqual(self.agent._DANGER_LEVEL["goal_create"],
                         self.agent._DANGER_LEVEL["job_enqueue"])
        # 只读/取消面免确认：job_list/job_cancel 不入表 = low
        self.assertNotIn("job_list", self.agent._DANGER_LEVEL)
        self.assertNotIn("job_cancel", self.agent._DANGER_LEVEL)
        # 委派子代理不带确认窗：不得进委派写面
        self.assertNotIn("job_enqueue", self.agent._DELEGATE_TOOLS)
        self.assertNotIn("job_enqueue", self.agent._DELEGATE_WRITE_EXTRA)

    def test_journal_logged(self):
        self.assertIn("job_enqueue", self.agent._JOURNAL_TOOLS,
                      "持久自动化面入队留痕（机主问「替我记了什么」可追）")
        self.assertNotIn("job_list", self.agent._JOURNAL_TOOLS, "只读面不留痕")


if __name__ == "__main__":
    unittest.main()
