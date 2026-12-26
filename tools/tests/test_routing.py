# test_routing.py —— 算力路由（心智三件套收口面，方案 §五）契约测试。
# 覆盖：默认基线 / routing.json 覆盖合并与非法忽略 / set_override（基线摘除语义）/
# mind 与 memhook 的路由裁决接线（源码契约 + 行为）/ 埋点。
import json
import os
import time
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")


class RoutingTestBase(unittest.TestCase):
    """HOME 存取对称 + PYASSIST_WS 指向临时工作区。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self._old_ws = os.environ.get("PYASSIST_WS")
        self.tmp = tempfile.mkdtemp(prefix="routing_")
        os.environ["HOME"] = self.tmp
        self.ws = tempfile.mkdtemp(prefix="routing_ws_")
        os.environ["PYASSIST_WS"] = self.ws
        for m in list(sys.modules):
            if m.endswith(("routing", "mind", "memhook", "dspace", "forge", "memdb")):
                del sys.modules[m]
        from pyext import routing
        self.rt = routing

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home
        if self._old_ws is not None:
            os.environ["PYASSIST_WS"] = self._old_ws
        else:
            os.environ.pop("PYASSIST_WS", None)

    def _write_ws(self, data):
        with open(os.path.join(self.ws, "routing.json"), "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)


class TestTable(RoutingTestBase):
    """默认基线与覆盖合并。"""

    def test_defaults_baseline(self):
        table = self.rt.load_table()
        self.assertEqual("cloud", table["chat_agent"])
        self.assertEqual("local_small", table["mind_digest"])
        self.assertEqual("micro", table["notify_score"])
        self.assertEqual("rule", table["intent_pre_route"])

    def test_override_merge_and_invalid_ignored(self):
        self._write_ws({"overrides": {"mind_digest": "rule",
                                      "bogus_fn": "cloud",
                                      "chat_agent": "不存在的档"}})
        table = self.rt.load_table()
        self.assertEqual("rule", table["mind_digest"], "合法覆盖生效")
        self.assertNotIn("bogus_fn", table, "未登记 fn 忽略")
        self.assertEqual("cloud", table["chat_agent"], "非法档位忽略（保基线）")

    def test_resolve_source_flag(self):
        self.assertEqual("default", self.rt.resolve("chat_agent")["source"])
        self._write_ws({"overrides": {"chat_agent": "local_big"}})
        r = self.rt.resolve("chat_agent")
        self.assertEqual(("local_big", "override"), (r["tier"], r["source"]))

    def test_resolve_unregistered(self):
        r = self.rt.resolve("nope")
        self.assertEqual(("auto", "unregistered"), (r["tier"], r["source"]))

    def test_set_override_and_baseline_removal(self):
        self.assertTrue(self.rt.set_override("mind_digest", "rule")["ok"])
        self.assertEqual("rule", self.rt.resolve("mind_digest")["tier"])
        # 设回基线 → 摘除覆盖（文件不留无意义键）
        self.rt.set_override("mind_digest", "local_small")
        data = json.load(open(os.path.join(self.ws, "routing.json"), encoding="utf-8"))
        self.assertNotIn("mind_digest", data["overrides"])
        self.assertFalse(self.rt.set_override("nope", "rule")["ok"])

    def test_set_override_preserves_other_fields_and_uses_locked_atomic_write(self):
        self._write_ws({"overrides": {"chat_agent": "cloud"}, "custom": 1})
        self.assertTrue(self.rt.set_override("mind_digest", "rule")["ok"])
        data = json.load(open(os.path.join(self.ws, "routing.json"), encoding="utf-8"))
        self.assertEqual(1, data["custom"])
        self.assertEqual("cloud", data["overrides"]["chat_agent"])
        self.assertEqual("rule", data["overrides"]["mind_digest"])
        self.assertTrue(os.path.exists(os.path.join(self.ws, "routing.json.lock")))
        leftovers = [n for n in os.listdir(self.ws) if n.startswith("routing.json.") and n.endswith(".tmp")]
        self.assertEqual([], leftovers)


class TestWiring(RoutingTestBase):
    """消费方裁决接线。"""

    def _seed_notify(self):
        from pyext import dspace
        dspace.append("notify", {"package": "com.cainiao", "title": "菜鸟驿站",
                                 "text": "取件码 2468"}, ts=time.time() * 1000)

    def test_mind_respects_rule_tier(self):
        from pyext import mind
        self._write_ws({"overrides": {"mind_digest": "rule"}})
        self._seed_notify()
        with mock.patch.object(mind, "_server_healthy", return_value=True), \
             mock.patch.object(mind, "_llm_digest") as dg:
            r = mind.daily_batch()
        self.assertEqual("rule", r["via"], "路由 rule → 直接跳过 LLM")
        dg.assert_not_called()

    def test_memhook_respects_rule_tier(self):
        from pyext import memhook
        self._write_ws({"overrides": {"notify_score": "rule"}})
        with mock.patch("pyassist._bridge") as br, \
             mock.patch("pyext.forge.score") as sc:
            br.get_bridge.return_value.chat.post.return_value = json.dumps({"ok": True})
            r = memhook.hook("某 App", "规则未覆盖但模型高置信的内容")
        sc.assert_not_called(), "路由 rule → 打分器跳过"

    def test_record_writes_dspace(self):
        self.rt.record("mind_digest", "llm", ok=True)
        from pyext import dspace
        rows = dspace.query("routing", limit=5)
        self.assertTrue(any(x.get("fn") == "mind_digest" for x in rows), "埋点落 dspace routing")


class TestContract(RoutingTestBase):

    def test_mind_digest_routed(self):
        src = open(os.path.join(ROOT, "app", "src", "main", "python", "pyext", "mind.py"),
                   encoding="utf-8").read()
        self.assertIn('routing.resolve("mind_digest")', src, "mind 消化批必须经路由裁决")

    def test_memhook_score_routed(self):
        src = open(os.path.join(ROOT, "app", "src", "main", "python", "pyext", "memhook.py"),
                   encoding="utf-8").read()
        self.assertIn('resolve("notify_score")', src, "打分器必须经路由裁决")

    def test_module_registered(self):
        from pyext import apiinfo
        self.assertIn("routing", apiinfo.PYEXT_MODULES)


if __name__ == "__main__":
    unittest.main()
