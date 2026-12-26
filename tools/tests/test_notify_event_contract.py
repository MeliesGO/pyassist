# test_notify_event_contract.py —— 通知事件 extras 契约（双端）+ notify_ops 封装 + 示例脚本守卫。
# 向量：tools/tests/vectors/notify_event.json（Kotlin 侧 NotifyActionsTest 同文件驱动 firstReplyIndex）。
import json
import os
import re
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyassist import notify_ops  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "notify_event.json")
LISTENER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "trigger", "notify", "NotifyListenerService.kt")
ACTIONS = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "trigger", "notify", "NotifyActions.kt")
EXAMPLE = os.path.join(ROOT, "scripts", "wechat-reply", "phone_wechat_reply.py")


class TestNotifyEventVector(unittest.TestCase):
    """契约向量形态 + Kotlin 源码对拍（键名漂移即红）。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)

    def test_vector_well_formed(self):
        keys = self.vec["extras_keys"]
        # 契约键全集（到达通道 7 键 + 移除通道 removed）
        for k in ("trigger", "package", "title", "text", "postTime", "removed", "key", "replyIndex"):
            self.assertIn(k, keys)
        self.assertEqual("key", keys["key"])
        self.assertEqual("replyIndex", keys["replyIndex"])
        cases = self.vec["reply_index_cases"]
        self.assertGreaterEqual(len(cases), 6, "判定用例至少 6 条（含 wearable 扩容场景）")
        # 双数组形态（2026-09 扩容：主 actions + wearable 扩展，索引连续）
        for c in cases:
            self.assertIn("main", c)
            self.assertIn("wearable", c)
        # 关键用例必须在册：主数组无 reply、wearable 有 reply（微信/QQ 实测形态）
        self.assertTrue(any(
            not c["main"] and any(c["wearable"]) and c["expect"] >= 0 for c in cases),
            "缺「wearable 扩展携带 reply」用例——微信回复正是这个形态")

    def test_listener_source_matches_vector(self):
        src = open(LISTENER, encoding="utf-8").read()
        # 常量值与向量键名一致
        self.assertIn('KEY_KEY = "key"', src)
        self.assertIn('KEY_REPLY_INDEX = "replyIndex"', src)
        # 到达通道 fireExtras 注入两键（判定复用 NotifyActions，不另起炉灶）
        self.assertIn("KEY_KEY to sbn.key", src)
        self.assertIn("KEY_REPLY_INDEX to NotifyActions.firstReplyIndexOf(sbn)", src)
        # wearable 扩容落地证据（微信/QQ 回复入口在扩展数组；SDK 33+ 泛型签名兼容写法）
        actions_src = open(ACTIONS, encoding="utf-8").read()
        self.assertIn("android.wearable.EXTENSIONS", actions_src)
        self.assertIn("getParcelableArrayList", actions_src)
        self.assertIn("Notification.Action::class.java", actions_src)

    def test_example_script_consumes_contract(self):
        src = open(EXAMPLE, encoding="utf-8").read()
        self.assertIn('args.get("key")', src)
        self.assertIn('args.get("replyIndex")', src)
        self.assertIn("notify_ops.reply(", src)
        # main 守卫：runner.run_path(run_name="__main__") 语义下执行，宿主 import 不执行
        self.assertIn('if __name__ == "__main__":', src)


class TestNotifyOps(unittest.TestCase):
    """pyassist.notify_ops 桥包装：JSON 解析 / 异常降级 / 参数透传。"""

    def test_list_active_parses_items(self):
        b = mock.Mock()
        b.agent.notifyListActive.return_value = json.dumps(
            {"ok": True, "count": 1, "items": [{"key": "k", "pkg": "p"}]})
        with mock.patch.object(notify_ops, "_bridge") as br:
            br.get_bridge.return_value = b
            items = notify_ops.list_active()
        self.assertEqual([{"key": "k", "pkg": "p"}], items)

    def test_list_active_bridge_down_returns_empty(self):
        with mock.patch.object(notify_ops, "_bridge") as br:
            br.get_bridge.side_effect = RuntimeError("no bridge")
            self.assertEqual([], notify_ops.list_active())

    def test_reply_passthrough_and_args(self):
        b = mock.Mock()
        b.agent.notifyReply.return_value = json.dumps({"ok": True, "sent": True})
        with mock.patch.object(notify_ops, "_bridge") as br:
            br.get_bridge.return_value = b
            r = notify_ops.reply("k1", 0, "收到")
        self.assertTrue(r["ok"])
        self.assertEqual(("k1", 0, "收到"), b.agent.notifyReply.call_args[0])

    def test_reply_bridge_exception_normalized(self):
        b = mock.Mock()
        b.agent.notifyReply.side_effect = RuntimeError("boom")
        with mock.patch.object(notify_ops, "_bridge") as br:
            br.get_bridge.return_value = b
            r = notify_ops.reply("k", 0, "x")
        self.assertFalse(r["ok"])
        self.assertIn("回复通道异常", r["error"])

    def test_dismiss_and_trigger_action(self):
        b = mock.Mock()
        b.agent.notifyDismiss.return_value = json.dumps({"ok": True})
        b.agent.notifyAction.return_value = json.dumps({"ok": False, "error": "是内联回复型"})
        with mock.patch.object(notify_ops, "_bridge") as br:
            br.get_bridge.return_value = b
            self.assertTrue(notify_ops.dismiss("k")["ok"])
            r = notify_ops.trigger_action("k", 1)
        self.assertFalse(r["ok"])
        self.assertEqual(("k",), b.agent.notifyDismiss.call_args[0])
        self.assertEqual(("k", 1), b.agent.notifyAction.call_args[0])


class TestExampleScriptConfirmWords(unittest.TestCase):
    """示例脚本的确认词判定（纯函数 import 直测）。"""

    @classmethod
    def setUpClass(cls):
        sys.path.insert(0, os.path.dirname(EXAMPLE))
        import phone_wechat_reply  # noqa: E402 —— 模块级无副作用（main 守卫）
        cls.mod = phone_wechat_reply

    def test_confirm_words(self):
        m = self.mod
        for yes in ("发送", "确认", "嗯", "好", "好的", "对", "可以", "行", "发吧", "是的", "嗯嗯"):
            self.assertTrue(m._is_confirm(yes), yes)
        for no in ("", "   ", "不", "不好", "别发", "取消", "算了", "不对", "先别发", "不用了"):
            self.assertFalse(m._is_confirm(no), no)


if __name__ == "__main__":
    unittest.main()
