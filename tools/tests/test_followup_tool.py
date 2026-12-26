# test_followup_tool.py —— S4 回访断链修复：follow_up 工具契约测试。
# 钉住：① 注册（TOOLS 全集 + agent_meta 组 + _DISPATCH 直调）
# ② 直调 companion.add_followup 落盘（同进程 import，不经 internal 通道/桥）
# ③ add_followup 同 text 去重（deferred 不重复入队）
# ④ 确认弹窗族对齐：_DANGER_LEVEL mid（与沉淀技能 create_skill 同级，防滥记骚扰）
# ⑤ 频次兜底：同任务 >_FOLLOWUP_PER_TASK_MAX 次拒绝（线程本地计数，run() 每任务清零）
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestFollowUpTool(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="pyassist-followup-")
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("companion"):
                del sys.modules[m]
        from pyext import agent
        self.agent = agent
        agent._TASK_CONFIRM_TLS.follow_up_n = 0

    def tearDown(self):
        if self._home is not None:
            os.environ["HOME"] = self._home
        self.agent._TASK_CONFIRM_TLS.follow_up_n = 0

    def _items(self):
        from pyext import companion
        return companion.load().get("items") or []

    def test_registered_in_tools_and_agent_meta_group(self):
        names = [t["function"]["name"] for t in self.agent.TOOLS]
        self.assertIn("follow_up", names)
        members = self.agent._TOOL_GROUPS["agent_meta"][1]
        self.assertIn("follow_up", members)
        self.assertIn("submit_proposal", members, "与 submit_proposal 同组（agent_meta 自我沉淀族）")
        self.assertIn("follow_up", self.agent._DISPATCH)

    def test_dispatch_calls_companion_add_followup(self):
        r = self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": "我再想想那个方案"})
        self.assertTrue(r["ok"], r)
        self.assertEqual("added", r["action"])
        items = self._items()
        self.assertEqual(1, len(items))
        self.assertEqual("promise", items[0]["kind"])
        self.assertEqual("我再想想那个方案", items[0]["text"])

    def test_kind_defaults_and_question_delay(self):
        r = self.agent._DISPATCH["follow_up"]({"kind": "question", "text": "悬着的问题"})
        self.assertTrue(r["ok"], r)
        item = self._items()[0]
        from pyext import companion
        self.assertEqual(companion.DELAYS["question"], item["due"] - item["created"])

    def test_dedup_same_text_defers(self):
        self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": "同一件事"})
        r = self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": "同一件事"})
        self.assertTrue(r["ok"], r)
        self.assertEqual("deferred", r["action"], "同 text 已入队只延后不重复（companion.py 去重兜底）")
        self.assertEqual(1, len(self._items()))

    def test_danger_level_mid_aligned_with_create_skill(self):
        # S4 决策：记回访 = 写操作，确认弹窗族 mid（与沉淀技能 create_skill 同级），
        # 防模型滥记骚扰；每日反思白名单 = 预授权免弹窗
        self.assertEqual("mid", self.agent._DANGER_LEVEL["follow_up"])
        self.assertEqual(self.agent._DANGER_LEVEL["create_skill"],
                         self.agent._DANGER_LEVEL["follow_up"])
        # 委派子代理不带确认窗：不得进委派写面/只读面
        self.assertNotIn("follow_up", self.agent._DELEGATE_TOOLS)
        self.assertNotIn("follow_up", self.agent._DELEGATE_WRITE_EXTRA)

    def test_journal_logged(self):
        self.assertIn("follow_up", self.agent._JOURNAL_TOOLS, "写类动作留痕（机主问「替我记了什么」可追）")

    def test_per_task_frequency_cap(self):
        max_n = self.agent._FOLLOWUP_PER_TASK_MAX
        for i in range(max_n):
            r = self.agent._DISPATCH["follow_up"]({"kind": "task", "text": "事项%d" % i})
            self.assertTrue(r["ok"], r)
        r = self.agent._DISPATCH["follow_up"]({"kind": "task", "text": "事项%d" % max_n})
        self.assertFalse(r["ok"], "第 %d 次应被频次兜底拒绝" % (max_n + 1))
        self.assertIn("防刷屏", r["error"])
        self.assertEqual(max_n, len(self._items()))

    def test_per_task_counter_reset(self):
        # run() 每任务清零 follow_up_n（与 _task_auth 同生命周期）：计数不跨任务
        self.agent._TASK_CONFIRM_TLS.follow_up_n = self.agent._FOLLOWUP_PER_TASK_MAX
        r = self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": "新任务的事"})
        self.assertFalse(r["ok"])
        self.agent._TASK_CONFIRM_TLS.follow_up_n = 0  # 模拟 run() 任务开局清零
        r = self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": "新任务的事"})
        self.assertTrue(r["ok"], r)

    def test_empty_text_rejected_by_companion(self):
        r = self.agent._DISPATCH["follow_up"]({"kind": "promise", "text": ""})
        self.assertFalse(r["ok"])


if __name__ == "__main__":
    unittest.main()
