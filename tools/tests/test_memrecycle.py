# test_memrecycle.py —— P2 记忆系统回收闸用例（memdb 双删对称面 + memdistill 备份轮转/恢复/扫描分页）。
# ① ZvecMemoryDB.forget 对称双删：zvec 删除后 SQLite 影子库同步删（md5 前缀 pk 全表反查内容 /
#    m<id> 迁移 pk 直对影子行 id / keyword 路径按内容批删）；影子删除失败降级不影响主路径；
# ② memdistill._rotate_backups：backups/agent_memory_<日期>.json 只留最近 5 份；
# ③ memdistill.restore_latest：最近备份 → batch_upsert 恢复往返（哈希嵌入确定性，vec 逐位一致）；
# ④ memdistill._scan_all：扫描分页增长（页满翻倍直至不足页；触 5000 引擎硬顶停住不死循环）。
# 桥（pyassist.vdb）全部 mock，桌面可跑（不依赖 zvec native）。
import hashlib
import json
import os
import sqlite3
import sys
import tempfile
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyassist  # noqa: E402
from pyext import memdb, memdistill  # noqa: E402


def _fake_vdb_module(fts_results=None):
    """伪造 pyassist.vdb 模块：remember 双写用、recall 回罐装 FTS 结果、forget 记录调用。"""
    m = types.ModuleType("pyassist.vdb")
    m.calls = {"forget": []}
    m.available = lambda: True
    m.remember = lambda content, kind="knowledge", meta=None, space=None, pk=None, vec=None, hits=0: {
        "ok": True, "pk": pk or hashlib.md5(content.encode("utf-8")).hexdigest()[:16],
        "rejected_quota": False}
    m.recall = lambda query=None, vec=None, space=None, topk=5: (
        [dict(r) for r in fts_results] if query is not None else [])
    m.forget = lambda pks, space=None: (m.calls["forget"].append(list(pks)), len(pks))[1]
    return m


class _VdbCase(unittest.TestCase):
    """公共脚手架：每用例独立 temp HOME + 重置影子单例 + 安装/还原假 vdb 模块。"""

    def setUp(self):
        self.home = tempfile.mkdtemp(prefix="pyassist-recycle-")
        self._old_home = os.environ.get("HOME")
        os.environ["HOME"] = self.home
        memdb.ZvecMemoryDB._SHADOW = None
        self._old_vdb_mod = sys.modules.get("pyassist.vdb")
        self._old_vdb_attr = getattr(pyassist, "vdb", None)
        self.addCleanup(self._restore)

    def _restore(self):
        memdb.ZvecMemoryDB._SHADOW = None
        if self._old_home:
            os.environ["HOME"] = self._old_home
        if self._old_vdb_mod is not None:
            sys.modules["pyassist.vdb"] = self._old_vdb_mod
        else:
            sys.modules.pop("pyassist.vdb", None)
        if self._old_vdb_attr is not None:
            pyassist.vdb = self._old_vdb_attr

    def _install(self, fake):
        sys.modules["pyassist.vdb"] = fake
        pyassist.vdb = fake

    def _shadow_count(self):
        conn = sqlite3.connect(os.path.join(self.home, "agent_memory.db"))
        n = conn.execute("SELECT COUNT(*) FROM memories").fetchone()[0]
        conn.close()
        return n


