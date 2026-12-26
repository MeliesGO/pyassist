# test_vdb_adapter.py —— P1 向量库 zvec 适配层用例（pyext/memdb 的 ZvecMemoryDB + db() 路由 + 迁移器）。
# 桥（pyassist.vdb）全部 mock：验证融合打分（距离→相似度/FTS 归一化/反馈权重）、
# kind 过滤、关键词模糊删、引擎路由与 SQLite→zvec 迁移幂等。
import array as _array
import json
import os
import sqlite3
import sys
import tempfile
import types
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyassist  # noqa: E402
from pyext import memdb  # noqa: E402


def _fake_vdb_module(recall_results=None, batch_capture=None, available=True):
    """伪造 pyassist.vdb 模块：记录 remember/forget 调用，recall 返回罐装结果。"""
    m = types.ModuleType("pyassist.vdb")
    m.calls = {"remember": [], "forget": [], "batch": batch_capture}
    m._recall_results = recall_results or {}

    m.available = lambda: available
    m.remember = lambda content, kind="knowledge", meta=None, space=None, pk=None, vec=None, hits=0: (
        m.calls["remember"].append({"content": content, "kind": kind, "space": space, "pk": pk}),
        {"ok": True, "pk": pk or "fakepk", "rejected_quota": False})[1]

    def recall(query=None, vec=None, space=None, topk=5):
        key = "vec" if vec is not None else "fts"
        return [dict(r) for r in m._recall_results.get(key, [])]

    m.recall = recall
    m.forget = lambda pks, space=None: (m.calls["forget"].append(list(pks)), len(pks))[1]
    m.stats = lambda: {"total": 42}
    m.batch_upsert = lambda docs: (batch_capture.extend(docs) if batch_capture is not None else None, len(docs))[1]
    return m


