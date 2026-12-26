# test_memdb_forget_safety.py —— memory_forget(keyword) 批删止血契约（P0）。
# 背景：keyword 走无界 LIKE 批删，宽泛关键词（"的"/"%"/"_"）一次可清空真相源，且无备份不可恢复。
# 契约：① 关键词按字面匹配（% _ \\ 转义，不作通配符）② 单次命中 >_MAX_FORGET_BATCH 拒删并回报
# matched ③ 小批量/按 id 删不受影响。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import memdb  # noqa: E402


class TestForgetKeywordSafety(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.db = memdb.MemoryDB(os.path.join(self._tmp.name, "m.db"))
        memdb.invalidate_cache(os.path.join(self._tmp.name, "m.db"))

    def tearDown(self):
        memdb.invalidate_cache(os.path.join(self._tmp.name, "m.db"))
        self._tmp.cleanup()

    def test_wildcard_percent_is_literal(self):
        # 关键词 "%" 旧实现 LIKE '%%%' 命中全表；现在按字面匹配含 % 字符的内容
        self.db.remember("knowledge", "折扣 50% 优惠券")
        self.db.remember("knowledge", "普通记忆一条")
        r = self.db.forget(keyword="%")
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["deleted"])
        rest = self.db.recall("普通记忆", top_k=5, min_score=0.0)
        self.assertEqual(1, len(rest))

    def test_wildcard_underscore_is_literal(self):
        self.db.remember("knowledge", "变量名 a_b_c 记录")
        self.db.remember("knowledge", "变量名 abc 记录")
        r = self.db.forget(keyword="a_b")
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["deleted"])

    def test_over_limit_refuses_and_reports_matched(self):
        # 25 条命中 > 上限 20 → 拒删，一条不动，回报 matched
        for i in range(25):
            self.db.remember("knowledge", "批量条目 %02d 共有词根" % i)
        r = self.db.forget(keyword="共有词根")
        self.assertFalse(r["ok"])
        self.assertEqual(25, r["matched"])
        self.assertIn("超过单次上限", r["error"])
        self.assertEqual(25, self.db.stats()["total"])   # 全部保留

    def test_small_batch_still_deletes(self):
        for i in range(5):
            self.db.remember("knowledge", "少量条目 %d 罕用词" % i)
        r = self.db.forget(keyword="罕用词")
        self.assertTrue(r["ok"])
        self.assertEqual(5, r["deleted"])
        self.assertEqual(0, self.db.stats()["total"])

    def test_by_id_path_unchanged(self):
        res = self.db.remember("knowledge", "按 id 删这条")
        r = self.db.forget(memory_id=res["id"])
        self.assertTrue(r["ok"])
        self.assertEqual(0, self.db.stats()["total"])

    def test_backslash_escaped_not_pattern(self):
        # 关键词含反斜杠：旧实现 \ 会把转义引出意外匹配；现在按字面
        self.db.remember("knowledge", r"path\not special")
        self.db.remember("knowledge", "pathXnot special")
        r = self.db.forget(keyword=r"\n")
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["deleted"])


if __name__ == "__main__":
    unittest.main()