class TestZvecForgetDoubleDelete(_VdbCase):
    """D1：forget 对称双删——zvec 删除成功后影子库同步删（三种删除键形态 + 失败降级）。"""

    def test_forget_by_id_md5_pk_deletes_shadow(self):
        """vdb.remember 缺省 pk（md5(content)[:16]）：全表反查内容后按内容删影子。"""
        fake = _fake_vdb_module()
        self._install(fake)
        db = memdb.ZvecMemoryDB()
        db.remember("knowledge", "回收闸测试条目甲", {})   # 双写：影子有 1 条
        db.remember("knowledge", "回收闸测试条目乙", {})
        self.assertEqual(2, self._shadow_count())
        pk = hashlib.md5("回收闸测试条目甲".encode("utf-8")).hexdigest()[:16]
        r = db.forget(memory_id=pk)
        self.assertEqual(1, r["deleted"])
        self.assertEqual([pk], fake.calls["forget"][-1])  # 主路径删 zvec
        self.assertEqual(1, self._shadow_count())          # 影子同步删甲留乙

    def test_forget_by_id_migration_pk_deletes_shadow_row(self):
        """一次性迁移 pk=m<原 id>：直对影子行 id 删。"""
        fake = _fake_vdb_module()
        self._install(fake)
        shadow = memdb.MemoryDB(os.path.join(self.home, "agent_memory.db"))
        rid = shadow.remember("experience", "迁移时代的老条目", {})["id"]
        db = memdb.ZvecMemoryDB()
        r = db.forget(memory_id="m%d" % rid)
        self.assertEqual(1, r["deleted"])
        self.assertEqual(0, self._shadow_count())

    def test_forget_keyword_deletes_shadow_by_content(self):
        """keyword 模糊删：zvec 命中条目的 content 精确批删影子；不含关键词的条目保留。"""
        hits = [
            {"pk": "a" * 16, "score": 1.0, "kind": "preference",
             "content": "喜欢美式咖啡不加糖", "meta": "", "hits": 0, "updated_at": 1},
            {"pk": "b" * 16, "score": 0.9, "kind": "preference",
             "content": "咖啡只喝深烘", "meta": "", "hits": 0, "updated_at": 2},
        ]
        fake = _fake_vdb_module(fts_results=hits)
        self._install(fake)
        db = memdb.ZvecMemoryDB()
        db.remember("preference", "喜欢美式咖啡不加糖", {})
        db.remember("preference", "咖啡只喝深烘", {})
        db.remember("preference", "牛奶要全脂", {})
        self.assertEqual(3, self._shadow_count())
        r = db.forget(keyword="咖啡")
        self.assertEqual(2, r["deleted"])
        self.assertEqual(1, self._shadow_count())
        shadow = memdb.MemoryDB(os.path.join(self.home, "agent_memory.db"))
        out = shadow.recall("牛奶", top_k=3)
        self.assertTrue(any("牛奶要全脂" in x["content"] for x in out))  # 未命中条目不受影响

    def test_shadow_delete_failure_degrades(self):
        """影子删除失败降级：只记日志，主路径照常返回 zvec 删除结果。"""
        fake = _fake_vdb_module()
        self._install(fake)
        db = memdb.ZvecMemoryDB()
        with mock.patch.object(memdb.ZvecMemoryDB, "_sqlite_shadow",
                               side_effect=RuntimeError("影子库挂了")):
            r = db.forget(memory_id="c" * 16)
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["deleted"])
        self.assertEqual([["c" * 16]], fake.calls["forget"])

    def test_memorydb_forget_contents_cache_fresh(self):
        """MemoryDB.forget_contents：按内容精确删 + 缓存增量维护（删后召回立即消失）。"""
        shadow = memdb.MemoryDB(os.path.join(self.home, "agent_memory.db"))
        shadow.remember("knowledge", "下雨天带长柄雨伞", {})
        self.assertTrue(shadow.recall("雨伞", top_k=3))  # 触发缓存装载
        self.assertEqual(1, shadow.forget_contents(["下雨天带长柄雨伞"]))
        self.assertEqual(0, shadow.forget_contents(["下雨天带长柄雨伞"]))  # 幂等
        self.assertEqual([], shadow.recall("雨伞", top_k=3))


class TestBackupRotate(_VdbCase):
    """D2：蒸馏备份轮转——只留最近 5 份（日期序），杂散文件不动。"""

    def _mk_backups(self, dates):
        d = os.path.join(self.home, "backups")
        os.makedirs(d, exist_ok=True)
        for day in dates:
            with open(os.path.join(d, "agent_memory_%s.json" % day), "w") as f:
                json.dump([], f)
        with open(os.path.join(d, "other.txt"), "w") as f:
            f.write("杂散文件")
        return d

    def test_rotate_keeps_latest_5_of_7(self):
        d = self._mk_backups(["2026010%d" % i for i in range(1, 8)])  # 7 份
        memdistill._rotate_backups()
        left = sorted(os.listdir(d))
        self.assertEqual(["agent_memory_2026010%d.json" % i for i in range(3, 8)] + ["other.txt"],
                         left)

    def test_rotate_under_keep_noop(self):
        d = self._mk_backups(["20260101", "20260102"])
        memdistill._rotate_backups()
        self.assertEqual(3, len(os.listdir(d)))  # 2 份备份 + 杂散文件原样

    def test_distill_flow_invokes_rotation(self):
        """主流程接线：清理跑完后备份总数收敛到 5 份以内（S1b 纯结构清理，不再依赖 LLM 配置）。"""
        d = self._mk_backups(["2026010%d" % i for i in range(1, 8)])
        entries = [{"pk": "a", "kind": "knowledge", "content": "旧知识",
                    "meta": {}, "hits": 0, "updated_at": 1}]
        fake = _fake_vdb_module()
        fake.scan = lambda space=None, kind=None, limit=500: entries
        with mock.patch.object(memdistill, "vdb", fake), \
                mock.patch.object(memdistill, "_notify"):
            r = memdistill.distill(now=1_800_000_000.0)
        self.assertEqual(1, r["scanned"])
        backups = [f for f in os.listdir(d) if f.startswith("agent_memory_")]
        self.assertEqual(5, len(backups))  # 7 旧 + 1 新 → 轮转剩 5


