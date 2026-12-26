# test_memdb_perf.py —— 向量库降级兜底（zvec 不可用 → pyext/memdb SQLite 引擎）性能升级基准。
# ① BruteVecIndex 索引本体：1 万条 512 维合成向量，search 延迟上限 300ms + 召回正确性（自体最近邻）；
# ② MemoryDB 生产形态（256 维哈希嵌入）：1 万条库上 recall 热路径 < 300ms（冷路径含首次装载，只报数）；
# ③ 新实现对拍旧逐行算法（2 千条真实内容，ids 与分数完全一致——含 kind 过滤/反馈权重/阈值语义）；
# ④ 缓存增量维护：remember/forget 后召回即时可见/消失（缓存不是只读快照）。
import json
import os
import random
import sqlite3
import sys
import tempfile
import time
import unittest
from array import array

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import memdb  # noqa: E402
from pyext.brutevec import BruteVecIndex  # noqa: E402

_PERF_BUDGET_S = 0.3  # 目标：万条 512 维 recall < 300ms


def _norm_vec(dim, rnd):
    v = [rnd.gauss(0, 1) for _ in range(dim)]
    n = sum(x * x for x in v) ** 0.5 or 1.0
    return [x / n for x in v]


def _reference_recall(db_path, query, kind=None, top_k=5, min_score=memdb._MIN_SCORE):
    """旧逐行实现照抄（SQL 全表取行 + 逐行 BLOB 解码 + zip 生成器点积），作为对拍基准。"""
    feats = memdb._features(query)
    if not feats:
        return []
    qv = memdb._embed(query)
    qk = set(feats.keys())
    conn = sqlite3.connect(db_path)
    sql = "SELECT id, kind, content, meta, vec, kws FROM memories"
    args = ()
    if kind:
        sql += " WHERE kind = ?"
        args = (kind,)
    rows = conn.execute(sql, args).fetchall()
    conn.close()
    scored = []
    for rid, k, content, meta_json, vb, kb in rows:
        v = array("f")
        v.frombytes(vb)
        cos = sum(x * y for x, y in zip(qv, v))
        kk = set((kb or "").split())
        overlap = len(qk & kk) / (len(qk | kk) or 1)
        score = 0.75 * cos + 0.25 * overlap
        meta_d = {}
        try:
            meta_d = json.loads(meta_json) if meta_json else {}
        except Exception:
            meta_d = {}
        if meta_d.get("completed") is True:
            score += 0.05
        elif meta_d.get("completed") is False:
            score -= 0.05
        if score >= min_score:
            scored.append({"id": rid, "kind": k, "score": round(score, 3)})
    scored.sort(key=lambda x: -x["score"])
    return scored[:max(1, top_k)]


class TestBruteVecPerf(unittest.TestCase):
    """ANN 缝索引本体：万条 512 维暴力检索 < 300ms（zvec 兜底回路的核心算子）。"""

    def test_search_10k_512d(self):
        rnd = random.Random(42)
        n, dim = 10000, 512
        idx = BruteVecIndex()
        vecs = []
        for i in range(n):
            v = _norm_vec(dim, rnd)
            vecs.append(v)
            idx.add("k%d" % i, v)
        self.assertEqual(n, len(idx))
        # 召回正确性：以第 4242 条向量为查询，最近邻必须是它自己（归一化向量自点积 = 1）
        t0 = time.perf_counter()
        top = idx.search(vecs[4242], topk=5)
        dt = time.perf_counter() - t0
        print("[perf] BruteVecIndex %d条×%d维 search: %.0fms" % (n, dim, dt * 1000))
        self.assertLess(dt, _PERF_BUDGET_S)
        self.assertEqual("k4242", top[0][0])
        self.assertAlmostEqual(1.0, top[0][1], places=3)


