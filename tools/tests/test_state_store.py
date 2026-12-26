# test_state_store.py —— Phase 2 A 批：goals/proactive/companion/experiments 迁入 state.db
# 验证：旧 JSON 首次读取幂等导入一次 → 后续读写只走 StateStore → 旧文件只读保留/删除仍可用 →
# 损坏/类型不符按默认值兜底 → 并发读改写不丢更新。
import json
import os
import sqlite3
import sys
import tempfile
import threading
import time
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

from pyext import statestore  # noqa: E402


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _write(path, text):
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def _read_db(domain):
    conn = sqlite3.connect(os.path.join(os.environ["HOME"], "state.db"), timeout=5)
    try:
        row = conn.execute(
            "SELECT value_json FROM state_kv WHERE domain=?", (domain,)
        ).fetchone()
        return json.loads(row[0]) if row else None
    finally:
        conn.close()


class _HomeCase(unittest.TestCase):
    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.home = tempfile.mkdtemp(prefix="state-store-")
        os.environ["HOME"] = self.home

    def tearDown(self):
        os.environ["HOME"] = self._old_home

    def _seed(self, name, data):
        path = os.path.join(self.home, name)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        return path


class TestLegacyImport(_HomeCase):
    def test_goals_import_once_then_db_is_truth(self):
        from pyext import goals
        legacy = self._seed("goals.json", [{
            "id": "g_legacy", "title": "旧目标", "detail": "",
            "status": "active", "plan": [], "notes": [], "created_at": 100, "archived_at": 0
        }])
        legacy_text = _read(legacy)

        self.assertEqual(["g_legacy"], [g["id"] for g in goals.load()])
        self.assertTrue(statestore.has_migration("goals"))
        self.assertEqual(["g_legacy"], [g["id"] for g in _read_db("goals")])
        self.assertEqual(legacy_text, _read(legacy),
                         "迁移不得改动旧文件")

        # 迁移后旧文件不再被读取（即便外部改动/删除）
        _write(legacy, "[]")
        self.assertEqual(["g_legacy"], [g["id"] for g in goals.load()])

        r = goals.add("新目标")
        self.assertTrue(r["ok"])
        self.assertEqual(["g_legacy", r["goal"]["id"]], [g["id"] for g in _read_db("goals")])
        self.assertEqual("[]", _read(legacy),
                         "写路径不得回写旧 JSON 文件")

        os.remove(legacy)
        self.assertEqual(2, len(goals.load()))

    def test_proactive_state_import_and_write(self):
        from pyext import proactive
        today = time.strftime("%Y%m%d")
        legacy = self._seed("proactive_state.json", {
            "day": today, "spoken": [{"scene": "morning", "ts": 123}],
            "rejected": ["nag"], "night_said": False
        })
        legacy_text = _read(legacy)
        self.assertTrue(proactive.already_spoken("morning"))
        self.assertTrue(proactive.was_rejected("nag"))
        self.assertTrue(statestore.has_migration("proactive_state"))
        proactive.mark_rejected("another")
        self.assertIn("another", _read_db("proactive_state")["rejected"])
        self.assertEqual(legacy_text, _read(legacy))

    def test_companion_state_import_and_write(self):
        from pyext import companion
        legacy = self._seed("companion_state.json", {"items": [{
            "kind": "promise", "text": "旧回访", "due": 1, "created": 0,
            "done": False, "asked": 0
        }]})
        legacy_text = _read(legacy)
        due = companion.due_followups(now=100)
        self.assertEqual(["旧回访"], [i["text"] for i in due])
        self.assertTrue(statestore.has_migration("companion_state"))
        self.assertTrue(companion.mark_done("旧回访", now=200))
        self.assertTrue(_read_db("companion_state")["items"][0]["done"])
        self.assertEqual(legacy_text, _read(legacy))

    def test_experiments_import_and_write(self):
        from pyext import lab
        legacy = self._seed("experiments.json", [{
            "id": "exp_legacy", "param": "recall_min", "arms": {"a": 0.3, "b": 0.4},
            "status": "running", "min_samples": 5, "duration_days": 1,
            "created_at": 1, "started_at": 1, "ends_at": 9999999999, "extended": False
        }])
        legacy_text = _read(legacy)
        e = lab.running_for("recall_min")
        self.assertEqual("exp_legacy", e["id"])
        self.assertTrue(statestore.has_migration("experiments"))
        r = lab.create("recall_strong", 0.4, 0.5)
        self.assertTrue(r["ok"])
        self.assertEqual({"exp_legacy", r["experiment"]["id"]},
                         {x["id"] for x in _read_db("experiments")})
        self.assertEqual(legacy_text, _read(legacy))
        os.remove(legacy)
        self.assertEqual(2, len(lab._load_exps()))

    def test_corrupt_or_wrong_shape_legacy_falls_back(self):
        from pyext import goals, proactive
        _write(os.path.join(self.home, "goals.json"), "{broken json")
        _write(os.path.join(self.home, "proactive_state.json"), "[1, 2, 3]")
        self.assertEqual([], goals.load())
        self.assertEqual({}, proactive._load())
        self.assertEqual([], _read_db("goals"))
        self.assertEqual({}, _read_db("proactive_state"))
        self.assertTrue(statestore.has_migration("goals"))
        self.assertTrue(statestore.has_migration("proactive_state"))

    def test_fresh_store_has_no_migration_marker_until_legacy_exists(self):
        from pyext import companion
        self.assertEqual({"items": []}, companion.load())
        self.assertEqual({"items": []}, _read_db("companion_state"))
        self.assertFalse(statestore.has_migration("companion_state"))


