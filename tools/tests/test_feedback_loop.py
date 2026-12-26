# test_feedback_loop.py —— 反馈→记忆写回（飞轮 P0）契约测试。
# 赞踩调权 / 采纳写 user_pref / 忽略记拒 / 阈值删除。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


def _setup(tmp):
    os.environ["HOME"] = tmp


class TestFeedbackLoop(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="feedback_")
        _setup(self.tmp)
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("feedback", "memdb", "playbook", "proactive")):
                del sys.modules[m]
        from pyext import memdb
        self.memdb = memdb
        from pyext import feedback
        self.fb = feedback

    def test_thumbs_up_adjusts_related(self):
        # 先存一条记忆
        self.memdb.db().remember("knowledge", "用户偏好：用简短回答")
        hits = self.memdb.db().recall("简短回答", top_k=3, min_score=0.0)
        self.assertTrue(hits)
        mid = hits[0]["id"]
        r = self.fb.on_thumbs("简短回答", score=1, task="简短回答")
        self.assertTrue(r["ok"])
        self.assertGreaterEqual(r["adjusted"], 1)
        # user_adj 已写入
        hits2 = self.memdb.db().recall("简短回答", top_k=3, min_score=0.0)
        meta = hits2[0].get("meta") or {}
        self.assertGreater(float(meta.get("user_adj") or 0), 0)

    def test_thumbs_down_adjusts_down(self):
        self.memdb.db().remember("knowledge", "用户喜欢长篇大论")
        r = self.fb.on_thumbs("长篇大论", score=-1, task="长篇大论")
        self.assertTrue(r["ok"])
        self.assertGreaterEqual(r["adjusted"], 1)

    def test_thumbs_down_deep_deletes(self):
        # 反复踩到阈值 → 删除
        self.memdb.db().remember("knowledge", "讨厌的东西 XYZ123")
        for _ in range(3):
            self.fb.on_thumbs("讨厌的东西 XYZ123", score=-1, task="XYZ123")
        hits = self.memdb.db().recall("XYZ123", top_k=3, min_score=0.0)
        # 要么删了，要么 user_adj 到 clamp 下限
        if hits:
            meta = hits[0].get("meta") or {}
            self.assertLessEqual(float(meta.get("user_adj") or 0), -0.3)

    def test_thumbs_up_no_hit_saves_pref(self):
        # 无相关记忆时点赞 → 沉淀 user_pref
        r = self.fb.on_thumbs("这是一个全新的偏好主题 ABC", score=1, task="ABC")
        self.assertTrue(r["ok"])
        self.assertGreaterEqual(r["saved"], 1)

    def test_score_zero_noop(self):
        r = self.fb.on_thumbs("随便", score=0)
        self.assertEqual(0, r["adjusted"])

    def test_proposal_adopted_writes_pref(self):
        r = self.fb.on_proposal("每天 8 点整理错题", adopted=True)
        self.assertTrue(r["ok"])
        self.assertEqual("adopted", r["action"])
        # 手册里应有 user_pref
        from pyext import playbook
        entries = playbook.load()["entries"]
        self.assertTrue(any(e["cat"] == "user_pref" and "错题" in e["text"] for e in entries))

    def test_proposal_ignored_marks_rejected(self):
        r = self.fb.on_proposal("每天 3 点叫我起床", adopted=False)
        self.assertTrue(r["ok"])
        from pyext import proactive
        self.assertTrue(proactive.was_rejected("proposal_每天 3 点叫我起床"[:20]))

    def test_empty_task_safe(self):
        r = self.fb.on_proposal("", adopted=True)
        self.assertTrue(r["ok"])

    def test_meta_adj_includes_user_adj(self):
        # _meta_adj 读 user_adj
        import json as _json
        from pyext import memdb as _m
        adj = _m._meta_adj(_json.dumps({"user_adj": 0.2}))
        self.assertAlmostEqual(0.2, adj, places=2)
        adj2 = _m._meta_adj(_json.dumps({"user_adj": 0.2, "completed": True}))
        self.assertAlmostEqual(0.25, adj2, places=2)
        # clamp
        adj3 = _m._meta_adj(_json.dumps({"user_adj": 99}))
        self.assertAlmostEqual(0.4, adj3, places=2)


if __name__ == "__main__":
    unittest.main()
