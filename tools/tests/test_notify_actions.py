# test_notify_actions.py —— agent notify_* 工具（通知内联回复）宿主用例。
# 覆盖：4 工具的参数校验 / 桥异常归一 / 桥结果透传 / 风险闸门与留痕登记。桥经 mock 注入。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


def _api(**returns):
    api = mock.Mock()
    for k, v in returns.items():
        getattr(api, k).return_value = json.dumps(v)
    return api


class TestNotifyList(unittest.TestCase):
    def test_ok_passthrough(self):
        items = [{"key": "0|com.tencent.mm|1", "pkg": "com.tencent.mm", "title": "张三",
                  "text": "在吗", "actions": [{"index": 0, "label": "回复", "kind": "reply"}]}]
        with mock.patch.object(agent, "_agent_api",
                               return_value=_api(notifyListActive={"ok": True, "count": 1, "items": items})):
            r = agent._ti_notify_list({})
        self.assertTrue(r["ok"])
        self.assertEqual("reply", r["items"][0]["actions"][0]["kind"])

    def test_bridge_exception(self):
        api = mock.Mock()
        api.notifyListActive.side_effect = RuntimeError("boom")
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_list({})
        self.assertFalse(r["ok"])
        self.assertIn("通知栏读取失败", r["error"])


class TestNotifyReply(unittest.TestCase):
    def test_param_validation(self):
        self.assertFalse(agent._ti_notify_reply({"key": "", "action_index": 0, "text": "x"})["ok"])
        self.assertFalse(agent._ti_notify_reply({"key": "k", "action_index": 0, "text": " "})["ok"])
        self.assertFalse(agent._ti_notify_reply({"key": "k", "action_index": "不是数", "text": "x"})["ok"])

    def test_ok_passthrough_and_args(self):
        api = _api(notifyReply={"ok": True, "sent": True, "label": "回复"})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_reply({"key": "k1", "action_index": 0, "text": "收到"})
        self.assertTrue(r["ok"])
        args = api.notifyReply.call_args[0]
        self.assertEqual(("k1", 0, "收到"), args)

    def test_bridge_error_passthrough(self):
        api = _api(notifyReply={"ok": False, "error": "动作#1「标为已读」不是内联回复型"})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_reply({"key": "k1", "action_index": 1, "text": "好"})
        self.assertFalse(r["ok"])
        self.assertIn("不是内联回复型", r["error"])

    def test_bridge_exception(self):
        api = mock.Mock()
        api.notifyReply.side_effect = RuntimeError("boom")
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_reply({"key": "k", "action_index": 0, "text": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("回复失败", r["error"])


class TestNotifyActionAndDismiss(unittest.TestCase):
    def test_action_validation_and_passthrough(self):
        self.assertFalse(agent._ti_notify_action({"key": " ", "action_index": 0})["ok"])
        self.assertFalse(agent._ti_notify_action({"key": "k", "action_index": None})["ok"])
        api = _api(notifyAction={"ok": True, "sent": True, "label": "标为已读"})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_action({"key": "k1", "action_index": 1})
        self.assertTrue(r["ok"])
        self.assertEqual(("k1", 1), api.notifyAction.call_args[0])

    def test_dismiss_validation_and_passthrough(self):
        self.assertFalse(agent._ti_notify_dismiss({"key": ""})["ok"])
        api = _api(notifyDismiss={"ok": False, "error": "该通知是常驻/进行中（ongoing），系统不允许清除"})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_notify_dismiss({"key": "k1"})
        self.assertFalse(r["ok"])
        self.assertIn("ongoing", r["error"])
        self.assertEqual("k1", api.notifyDismiss.call_args[0][0])


class TestGateRegistration(unittest.TestCase):
    def test_danger_levels(self):
        self.assertEqual("high", agent._DANGER_LEVEL["notify_reply"])
        self.assertEqual("high", agent._DANGER_LEVEL["notify_action"])
        self.assertEqual("mid", agent._DANGER_LEVEL["notify_dismiss"])
        self.assertNotIn("notify_list", agent._DANGER_LEVEL)   # 只读免确认

    def test_journal_and_prompt(self):
        self.assertTrue({"notify_reply", "notify_action", "notify_dismiss"} <= agent._JOURNAL_TOOLS)
        self.assertNotIn("notify_list", agent._JOURNAL_TOOLS)
        # S1b 起通知操作说明从 SYSTEM_PROMPT 迁入领域组索引（每轮注入）
        from pyext import capability
        idx = capability.groups_index_text()
        self.assertIn("notify_list", idx)
        self.assertIn("notify_reply", idx)


if __name__ == "__main__":
    unittest.main()