class TestZvecMemoryDB(unittest.TestCase):
    def setUp(self):
        self._old = sys.modules.get("pyassist.vdb")
        self.addCleanup(self._restore)
        self.db = memdb.ZvecMemoryDB()

    def _restore(self):
        if self._old is not None:
            sys.modules["pyassist.vdb"] = self._old
        else:
            sys.modules.pop("pyassist.vdb", None)

    def _install(self, fake):
        sys.modules["pyassist.vdb"] = fake
        pyassist.vdb = fake

    def test_remember_routes_agent_space(self):
        fake = _fake_vdb_module()
        self._install(fake)
        r = self.db.remember("knowledge", "明天带伞", {"completed": True})
        self.assertTrue(r["ok"])
        call = fake.calls["remember"][0]
        self.assertEqual("agent", call["space"])
        self.assertEqual("knowledge", call["kind"])

    def test_recall_merges_dense_and_fts_with_feedback(self):
        fake = _fake_vdb_module(recall_results={
            # zvec 稠密 score 是余弦距离：0.1 → 相似度 0.9
            "vec": [
                {"pk": "a", "score": 0.1, "kind": "knowledge", "content": "带伞", "meta": "", "hits": 0, "updated_at": 1},
                {"pk": "b", "score": 0.5, "kind": "preference", "content": "咖啡", "meta": "", "hits": 0, "updated_at": 2},
            ],
            # FTS 归一化：a 满分、b 半分
            "fts": [
                {"pk": "a", "score": 2.0, "kind": "knowledge", "content": "带伞", "meta": "", "hits": 0, "updated_at": 1},
                {"pk": "b", "score": 1.0, "kind": "preference", "content": "咖啡", "meta": "", "hits": 0, "updated_at": 2},
            ],
        })
        self._install(fake)
        out = self.db.recall("带伞", top_k=5)
        by_pk = {r["id"]: r for r in out}
        # a: 0.7*0.9 + 0.3*1.0 = 0.93；b: 0.7*0.5 + 0.3*0.5 = 0.5
        self.assertAlmostEqual(0.93, by_pk["a"]["score"], places=2)
        self.assertAlmostEqual(0.50, by_pk["b"]["score"], places=2)
        self.assertEqual("a", out[0]["id"])

    def test_recall_completed_boost_and_kind_filter(self):
        fake = _fake_vdb_module(recall_results={
            "vec": [
                {"pk": "a", "score": 0.2, "kind": "experience", "content": "x", "meta": json.dumps({"completed": True}), "hits": 0, "updated_at": 1},
                {"pk": "b", "score": 0.2, "kind": "knowledge", "content": "y", "meta": json.dumps({"completed": False}), "hits": 0, "updated_at": 2},
            ],
            "fts": [],
        })
        self._install(fake)
        out = self.db.recall("x", top_k=5)
        by_pk = {r["id"]: r for r in out}
        self.assertAlmostEqual(0.7 * 0.8 + 0.05, by_pk["a"]["score"], places=2)
        self.assertAlmostEqual(0.7 * 0.8 - 0.05, by_pk["b"]["score"], places=2)
        # kind 过滤
        only_exp = self.db.recall("x", kind="experience", top_k=5)
        self.assertEqual(["a"], [r["id"] for r in only_exp])

    def test_recall_min_score_filters_noise(self):
        fake = _fake_vdb_module(recall_results={
            "vec": [{"pk": "a", "score": 1.9, "kind": "knowledge", "content": "x", "meta": "", "hits": 0, "updated_at": 1}],  # 距离 1.9 → 相似度≈0
            "fts": [],
        })
        self._install(fake)
        self.assertEqual([], self.db.recall("不相关查询", top_k=5))

    def test_forget_by_id_and_keyword(self):
        fake = _fake_vdb_module(recall_results={
            "vec": [],
            "fts": [
                {"pk": "a", "score": 1.0, "kind": "knowledge", "content": "喜欢美式咖啡", "meta": "", "hits": 0, "updated_at": 1},
                {"pk": "b", "score": 0.9, "kind": "knowledge", "content": "完全不沾边", "meta": "", "hits": 0, "updated_at": 2},
            ],
        })
        self._install(fake)
        r = self.db.forget(memory_id="a")
        self.assertEqual(1, r["deleted"])
        # keyword：FTS 召回 a/b，但子串复核只有 a 含「咖啡」→ 只删 a
        r = self.db.forget(keyword="咖啡")
        self.assertEqual(1, r["deleted"])
        self.assertEqual(["a"], fake.calls["forget"][-1])

    def test_remember_dual_writes_sqlite_shadow(self):
        """P2 双写保温：zvec 写入成功时同步写旧 SQLite（降级时新记忆也在）。"""
        import tempfile
        home = tempfile.mkdtemp(prefix="pyassist-shadow-")
        old_home = os.environ.get("HOME")
        os.environ["HOME"] = home
        memdb.ZvecMemoryDB._SHADOW = None
        self.addCleanup(self._reset_shadow, old_home)
        fake = _fake_vdb_module()
        self._install(fake)
        r = self.db.remember("knowledge", "双写保温测试条目", {})
        self.assertTrue(r["ok"])
        shadow = memdb.MemoryDB(os.path.join(home, "agent_memory.db"))
        out = shadow.recall("双写保温", top_k=3)
        self.assertTrue(any("双写保温测试条目" in x["content"] for x in out))

    def _reset_shadow(self, old_home):
        memdb.ZvecMemoryDB._SHADOW = None
        if old_home:
            os.environ["HOME"] = old_home


class TestVdbBench(unittest.TestCase):
    """基准模块：zvec 不可用（降级/禁用）时安全跳过，不炸不污染。"""

    def test_bench_skips_without_zvec(self):
        import io
        from contextlib import redirect_stdout
        from pyext import vdbbench
        fake = _fake_vdb_module(available=False)
        old = sys.modules.get("pyassist.vdb")
        sys.modules["pyassist.vdb"] = fake
        pyassist.vdb = fake
        self.addCleanup(lambda: sys.modules.__setitem__("pyassist.vdb", old) if old
                        else sys.modules.pop("pyassist.vdb", None))
        buf = io.StringIO()
        with redirect_stdout(buf):
            vdbbench.main()
        self.assertIn("跳过基准", buf.getvalue())


