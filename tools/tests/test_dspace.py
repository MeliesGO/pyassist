# test_dspace.py —— 数据空间（pyext/dspace.py，A+B Phase 1）契约用例。
# 纯标准库 SQLite，host 可跑；HOME 隔离到临时目录，不碰真机库。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-dspace-")

from pyext import dspace  # noqa: E402


class TestAppendQuery(unittest.TestCase):

    def test_append_query_roundtrip(self):
        rid = dspace.append("w", {"kg": 72.5}, ts=1700000000000)
        self.assertIsInstance(rid, int)
        rows = dspace.query("w")
        self.assertEqual(1, len(rows))
        self.assertEqual(1700000000000, rows[0]["ts"])
        self.assertEqual(72.5, rows[0]["kg"])

    def test_non_dict_data_rejected(self):
        with self.assertRaises(ValueError):
            dspace.append("w", [1, 2])
        with self.assertRaises(ValueError):
            dspace.append("w", "scalars")
        with self.assertRaises(ValueError):
            dspace.append("  ", {"a": 1})

    def test_order_and_limit(self):
        for i in range(5):
            dspace.append("o", {"i": i}, ts=1700000000000 + i * 1000)
        asc = dspace.query("o", limit=3, order="asc")
        self.assertEqual([0, 1, 2], [r["i"] for r in asc])
        desc = dspace.query("o", limit=3, order="desc")
        self.assertEqual([4, 3, 2], [r["i"] for r in desc])

    def test_relative_since(self):
        dspace.append("s", {"v": 1}, ts=int(__import__("time").time() * 1000) - 3600 * 1000)   # 1h 前
        dspace.append("s", {"v": 2}, ts=1700000000000)                                        # 2023
        self.assertEqual([1], [r["v"] for r in dspace.query("s", since="-2h")])
        self.assertEqual(2, len(dspace.query("s")))

    def test_where_and_fields(self):
        dspace.append("f", {"city": "杭州", "temp": 30})
        dspace.append("f", {"city": "上海", "temp": 25})
        rows = dspace.query("f", where={"city": "杭州"}, fields=["temp"])
        self.assertEqual(1, len(rows))
        self.assertEqual({"temp": 30, "ts": rows[0]["ts"]}, rows[0])

    def test_bad_time_format(self):
        with self.assertRaises(ValueError):
            dspace.query("w", since="7d")  # 缺负号
        with self.assertRaises(ValueError):
            dspace.query("w", since="-7x")


class TestAggregation(unittest.TestCase):

    def setUp(self):
        dspace.delete("a")  # 测试类共享一个临时库：先清掉同类里其他用例写入的行
        # daily(days=30) 窗口 = 最近 30 天，必须用"现在"附近的时间戳
        base = int(__import__("time").time() * 1000) - 3600 * 1000
        dspace.append("a", {"v": 10}, ts=base)
        dspace.append("a", {"v": 20}, ts=base)
        dspace.append("a", {"v": "skip"}, ts=base)   # 非数值行跳过
        dspace.append("a", {"v": 5}, ts=base)

    def test_stats(self):
        s = dspace.stats("a", "v")
        self.assertEqual(3, s["count"])
        self.assertEqual(35, s["sum"])
        self.assertAlmostEqual(35 / 3, s["avg"])
        self.assertEqual(5, s["min"])
        self.assertEqual(20, s["max"])

    def test_daily_groups_by_local_day(self):
        out = dspace.daily("a", "v", days=30)
        self.assertEqual(1, len(out))  # 三条同一天
        self.assertEqual(3, out[0]["count"])
        import time as _t
        self.assertEqual(_t.localtime().tm_year, int(out[0]["day"][:4]))

    def test_empty(self):
        s = dspace.stats("a", "missing")
        self.assertEqual(0, s["count"])
        self.assertIsNone(s["avg"])


class TestSpacesDelete(unittest.TestCase):

    def test_spaces_and_delete(self):
        dspace.append("x", {"v": 1}, ts=1700000000000)
        dspace.append("y", {"v": 2}, ts=1700000001000)
        names = {s["space"] for s in dspace.spaces()}
        self.assertIn("x", names)
        self.assertIn("y", names)
        by_name = {s["space"]: s for s in dspace.spaces()}
        self.assertEqual(1700000001000, by_name["y"]["last_ts"])
        # before 删旧行
        self.assertEqual(1, dspace.delete("y", before=1700000002000))
        self.assertEqual(0, len(dspace.query("y")))
        # 整空间删除
        self.assertEqual(1, dspace.delete("x"))
        self.assertNotIn("x", {s["space"] for s in dspace.spaces()})


if __name__ == "__main__":
    unittest.main()