class TestStateStoreConcurrency(_HomeCase):
    def test_put_get_round_trip_preserves_unicode(self):
        statestore.put_json("demo", {"标题": "中文", "list": [1, 2]})
        self.assertEqual({"标题": "中文", "list": [1, 2]}, statestore.get_json("demo"))

    def test_mutate_json_serializes_concurrent_writers(self):
        threads = []
        errors = []

        def worker(i):
            try:
                statestore.mutate_json("counter", lambda cur: list(cur) + [i], default=[])
            except Exception as e:  # pragma: no cover
                errors.append(e)

        for i in range(12):
            t = threading.Thread(target=worker, args=(i,))
            t.start()
            threads.append(t)
        for t in threads:
            t.join(10)
        self.assertEqual([], errors)
        self.assertEqual(sorted(range(12)), sorted(statestore.get_json("counter", default=[])))

    def test_mutate_json_none_aborts_without_write(self):
        statestore.put_json("abort_demo", {"n": 1})
        out = statestore.mutate_json("abort_demo", lambda cur: None)
        self.assertEqual({"n": 1}, out)
        self.assertEqual({"n": 1}, statestore.get_json("abort_demo"))


class TestStateStoreContract(unittest.TestCase):
    def test_python_and_kotlin_schema_match(self):
        kt = _read(os.path.join(
            ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "StateStore.kt"
        ))
        py = _read(os.path.join(
            ROOT, "app", "src", "main", "python", "pyext", "statestore.py"
        ))
        for token in ("state_kv", "state_migrations", "value_json", "updated_at",
                      "domain TEXT PRIMARY KEY NOT NULL", "source_path", "imported_at"):
            self.assertIn(token, kt, "Kotlin StateStore 缺 schema 片段 %s" % token)
            self.assertIn(token, py, "Python statestore 缺 schema 片段 %s" % token)
        self.assertIn('DB_NAME = "state.db"', kt)
        self.assertIn('DB_NAME = "state.db"', py)
        self.assertNotIn("journal_mode=WAL", kt)
        self.assertNotIn("journal_mode=WAL", py)

    def test_batch_a_modules_route_through_statestore(self):
        base = os.path.join(ROOT, "app", "src", "main", "python", "pyext")
        for mod, domain in (
            ("goals.py", "goals"),
            ("proactive.py", "proactive_state"),
            ("companion.py", "companion_state"),
            ("lab.py", "experiments"),
        ):
            src = _read(os.path.join(base, mod))
            self.assertIn("from pyext import statestore", src, mod + " 未接 statestore")
            self.assertIn('"%s"' % domain, src, mod + " 缺 domain")
            self.assertNotIn("os.replace(tmp", src, mod + " 仍直接原子写旧 JSON 文件")
            self.assertNotIn("tmp = _path", src, mod + " 仍写旧 JSON 临时文件")


