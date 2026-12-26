# test_memcheck.py —— 记忆完整性巡检契约（NightOps memcheck 阶段）。
# ① 真相源对账：health().total 透传；② 抽样召回全空 + 有条目 → 判异常并 invalidate_cache；
# ③ 正常零告警；④ 有异常 → chat_post 告警且返回 alerted=True。
import json
import os
import sys
import tempfile
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-memcheck-")

from pyext import memcheck  # noqa: E402


def _patch_memdb(fake):
    """打桩 pyext.memdb：既要换 sys.modules，也要换 pyext 包属性（from pyext import memdb
    在包已加载时走属性不走 sys.modules，只 patch 后者会漏）。"""
    import pyext
    return mock.patch.dict(sys.modules, {"pyext.memdb": fake}), \
        mock.patch.object(pyext, "memdb", fake, create=True)


class TestMemcheck(unittest.TestCase):

    def test_ok_when_recall_hits(self):
        fake = types.ModuleType("pyext.memdb")
        fake.health = lambda: {"ok": True, "engine": "sqlite+brutevec", "total": 10, "by_kind": {}}
        fake.db = lambda: mock.Mock(recall=lambda *a, **k: [{"id": 1, "score": 0.5}])
        fake.invalidate_cache = mock.Mock()
        p1, p2 = _patch_memdb(fake)
        with p1, p2:
            r = memcheck.check()
        self.assertTrue(r["ok"])
        self.assertFalse(r["alerted"])
        self.assertEqual(10, r["sqlite"]["total"])
        self.assertEqual(5, r["sqlite"]["probes_hit"])
        fake.invalidate_cache.assert_not_called()

    def test_all_miss_with_entries_is_problem_and_heals(self):
        fake = types.ModuleType("pyext.memdb")
        fake.health = lambda: {"ok": True, "engine": "sqlite+brutevec", "total": 100, "by_kind": {}}
        fake.db = lambda: mock.Mock(recall=lambda *a, **k: [])
        fake.invalidate_cache = mock.Mock()
        alerts = []
        p1, p2 = _patch_memdb(fake)
        with p1, p2, mock.patch.object(memcheck, "_alert", side_effect=lambda t, x: alerts.append((t, x))):
            r = memcheck.check()
        self.assertFalse(r["ok"])
        self.assertTrue(r["alerted"])
        self.assertEqual(1, len(alerts))
        self.assertIn("抽样召回全空", alerts[0][1])
        self.assertEqual("invalidate_cache", r["sqlite"].get("healed"))
        fake.invalidate_cache.assert_called_once()

    def test_empty_db_no_alert(self):
        fake = types.ModuleType("pyext.memdb")
        fake.health = lambda: {"ok": True, "engine": "sqlite+brutevec", "total": 0, "by_kind": {}}
        fake.db = lambda: mock.Mock(recall=lambda *a, **k: [])
        fake.invalidate_cache = mock.Mock()
        p1, p2 = _patch_memdb(fake)
        with p1, p2, mock.patch.object(memcheck, "_alert") as al:
            r = memcheck.check()
        self.assertTrue(r["ok"], "空库是合法状态（新机/清空），不该告警")
        al.assert_not_called()

    def test_stats_fail_is_problem(self):
        fake = types.ModuleType("pyext.memdb")
        fake.health = lambda: {"ok": True, "engine": "sqlite+brutevec", "total": -1,
                               "by_kind": {"error": "db locked"}}
        fake.db = lambda: mock.Mock(recall=lambda *a, **k: [])
        fake.invalidate_cache = mock.Mock()
        p1, p2 = _patch_memdb(fake)
        with p1, p2, mock.patch.object(memcheck, "_alert"):
            r = memcheck.check()
        self.assertFalse(r["ok"])
        self.assertTrue(any("真相源" in p for p in r["problems"]))


if __name__ == "__main__":
    unittest.main()