class TestDbRouting(unittest.TestCase):
    """db() 单例路由（P0 换底 2026-10-15）：恒为 SQLite+BruteVec 真相源，zvec 可用性不再影响选型。"""

    def setUp(self):
        self._db = memdb._DB
        memdb._DB = None
        self.addCleanup(self._restore)

    def _restore(self):
        memdb._DB = self._db

    def test_always_sqlite_even_if_zvec_ok(self):
        old = memdb._zvec_ok
        memdb._zvec_ok = lambda: True
        try:
            self.assertIsInstance(memdb.db(), memdb.MemoryDB)
        finally:
            memdb._zvec_ok = old

    def test_always_sqlite_when_zvec_unavailable(self):
        old = memdb._zvec_ok
        memdb._zvec_ok = lambda: False
        try:
            self.assertIsInstance(memdb.db(), memdb.MemoryDB)
        finally:
            memdb._zvec_ok = old

    def test_health_reports_sqlite_truth(self):
        import tempfile
        home = tempfile.mkdtemp(prefix="pyassist-health-")
        old_home = os.environ.get("HOME")
        os.environ["HOME"] = home
        try:
            h = memdb.health()
            self.assertTrue(h["ok"])
            self.assertEqual("sqlite+brutevec", h["engine"])
            self.assertEqual("optional", h["zvec_role"])
            self.assertEqual(0, h["total"])
        finally:
            if old_home:
                os.environ["HOME"] = old_home


class TestMigration(unittest.TestCase):
    def test_migrate_sqlite_to_zvec_idempotent(self):
        home = tempfile.mkdtemp(prefix="pyassist-mig-")
        old_home = os.environ.get("HOME")
        os.environ["HOME"] = home
        self.addCleanup(lambda: os.environ.__setitem__("HOME", old_home) if old_home else None)
        # 造 SQLite 源库（两条记忆，vec 用真嵌入）
        src = os.path.join(home, "agent_memory.db")
        conn = sqlite3.connect(src)
        conn.execute("CREATE TABLE memories (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL,"
                     "content TEXT NOT NULL UNIQUE, meta TEXT, vec BLOB NOT NULL, kws TEXT NOT NULL,"
                     "hits INTEGER DEFAULT 0, created_at REAL, updated_at REAL)")
        v1 = _array.array("f", memdb._embed("明天带伞")).tobytes()
        v2 = _array.array("f", memdb._embed("喜欢美式咖啡")).tobytes()
        conn.execute("INSERT INTO memories(kind,content,meta,vec,kws,hits,created_at,updated_at)"
                     " VALUES(?,?,?,?,?,?,?,?)", ("knowledge", "明天带伞", "", v1, "", 3, 100.0, 200.0))
        conn.execute("INSERT INTO memories(kind,content,meta,vec,kws,hits,created_at,updated_at)"
                     " VALUES(?,?,?,?,?,?,?,?)", ("preference", "喜欢美式咖啡", "", v2, "", 0, 100.0, 100.0))
        conn.commit()
        conn.close()

        captured = []
        fake = _fake_vdb_module(batch_capture=captured)
        old_mod = sys.modules.get("pyassist.vdb")
        sys.modules["pyassist.vdb"] = fake
        pyassist.vdb = fake
        self.addCleanup(lambda: sys.modules.__setitem__("pyassist.vdb", old_mod) if old_mod
                        else sys.modules.pop("pyassist.vdb", None))

        memdb._migrate_to_zvec()
        self.assertEqual(2, len(captured))
        by_pk = {d["pk"]: d for d in captured}
        self.assertEqual({"m1", "m2"}, set(by_pk))
        self.assertEqual("agent", by_pk["m1"]["space"])
        self.assertEqual("明天带伞", by_pk["m1"]["content"])
        self.assertEqual(256, len(by_pk["m1"]["vec"]))
        self.assertEqual(3, by_pk["m1"]["hits"])
        self.assertEqual(200, by_pk["m1"]["updated_at"])
        self.assertTrue(os.path.exists(os.path.join(home, memdb._MIGRATION_MARKER)))
        # 幂等：再跑不重复写入
        memdb._migrate_to_zvec()
        self.assertEqual(2, len(captured))