class TestBatchBModules(_HomeCase):
    def test_mind_state_and_now_legacy_import_then_db_truth(self):
        from pyext import mind, statestore
        legacy_state = self._seed("mind_state.json", {"cursors": {"notify": 5}, "quiet_batches": 2})
        legacy_now = self._seed("mind_now.json", {
            "updated_at": 123, "now": "旧情境", "attention": ["事项A"], "open_loops": []
        })
        state_text = _read(legacy_state)
        now_text = _read(legacy_now)

        self.assertEqual("旧情境", mind.load_now()["now"])
        self.assertEqual(5, mind._load_json(mind.STATE_FILE, {})["cursors"]["notify"])
        self.assertTrue(statestore.has_migration("mind_now"))
        self.assertTrue(statestore.has_migration("mind_state"))

        mind._save_json(mind.NOW_FILE, {"updated_at": 456, "now": "新情境", "attention": ["B"]})
        self.assertEqual("新情境", _read_db("mind_now")["now"])
        self.assertEqual(now_text, _read(legacy_now), "写路径不得回写旧 mind_now.json")
        self.assertEqual(state_text, _read(legacy_state), "迁移不得改动旧 mind_state.json")
        os.remove(legacy_state)
        self.assertEqual(5, mind._load_json(mind.STATE_FILE, {})["cursors"]["notify"])

    def test_kb_docs_legacy_import_and_mutate(self):
        from pyext import kbimport, statestore
        legacy = self._seed("kb_docs.json", [{
            "doc_id": "old_doc", "name": "旧文档", "source": "text", "space": "shared:kb",
            "kind": "doc", "segments": 2, "chars": 100, "imported_at": 1
        }])
        legacy_text = _read(legacy)
        self.assertEqual(["old_doc"], [d["doc_id"] for d in kbimport.registry()])
        self.assertTrue(statestore.has_migration("kb_docs"))
        docs = kbimport.register_doc("new_doc", "新文档", "text", "shared:kb", "doc", 3, 200)
        self.assertEqual({"old_doc", "new_doc"}, {d["doc_id"] for d in docs})
        self.assertEqual({"old_doc", "new_doc"},
                         {d["doc_id"] for d in _read_db("kb_docs")})
        self.assertEqual(legacy_text, _read(legacy))
        os.remove(legacy)
        self.assertEqual({"old_doc", "new_doc"},
                         {d["doc_id"] for d in kbimport.registry()})
        kbimport.unregister_doc("old_doc")
        self.assertEqual(["new_doc"], [d["doc_id"] for d in _read_db("kb_docs")])

    def test_skill_candidates_legacy_import_and_write(self):
        from pyext import skillgrow, statestore
        legacy = self._seed("skill_candidates.json", [{
            "id": "sg_old", "ts": 1, "task": "旧任务", "task_key": "旧任务",
            "final": "", "tools": ["run_script"], "rounds": 1, "source": "",
            "hits": 1, "status": "pending", "skill": "", "reason": ""
        }])
        legacy_text = _read(legacy)
        self.assertEqual(["sg_old"], [c["id"] for c in skillgrow.load_pool()])
        self.assertTrue(statestore.has_migration("skill_candidates"))
        skillgrow._save_pool(skillgrow.load_pool() + [{
            "id": "sg_new", "ts": 2, "task": "新任务", "task_key": "新任务",
            "final": "", "tools": ["run_script"], "rounds": 1, "source": "",
            "hits": 1, "status": "pending", "skill": "", "reason": ""
        }])
        self.assertEqual({"sg_old", "sg_new"}, {c["id"] for c in _read_db("skill_candidates")})
        self.assertEqual(legacy_text, _read(legacy))
        os.remove(legacy)
        self.assertEqual(2, len(skillgrow.load_pool()))


