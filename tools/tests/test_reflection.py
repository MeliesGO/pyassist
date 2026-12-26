# test_reflection.py —— 每日反思（A+B Phase 3）agent 工具契约：submit_proposal 经桥提交。
# 桥以桩对象替身（pyassist._bridge），只验工具层契约；Room/Kotlin 侧由真机 E2E 验证。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-reflect-")

from pyext import agent  # noqa: E402
import pyassist  # noqa: E402


class _FakeAgentApi:
    """AgentApi 替身：记录 submitProposal 调用，回 JSON 信封。"""

    def __init__(self):
        self.calls = []

    def submitProposal(self, title, detail, task):
        # 模拟 Kotlin AgentApi.submitProposal 的空校验（契约一部分）
        if not title.strip() or not task.strip():
            return '{"ok": false, "error": "title/task 不能为空"}'
        self.calls.append((title, detail, task))
        return '{"ok": true, "id": 7}'

    def listDataSpaces(self):
        return '{"ok": true, "spaces": []}'


class TestSubmitProposal(unittest.TestCase):

    def setUp(self):
        self.api = _FakeAgentApi()
        self._orig = agent.__dict__.get("_agent_api")

        def fake_api():
            return self.api

        agent.__dict__["_agent_api"] = fake_api

    def tearDown(self):
        if self._orig is not None:
            agent.__dict__["_agent_api"] = self._orig

    def test_submit_proposal_dispatches_bridge_call(self):
        a = {"title": "把天气播报挂成定时", "detail": "最近 5 天手动跑了 4 次", "task": "给天气播报脚本挂工作日 8:30 定时触发器"}
        r = agent._dispatch("submit_proposal", a) if hasattr(agent, "_dispatch") else agent._ti_submit_proposal(a)
        self.assertTrue(r["ok"])
        self.assertEqual(7, r["id"])
        self.assertEqual(1, len(self.api.calls))
        title, detail, task = self.api.calls[0]
        self.assertIn("定时", title)
        self.assertIn("8:30", task)

    def test_blank_fields_reported(self):
        r = agent._ti_submit_proposal({"title": "", "task": ""})
        self.assertFalse(r["ok"])

    def test_tool_registered(self):
        names = [t["function"]["name"] for t in agent.TOOLS]
        self.assertIn("submit_proposal", names)


class TestUpdateProfileTool(unittest.TestCase):
    """S2b 画像蒸馏写入口：注册在 agent_meta 组；单入口纪律——仅无头（每日反思）可写，交互通道拒绝。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="pyassist-profile-")
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("profile"):
                del sys.modules[m]

    def tearDown(self):
        if self._home is not None:
            os.environ["HOME"] = self._home
        agent._RUN_CFG_TLS.kwargs = {}

    def test_tool_registered_in_agent_meta_group(self):
        names = [t["function"]["name"] for t in agent.TOOLS]
        self.assertIn("update_profile", names)
        members = agent._TOOL_GROUPS["agent_meta"][1]
        self.assertIn("update_profile", members)

    def test_voice_channel_rejected(self):
        # 交互通道（非无头）→ 拒绝（画像只走每日反思蒸馏单入口）
        agent._RUN_CFG_TLS.kwargs = {"headless": False}
        r = agent._ti_update_profile({"text": "TA 是谁：x"})
        self.assertFalse(r["ok"])
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "agent_profile.md")))

    def test_headless_writes_profile(self):
        agent._RUN_CFG_TLS.kwargs = {"headless": True}
        r = agent._ti_update_profile({"text": "TA 是谁：机主\n\nTA 在意什么：效率\n\n相处要点：话少"})
        self.assertTrue(r["ok"], r)
        from pyext import profile
        self.assertIn("机主", profile.read())

    def test_headless_failure_keeps_old(self):
        # LLM 产出空/失败 → 画像维持旧版（天然最终一致）
        from pyext import profile
        profile.write("旧版画像")
        agent._RUN_CFG_TLS.kwargs = {"headless": True}
        r = agent._ti_update_profile({"text": ""})
        self.assertFalse(r["ok"])
        self.assertEqual("旧版画像", profile.read())


class TestReflectionDistillContract(unittest.TestCase):
    """S2b 蒸馏接线源码契约：反思白名单含 update_profile，反思指令含画像更新步骤（host 跑不了 Android，仿 test_headless_agent_config.py）。"""

    SRC = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main",
                       "java", "com", "pyassist", "trigger", "reflect", "ReflectionScheduler.kt")

    def test_whitelist_includes_update_profile(self):
        with open(self.SRC, encoding="utf-8") as f:
            src = f.read()
        self.assertIn('"update_profile"', src,
                      "反思白名单必须放行 update_profile（画像蒸馏写入口，免确认弹窗）")

    def test_prompt_has_profile_step(self):
        with open(self.SRC, encoding="utf-8") as f:
            src = f.read()
        self.assertIn("update_profile", src.split("fun prompt()")[1].split('"""')[1],
                      "反思指令必须含「更画像」步骤（三段式 ≤800 字）")
        self.assertIn("三段式", src)


class TestFollowUpRevisitContract(unittest.TestCase):
    """S4 回访断链修复源码契约：反思白名单含 follow_up，反思指令含「记回访」步骤
    （host 跑不了 Android，仿 TestReflectionDistillContract 先例）。"""

    SRC = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main",
                       "java", "com", "pyassist", "trigger", "reflect", "ReflectionScheduler.kt")

    def test_whitelist_includes_follow_up(self):
        with open(self.SRC, encoding="utf-8") as f:
            src = f.read()
        self.assertIn('"follow_up"', src,
                      "反思白名单必须放行 follow_up（回访写入口，白名单=预授权免确认弹窗）")

    def test_prompt_has_follow_up_step(self):
        with open(self.SRC, encoding="utf-8") as f:
            src = f.read()
        self.assertIn("follow_up", src.split("fun prompt()")[1].split('"""')[1],
                      "反思指令必须含「记回访」步骤（承诺/悬而未决 ≤2 条）")
        self.assertIn("≤2 条", src)


if __name__ == "__main__":
    unittest.main()