class TestRestoreLatest(_VdbCase):
    """D2 恢复函数：最近备份 → batch_upsert 往返（pk/kind/content/hits/updated_at/meta 保留，
    vec 重嵌与原版逐位一致）；无备份/桥不可用清晰报错。"""

    def _entries(self):
        return [
            {"pk": "a" * 16, "kind": "knowledge", "content": "通知监听要用 NotificationListenerService",
             "meta": {"distilled": True, "merged": 2}, "hits": 3, "updated_at": 1_700_000_000},
            {"pk": "b" * 16, "kind": "experience", "content": "天气预报脚本要加 timeout",
             "meta": {}, "hits": 0, "updated_at": 1_700_100_000},
        ]

    def _fake_with_capture(self):
        m = _fake_vdb_module()
        m.captured = []
        m.batch_upsert = lambda docs: (m.captured.extend(docs), len(docs))[1]
        return m

    def test_restore_roundtrip(self):
        entries = self._entries()
        with mock.patch.object(memdistill, "vdb", _fake_vdb_module()):
            memdistill._backup(entries)  # 蒸馏同款落盘
        fake = self._fake_with_capture()
        with mock.patch.object(memdistill, "vdb", fake):
            r = memdistill.restore_latest()
        self.assertTrue(r["ok"], r)
        self.assertEqual(2, r["restored"])
        self.assertTrue(r["path"].endswith(".json"))
        by_pk = {d["pk"]: d for d in fake.captured}
        self.assertEqual({"a" * 16, "b" * 16}, set(by_pk))
        for e in entries:
            d = by_pk[e["pk"]]
            self.assertEqual("agent", d["space"])
            self.assertEqual(e["kind"], d["kind"])
            self.assertEqual(e["content"], d["content"])
            self.assertEqual(e["hits"], d["hits"])
            self.assertEqual(e["updated_at"], d["updated_at"])
            self.assertEqual(json.dumps(e["meta"], ensure_ascii=False), d["meta"])
            # 哈希嵌入确定性：重嵌向量与原写入完全一致（恢复无损的关键）
            self.assertEqual([float(x) for x in memdb._embed(e["content"])], d["vec"])

    def test_restore_picks_latest_backup(self):
        old = [{"pk": "o" * 16, "kind": "knowledge", "content": "旧备份条目",
                "meta": {}, "hits": 0, "updated_at": 1}]
        new = [{"pk": "n" * 16, "kind": "knowledge", "content": "新备份条目",
                "meta": {}, "hits": 0, "updated_at": 2}]
        d = os.path.join(self.home, "backups")
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "agent_memory_20260101.json"), "w") as f:
            json.dump(old, f)
        with open(os.path.join(d, "agent_memory_20260102.json"), "w") as f:
            json.dump(new, f)
        fake = self._fake_with_capture()
        with mock.patch.object(memdistill, "vdb", fake):
            r = memdistill.restore_latest()
        self.assertTrue(r["ok"])
        self.assertEqual(["n" * 16], [x["pk"] for x in fake.captured])
        self.assertTrue(r["path"].endswith("20260102.json"))

    def test_restore_no_backup(self):
        fake = self._fake_with_capture()
        with mock.patch.object(memdistill, "vdb", fake):
            r = memdistill.restore_latest()
        self.assertFalse(r["ok"])
        self.assertIn("无蒸馏备份", r["error"])
        self.assertEqual([], fake.captured)

    def test_restore_vdb_unavailable(self):
        fake = self._fake_with_capture()
        fake.available = lambda: False
        with mock.patch.object(memdistill, "vdb", fake):
            r = memdistill.restore_latest()
        self.assertFalse(r["ok"])
        self.assertIn("vdb 不可用", r["error"])


class TestScanAll(_VdbCase):
    """D5：扫描分页——页满翻倍重扫直至不足页；触引擎硬顶 5000 停住（不死循环）。"""

    def _fake_with_dataset(self, n):
        """仿真 vdb.scan 语义：updated_at 降序数据集 + limit 截断。"""
        m = _fake_vdb_module()
        dataset = [{"pk": "p%d" % i, "kind": "experience", "content": "条目%d" % i,
                    "meta": {}, "hits": 0, "updated_at": n - i} for i in range(n)]
        m.scan_calls = []

        def scan(space=None, kind=None, limit=500):
            m.scan_calls.append(int(limit))
            return dataset[:int(limit)]
        m.scan = scan
        return m

    def test_small_space_single_scan(self):
        fake = self._fake_with_dataset(100)
        with mock.patch.object(memdistill, "vdb", fake):
            out = memdistill._scan_all("agent")
        self.assertEqual(100, len(out))
        self.assertEqual([2000], fake.scan_calls)  # 小库一次拿全

    def test_grows_until_short_page(self):
        fake = self._fake_with_dataset(4500)  # 2000 页满 → 4000 页满 → 5000 拿全
        with mock.patch.object(memdistill, "vdb", fake):
            out = memdistill._scan_all("agent")
        self.assertEqual(4500, len(out))
        self.assertEqual([2000, 4000, 5000], fake.scan_calls)

    def test_hard_cap_stops(self):
        fake = self._fake_with_dataset(6000)  # 超引擎天花板：5000 截断停住，不再重扫
        with mock.patch.object(memdistill, "vdb", fake):
            out = memdistill._scan_all("agent")
        self.assertEqual(5000, len(out))
        self.assertEqual([2000, 4000, 5000], fake.scan_calls)


if __name__ == "__main__":
    unittest.main()