class TestMemoryDBPerf(unittest.TestCase):
    """生产形态端到端：1 万条 256 维（哈希嵌入维度）库上 recall 热路径 < 300ms。"""

    def test_recall_10k_256d(self):
        rnd = random.Random(7)
        tmp = tempfile.mkdtemp(prefix="memdb-perf-")
        path = os.path.join(tmp, "bench.db")
        db = memdb.MemoryDB(path)  # 建表
        n, dim = 10000, memdb._DIM
        rows = []
        for i in range(n):
            blob = array("f", _norm_vec(dim, rnd)).tobytes()
            rows.append(("knowledge", "合成记忆条目 %d 号" % i, "{}", blob, "合成%d" % i, 0, 1.0, 1.0))
        with db._lock, db._conn:
            db._conn.executemany(
                "INSERT INTO memories(kind, content, meta, vec, kws, hits, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?)", rows)

        t0 = time.perf_counter()  # 冷路径：首次召回含全量装载
        db.recall("合成记忆", top_k=5)
        cold = time.perf_counter() - t0
        t0 = time.perf_counter()  # 热路径：纯内存扫描
        out = db.recall("合成记忆", top_k=5)
        warm = time.perf_counter() - t0
        print("[perf] MemoryDB %d条×%d维 recall: 冷 %.0fms（含装载）/ 热 %.0fms"
              % (n, dim, cold * 1000, warm * 1000))
        self.assertLess(warm, _PERF_BUDGET_S)
        self.assertTrue(out)


class TestMemoryDBParity(unittest.TestCase):
    """新旧实现对拍：同库同查询，新缓存实现与旧逐行算法 ids+分数完全一致。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="memdb-parity-")
        self.path = os.path.join(self.tmp, "parity.db")
        db = memdb.MemoryDB(self.path)
        rnd = random.Random(3)
        topics = ["带伞出门", "周报邮件", "充电提醒", "美式咖啡", "定时脚本", "天气预报",
                  "静音勿扰", "pip 安装", "中药忌口", "客厅充电"]
        kinds = ["knowledge", "experience", "preference"]
        rows = []
        for i in range(2000):
            content = "%s 事项第 %d 号" % (rnd.choice(topics), i)
            meta = {}
            if i % 7 == 0:
                meta["completed"] = True
            elif i % 11 == 0:
                meta["completed"] = False
            blob = memdb._embed(content).tobytes()
            kws = " ".join(memdb._features(content).keys())
            rows.append((rnd.choice(kinds), content, json.dumps(meta, ensure_ascii=False),
                         blob, kws, 0, 1.0, 1.0))
        with db._lock, db._conn:  # 单事务批量灌库（逐行 commit 会 fsync 2000 次，分钟级）
            db._conn.executemany(
                "INSERT INTO memories(kind, content, meta, vec, kws, hits, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?)", rows)
        self.db = db

    def _assert_parity(self, query, **kw):
        new = [{"id": r["id"], "kind": r["kind"], "score": r["score"]}
               for r in self.db.recall(query, **kw)]
        old = _reference_recall(self.path, query, **kw)
        self.assertEqual(old, new)

    def test_parity_plain(self):
        self._assert_parity("带伞", top_k=5)

    def test_parity_kind_filter(self):
        self._assert_parity("充电", kind="experience", top_k=5)

    def test_parity_min_score(self):
        self._assert_parity("咖啡", top_k=10, min_score=0.05)

    def test_parity_empty_features(self):
        self.assertEqual([], self.db.recall("！！！", top_k=5))

    def test_cache_incremental_updates(self):
        """缓存非只读快照：remember 即时可见、forget 即时消失（装载后的增量维护）。"""
        r1 = self.db.recall("雨伞", top_k=3)  # 触发装载
        r = self.db.remember("knowledge", "下雨天一定要带长柄雨伞", {"completed": True})
        self.assertTrue(r["ok"])
        ids = [x["id"] for x in self.db.recall("长柄雨伞", top_k=3)]
        self.assertIn(r["id"], ids)
        d = self.db.forget(memory_id=r["id"])
        self.assertEqual(1, d["deleted"])
        ids = [x["id"] for x in self.db.recall("长柄雨伞", top_k=3)]
        self.assertNotIn(r["id"], ids)


if __name__ == "__main__":
    unittest.main()