class TestBatchCModules(_HomeCase):
    def test_embedding_config_legacy_import_then_set_dims(self):
        from pyext import embedder
        legacy = self._seed("embedding_config.json", {
            "enabled": True, "url": "http://x/v1", "key": "k",
            "model": "emb-test", "dims": 4
        })
        legacy_text = _read(legacy)
        self.assertEqual(4, embedder.dims())
        self.assertTrue(statestore.has_migration("embedding_config"))
        embedder.set_dims(8)
        self.assertEqual(8, _read_db("embedding_config")["dims"])
        self.assertEqual(legacy_text, _read(legacy), "写路径不得回写旧配置")
        os.remove(legacy)
        self.assertEqual(8, embedder.dims())

    def test_space_bind_legacy_import_and_rebind(self):
        from pyext import embedder
        legacy = self._seed("vdb_space_bind.json", {
            "version": 1, "libs": {"zvec_vdb_sem": 1024},
            "spaces": {"shared:old": {"backend": "cloud", "model": "m",
                                       "dims": 1024, "lib": "zvec_vdb_sem"}}
        })
        legacy_text = _read(legacy)
        b = embedder.space_binding("shared:old")
        self.assertEqual("cloud", b["backend"])
        self.assertTrue(statestore.has_migration("vdb_space_bind"))
        embedder.rebind("shared:new", "local", "bge-small-zh-v1.5", 512)
        db = _read_db("vdb_space_bind")
        self.assertIn("shared:old", db["spaces"])
        self.assertIn("shared:new", db["spaces"])
        self.assertEqual(1024, db["libs"]["zvec_vdb_sem"])
        self.assertEqual(legacy_text, _read(legacy))
        embedder.unbind("shared:old")
        self.assertNotIn("shared:old", _read_db("vdb_space_bind")["spaces"])
        self.assertEqual(legacy_text, _read(legacy))

    def test_vdbrebuild_dims_fix_routes_through_embedder(self):
        base = os.path.join(ROOT, "app", "src", "main", "python", "pyext")
        rebuild = _read(os.path.join(base, "vdbrebuild.py"))
        self.assertIn("embedder.set_dims(actual)", rebuild)
        self.assertNotIn('"embedding_config.json"', rebuild)


class TestStateStoreBatchBContract(unittest.TestCase):
    def test_batch_b_modules_route_through_statestore(self):
        base = os.path.join(ROOT, "app", "src", "main", "python", "pyext")
        mind = _read(os.path.join(base, "mind.py"))
        self.assertIn("from pyext import statestore", mind)
        self.assertIn('_DOMAINS = {NOW_FILE: "mind_now", STATE_FILE: "mind_state"}', mind)
        self.assertIn("statestore.get_json(domain, _path(name), default)", mind)
        self.assertIn("statestore.put_json(domain, data)", mind)
        world = _read(os.path.join(base, "world.py"))
        self.assertIn('statestore.get_json("mind_now"', world)
        kb = _read(os.path.join(base, "kbimport.py"))
        self.assertIn("from pyext import statestore", kb)
        self.assertIn('"kb_docs"', kb)
        self.assertIn("statestore.mutate_json", kb)
        self.assertNotIn("tmp = _registry_path", kb)
        sg = _read(os.path.join(base, "skillgrow.py"))
        self.assertIn("from pyext import statestore", sg)
        self.assertIn('"skill_candidates"', sg)
        self.assertNotIn("tmp = _path", sg)

    def test_batch_c_modules_route_through_statestore(self):
        base = os.path.join(ROOT, "app", "src", "main", "python", "pyext")
        emb = _read(os.path.join(base, "embedder.py"))
        self.assertIn("from pyext import statestore", emb)
        self.assertIn('_CFG_DOMAIN = "embedding_config"', emb)
        self.assertIn('_BIND_DOMAIN = "vdb_space_bind"', emb)
        self.assertIn("statestore.mutate_json(_BIND_DOMAIN", emb)
        self.assertIn("statestore.mutate_json(_CFG_DOMAIN", emb)
        self.assertNotIn("os.replace(tmp", emb)
        self.assertNotIn("_save_bind", emb)

    def test_kotlin_state_store_has_batch_b_domains(self):
        kt = _read(os.path.join(
            ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "StateStore.kt"
        ))
        for token in (
            'DOMAIN_MIND_NOW = "mind_now"', 'DOMAIN_MIND_STATE = "mind_state"',
            'DOMAIN_KB_DOCS = "kb_docs"', 'DOMAIN_SKILL_CANDIDATES = "skill_candidates"',
            'DOMAIN_PANEL_USER_TEMPLATES = "panel_user_templates"',
            'DOMAIN_UBUNTU_MCP = "ubuntu_mcp"', 'DOMAIN_LLAMA_SERVER = "llama_server"'
        ):
            self.assertIn(token, kt)


if __name__ == "__main__":
    unittest.main()
