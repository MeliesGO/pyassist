# test_rapport.py —— 好感度引擎（galgame 式关系成长）契约测试。
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestAffection(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="rapport_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("rapport"):
                del sys.modules[m]
        from pyext import rapport
        self.rp = rapport

    def test_initial_zero(self):
        self.assertEqual(0, self.rp.get_affection())
        self.assertEqual("陌生", self.rp.stage_of(0))

    def test_gain_affection(self):
        r = self.rp.add_affection("thumbs_up", now=1000.0)
        self.assertTrue(r["ok"])
        self.assertEqual(3, r["delta"])
        self.assertEqual(3, r["affection"])
        self.assertEqual("陌生", r["stage"])

    def test_lose_affection(self):
        self.rp.add_affection("interaction", now=1000.0)
        r = self.rp.lose_affection("thumbs_down", now=1000.0)
        self.assertLess(r["delta"], 0)

    def test_stage_progression(self):
        # 跨天涨（每天上限 20）
        t = 1000.0
        # 第 1 天：涨到 20 → 认识
        self.rp.add_affection("thumbs_up", delta=20, now=t)
        self.assertEqual("认识", self.rp.stage_of(20))
        # 第 2 天：涨到 50 → 熟悉
        self.rp.add_affection("thumbs_up", delta=30, now=t + 86400)
        self.assertEqual("熟悉", self.rp.stage_of(50))
        # 第 3 天：涨到 100 → 信任
        self.rp.add_affection("shared_moment", delta=50, now=t + 172800)
        self.assertEqual("信任", self.rp.stage_of(100))

    def test_level_up_detect(self):
        t = 1000.0
        self.rp.add_affection("thumbs_up", delta=18, now=t)
        r = self.rp.add_affection("thumbs_up", delta=3, now=t)
        self.assertTrue(r["leveled_up"], "跨过 20 应升级到「认识」")
        self.assertEqual("认识", r["stage"])

    def test_daily_cap(self):
        # 涨满 20 后不再涨
        for i in range(10):
            self.rp.add_affection("thumbs_up", delta=3, now=1000.0)
        self.assertEqual(20, self.rp.get_affection(now=1000.0))
        r = self.rp.add_affection("thumbs_up", now=1000.0)
        self.assertEqual(0, r["delta"], "每日上限 20")

    def test_daily_cap_reset(self):
        t1 = 1000.0
        self.rp.add_affection("thumbs_up", delta=20, now=t1)
        # 第二天可再涨
        t2 = t1 + 86400
        r = self.rp.add_affection("thumbs_up", delta=5, now=t2)
        self.assertEqual(5, r["delta"])

    def test_max_cap(self):
        # 每日上限 20 钳制下单日 delta=1000 也只涨 20——跨天累积验证 MAX_AFFECTION=1000 总上限
        t = 1000.0
        for i in range(60):
            self.rp.add_affection("thumbs_up", delta=1000, now=t + i * 86400)
        self.assertEqual(1000, self.rp.get_affection(now=t + 59 * 86400))

    def test_shared_adds_affection(self):
        r = self.rp.add_shared("一起弄了 n8n", kind="task", now=1000.0)
        self.assertTrue(r["ok"])
        self.assertGreater(r.get("affection", 0), 0)

    def test_shared_dedup_no_double(self):
        self.rp.add_shared("同一件事", now=1000.0)
        aff1 = self.rp.get_affection(now=1000.0)
        self.rp.add_shared("同一件事", now=1000.0)
        aff2 = self.rp.get_affection(now=1000.0)
        self.assertEqual(aff1, aff2, "去重不双涨")

    def test_touch_interaction(self):
        r = self.rp.touch_interaction(now=1000.0)
        self.assertGreater(r.get("delta", 0), 0)

    def test_relationship_display(self):
        # 跨天涨到 50 → 熟悉（每日上限 20，需分摊到 3 天）
        t = 1000.0
        self.rp.add_affection("thumbs_up", delta=20, now=t)
        self.rp.add_affection("thumbs_up", delta=20, now=t + 86400)
        self.rp.add_affection("thumbs_up", delta=10, now=t + 2 * 86400)
        d = self.rp.relationship_display(now=t + 2 * 86400)
        self.assertIn("好感", d)
        self.assertIn("熟悉", d)

    def test_stage_info(self):
        t = 1000.0
        self.rp.add_affection("thumbs_up", delta=20, now=t)
        self.rp.add_affection("thumbs_up", delta=20, now=t + 86400)
        self.rp.add_affection("thumbs_up", delta=10, now=t + 2 * 86400)
        info = self.rp.stage_info()
        self.assertEqual("熟悉", info["name"])
        self.assertIn("progress", info)

    def test_rapport_bits(self):
        self.rp.add_shared("一起调试", now=1000.0)
        bits = self.rp.rapport_bits(n=1)
        self.assertTrue(len(bits) >= 1)

    def test_relationship_summary_stranger_empty(self):
        # 陌生阶段（好感 0）→ 空串（心智层不注入关系块）
        self.assertEqual("", self.rp.relationship_summary(now=1000.0))

    def test_relationship_summary_mid_stage(self):
        t = 1000.0
        self.rp.add_affection("thumbs_up", delta=20, now=t)   # 20 → 认识（next=50，当日涨满）
        self.rp.add_affection("thumbs_up", delta=20, now=t + 86400)  # +20 → 40
        self.rp.add_shared("一起调试 n8n", now=t + 86400)
        s = self.rp.relationship_summary(now=t + 86400)
        self.assertIn("认识", s)
        self.assertIn("40/50", s)
        self.assertIn("共同经历 1 次", s)
        self.assertLessEqual(len(s), 100)

    def test_relationship_summary_top_stage_no_next(self):
        # 知心（好感 1000，无下一级）→ 省略 /next；每日上限 20，跨 50 天涨满
        for i in range(50):
            self.rp.add_affection("thumbs_up", delta=20, now=1000.0 + i * 86400)
        s = self.rp.relationship_summary(now=1000.0 + 50 * 86400)
        self.assertIn("知心", s)
        self.assertIn("（1000）", s)
        self.assertNotIn("/", s)

    def test_relationship_summary_no_shared_omits_count(self):
        self.rp.add_affection("thumbs_up", delta=25, now=1000.0)
        s = self.rp.relationship_summary(now=1000.0)
        self.assertIn("认识", s)
        self.assertNotIn("共同经历", s)


if __name__ == "__main__":
    unittest.main()