class TestVdbFusedAndSpace(unittest.TestCase):
    """pyassist.vdb 本体（P3 增量）：recall_fused 双路融合打分 + webapp_space 消毒映射。
    webapp_space 用例与 Kotlin VectorDbQuotaTest 同输入同期望（双端消毒规则对拍）。"""

    def setUp(self):
        from pyassist import _bridge
        self._b = _bridge
        self._old_bridge = _bridge._bridge
        self.addCleanup(self._restore)

    def _restore(self):
        self._b.set_bridge(self._old_bridge)
        self._b.set_extras({})

    def _real_vdb(self):
        """前序用例会把 pyassist.vdb 模块替换成假货（只恢复 sys.modules 不恢复包属性）——
        这里强制经 importlib 拿真模块并修正包属性。"""
        import importlib
        import pyassist
        mod = sys.modules.get("pyassist.vdb")
        if mod is None or not hasattr(mod, "recall_fused"):
            mod = importlib.import_module("pyassist.vdb")
            pyassist.vdb = mod
        return mod

    def _install_vdb_api(self, dense, fts):
        """伪装 Kotlin VectorDbApi：recall 按 vec/fts 路分别回罐装结果（JSON 字符串）。"""
        api = types.SimpleNamespace()
        api.recall = lambda vecJson, ftsText, space, topk: json.dumps(dense if vecJson else fts)
        self._b.set_bridge(types.SimpleNamespace(vdb=api))

    def test_recall_fused_merges_dense_and_fts(self):
        dense = [{"pk": "a", "score": 0.1, "kind": "card", "content": "CA",
                  "meta": "{\"date\":\"1\"}", "hits": 2, "updated_at": 10},
                 {"pk": "b", "score": 0.9, "kind": "card", "content": "CB",
                  "meta": "", "hits": 0, "updated_at": 9}]
        fts = [{"pk": "b", "score": 8.0, "kind": "card", "content": "CB",
                "meta": None, "hits": 0, "updated_at": 9},
               {"pk": "c", "score": 4.0, "kind": "point", "content": "CC",
                "meta": "{}", "hits": 0, "updated_at": 8}]
        self._install_vdb_api(dense, fts)
        vdb = self._real_vdb()
        out = vdb.recall_fused("测试查询", space="s", topk=5, min_score=0.0)
        by_pk = {r["pk"]: r for r in out}
        # a: 仅稠密 0.7*(1-0.1)=0.63；b: 0.7*0.1+0.3*(8/8)=0.37；c: 仅 FTS 0.3*(4/8)=0.15
        self.assertAlmostEqual(0.63, by_pk["a"]["score"], places=3)
        self.assertAlmostEqual(0.37, by_pk["b"]["score"], places=3)
        self.assertAlmostEqual(0.15, by_pk["c"]["score"], places=3)
        self.assertEqual(["a", "b", "c"], [r["pk"] for r in out])  # 融合分降序
        self.assertEqual({"date": "1"}, by_pk["a"]["meta"])         # meta 解析为 dict
        self.assertEqual(2, by_pk["a"]["hits"])

    def test_recall_fused_no_features_returns_empty(self):
        self._install_vdb_api([], [])
        vdb = self._real_vdb()
        self.assertEqual([], vdb.recall_fused("！！！", space="s"))

    def test_webapp_space_sanitize_parity(self):
        vdb = self._real_vdb()
        cases = {
            "/x/webapps/新闻联播公考整理": "webapp:新闻联播公考整理",
            "/x/webapps/3D天气示例": "webapp:3D天气示例",
            "/x/webapps/冒烟应用(2)": "webapp:冒烟应用_2_",
            "/x/webapps/a b": "webapp:a_b",
            "/x/webapps/()": "webapp:__",
            "/x/webapps/" + "z" * 100: "webapp:" + "z" * 57,  # 总长截 64
        }
        for d, want in cases.items():
            self._b.set_extras({"__webapp_dir": d})
            self.assertEqual(want, vdb.webapp_space(), d)
        self._b.set_extras({})
        self.assertIsNone(vdb.webapp_space())  # 非容器环境

    def test_scan_parses_meta_and_filters_kind(self):
        """vdb.scan：meta 字符串解析为 dict，kind/limit 透传桥层。"""
        api = types.SimpleNamespace()
        api.scan = lambda space, kind, search, limit: json.dumps([
            {"pk": "a", "kind": "card", "content": "C", "meta": "{\"mastery\":2}", "hits": 1, "updated_at": 9},
            {"pk": "b", "kind": "card", "content": "D", "meta": "", "hits": 0, "updated_at": 8},
        ]) if kind == "card" else "[]"
        self._b.set_bridge(types.SimpleNamespace(vdb=api))
        vdb = self._real_vdb()
        out = vdb.scan(space="webapp:x", kind="card", limit=50)
        self.assertEqual(2, len(out))
        self.assertEqual({"mastery": 2}, out[0]["meta"])
        self.assertEqual({}, out[1]["meta"])
        self.assertEqual([], vdb.scan(space="webapp:x", kind="point"))


class TestAgentVdbSaveSource(unittest.TestCase):
    """来源标记契约（记忆即服务 P1）：机内 agent 的 vdb_save 自动落 meta.source=agent；
    调用方显式传的 source 优先（不被覆盖）。MCP 侧默认 mcp（McpTools.vdbRemember）。"""

    def _fake_vdb(self):
        m = types.ModuleType("pyassist.vdb")
        m.calls = []
        m.available = lambda: True

        def remember(content, kind="knowledge", meta=None, space=None, pk=None, vec=None, hits=0):
            m.calls.append({"content": content, "kind": kind, "meta": meta, "space": space})
            return {"ok": True, "pk": "fakepk"}
        m.remember = remember
        return m

    def test_save_defaults_source_agent(self):
        from pyext import agent
        fake = self._fake_vdb()
        old = getattr(pyassist, "vdb", None)
        pyassist.vdb = fake   # 包属性级打桩：from pyassist import vdb 会拿到 fake（sys.modules 换名不可靠）
        try:
            # S2b 起 space 必填（不再缺省 agent），存量调用一律显式传空间
            r = agent._ti_vdb_save({"content": "用户不吃香菜", "space": "agent"})
            self.assertTrue(r.get("ok"), r)
            self.assertEqual({"source": "agent"}, fake.calls[0]["meta"])
            self.assertEqual("agent", fake.calls[0]["space"])
            # 显式 meta 合并 + 显式 source 不被覆盖
            agent._ti_vdb_save({"content": "x", "space": "shared:exam",
                                "meta": {"topic": "作息"}})
            self.assertEqual({"topic": "作息", "source": "agent"}, fake.calls[1]["meta"])
            self.assertEqual("shared:exam", fake.calls[1]["space"])
            agent._ti_vdb_save({"content": "y", "space": "agent", "meta": {"source": "webapp"}})
            self.assertEqual("webapp", fake.calls[2]["meta"]["source"])
        finally:
            if old is not None:
                pyassist.vdb = old
            else:
                del pyassist.vdb


if __name__ == "__main__":
    unittest.main()
