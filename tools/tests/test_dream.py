# test_dream.py —— 睡眠式记忆巩固（Dreaming v1）契约测试。
# 覆盖：生命周期补全与幂等 / TTL 过期与有效过滤 / 近重复合并 / 冲突新者胜出 /
# 次日提示（OTP 排除、新鲜度、预算）/ 备份失败中止与轮转 / 恢复快照 /
# 缓存增量失效 / mindctx 注入 / 无 LLM 调用 / NightOps 阶段点亮。
import json
import os
import sqlite3
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
DREAM_PY = os.path.join(ROOT, "app", "src", "main", "python", "pyext", "dream.py")


class DreamTestBase(unittest.TestCase):
    """每个用例独立 tmp HOME（清理 memdb 单例与缓存、dspace 状态库）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="dream_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("dream", "memdb", "dspace", "statestore", "mindctx",
                           "situation", "mind", "nightops", "memhook")):
                del sys.modules[m]
        from pyext import dream, memdb
        self.dream = dream
        self.memdb = memdb
        memdb._DB = None
        self.db = memdb.db()
        self.now = 1_800_000_000.0

    def tearDown(self):
        try:
            self.memdb._DB = None
        except Exception:
            pass
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _remember(self, kind, content, meta=None):
        r = self.db.remember(kind, content, meta or {})
        self.assertTrue(r.get("ok"))
        return int(r["id"])

    def _set_times(self, rid, created=None, updated=None):
        path = os.path.join(self.tmp, "agent_memory.db")
        conn = sqlite3.connect(path)
        with conn:
            if created is not None:
                conn.execute("UPDATE memories SET created_at=? WHERE id=?", (created, rid))
            if updated is not None:
                conn.execute("UPDATE memories SET updated_at=? WHERE id=?", (updated, rid))
        conn.close()

    def _meta_by_id(self):
        return {e["id"]: e["meta"] for e in self.db.scan(limit=10000)}

    def _entry_by_id(self):
        return {e["id"]: e for e in self.db.scan(limit=10000)}


class TestEnrichAndIdempotent(DreamTestBase):

    def test_enrich_lifecycle_and_idempotent_rerun(self):
        rid = self._remember("knowledge", "要点：本地模型按需下载")
        self._set_times(rid, created=self.now - 3600, updated=self.now - 3600)
        r1 = self.dream.consolidate(now=self.now)
        self.assertTrue(r1["ok"])
        self.assertEqual(1, r1["changed"])
        self.assertEqual(1, r1["enriched"])
        self.assertTrue(r1["backup"].startswith("dream_"))
        meta = self._meta_by_id()[rid]
        self.assertEqual("active", meta["status"])
        self.assertEqual("knowledge", meta["source"])
        self.assertAlmostEqual(0.80, meta["confidence"])
        self.assertAlmostEqual(self.now - 3600, meta["valid_from"])
        self.assertAlmostEqual(self.now - 3600, meta["last_used"])
        self.assertEqual(self.dream.VERSION, meta["dream_version"])
        old_uat = self._entry_by_id()[rid]["updated_at"]

        # 二次运行：无字段变化 → 不改库、不写新备份、changed=0
        bdir = os.path.join(self.tmp, "backups")
        backups_before = sorted(os.listdir(bdir))
        r2 = self.dream.consolidate(now=self.now + 60)
        self.assertEqual(0, r2["changed"])
        self.assertEqual("", r2["backup"])
        self.assertEqual(backups_before, sorted(os.listdir(bdir)))
        self.assertEqual(old_uat, self._entry_by_id()[rid]["updated_at"], "元数据变更不制造热更新")

    def test_enrich_preserves_existing_fields(self):
        rid = self._remember("knowledge", "要点：保留已有来源", {
            "source": "manual", "confidence": 0.42, "valid_from": 123.0,
            "last_used": 456.0, "status": "active", "dream_version": 1,
        })
        self.dream.consolidate(now=self.now)
        meta = self._meta_by_id()[rid]
        self.assertEqual("manual", meta["source"])
        self.assertAlmostEqual(0.42, meta["confidence"])
        self.assertAlmostEqual(123.0, meta["valid_from"])
        self.assertAlmostEqual(456.0, meta["last_used"])

    def test_invalid_confidence_repaired(self):
        rid = self._remember("knowledge", "要点：坏置信度修复", {"confidence": 9})
        self.dream.consolidate(now=self.now)
        self.assertAlmostEqual(0.8, self._meta_by_id()[rid]["confidence"])


class TestExpiry(DreamTestBase):

    def test_ttl_rules_and_explicit_valid_to(self):
        old_pkg = self._remember("notify", "取件码 735021｜菜鸟驿站")
        old_bill = self._remember("notify", "账单 ¥399.00｜招商银行")
        old_screen = self._remember("screen_hv", "屏幕摘要：浏览淘宝")
        old_pref = self._remember("user_pref", "用户偏好：喜欢喝美式咖啡")
        explicit = self._remember("knowledge", "要点：到点失效", {"valid_to": self.now - 10})
        self._set_times(old_pkg, created=self.now - 8 * 86400, updated=self.now - 8 * 86400)
        self._set_times(old_bill, created=self.now - 8 * 86400, updated=self.now - 8 * 86400)
        self._set_times(old_screen, created=self.now - 31 * 86400, updated=self.now - 31 * 86400)
        self._set_times(old_pref, created=self.now - 90 * 86400, updated=self.now - 90 * 86400)

        r = self.dream.consolidate(now=self.now)
        self.assertEqual(3, r["expired"], "旧取件码/旧屏幕/显式 valid_to 过期")
        metas = self._meta_by_id()
        self.assertEqual("expired", metas[old_pkg]["status"])
        self.assertEqual("ttl", metas[old_pkg]["dream_reason"])
        self.assertAlmostEqual(self.now, metas[old_pkg]["valid_to"])
        self.assertEqual("expired", metas[old_screen]["status"])
        self.assertEqual("expired", metas[explicit]["status"])
        self.assertEqual("valid_to", metas[explicit]["dream_reason"])
        self.assertEqual("active", metas[old_bill]["status"], "账单 8 天内未过 30 天 TTL")
        self.assertEqual("active", metas[old_pref]["status"], "用户偏好不按时间过期")

    def test_recall_skips_expired_but_scan_visible(self):
        rid = self._remember("notify", "取件码 735021｜菜鸟驿站")
        self._set_times(rid, created=self.now - 8 * 86400, updated=self.now - 8 * 86400)
        # 先装载缓存，再巩固，验证缓存增量刷新失效标记
        self.assertTrue(self.db.recall("取件码 735021 菜鸟驿站"))
        self.dream.consolidate(now=self.now)
        self.assertFalse(any(x["id"] == rid for x in self.db.recall("取件码 735021 菜鸟驿站")))
        self.assertIn(rid, self._meta_by_id(), "scan 仍可见失效条目用于审计/恢复")


class TestMergeAndConflict(DreamTestBase):

    def test_near_duplicate_merge(self):
        win = self._remember("knowledge", "要点：周报先发邮件再写总结",
                              {"confidence": 0.95, "source": "manual"})
        lose = self._remember("knowledge", "要点：周报先发邮件再写总结！",
                               {"confidence": 0.70, "source": "auto"})
        self._set_times(win, created=self.now - 100, updated=self.now - 100)
        self._set_times(lose, created=self.now - 50, updated=self.now - 50)
        r = self.dream.consolidate(now=self.now)
        self.assertEqual(1, r["merged"])
        metas = self._meta_by_id()
        self.assertEqual("superseded", metas[lose]["status"])
        self.assertEqual(win, metas[lose]["superseded_by"])
        self.assertEqual("near_duplicate", metas[lose]["dream_reason"])
        self.assertEqual([lose], metas[win]["dream_merged_from"])
        self.assertEqual("active", metas[win]["status"])
        ids = [x["id"] for x in self.db.recall("周报 邮件 总结", top_k=10)]
        self.assertIn(win, ids)
        self.assertNotIn(lose, ids)

    def test_conflict_newer_wins_antonym_and_polarity(self):
        old_style = self._remember("user_pref", "用户偏好：用简短回答")
        new_style = self._remember("user_pref", "用户偏好：用详细回答")
        old_coffee = self._remember("user_pref", "用户偏好：喜欢喝美式咖啡")
        new_coffee = self._remember("user_pref", "用户偏好：讨厌美式咖啡")
        old_tool = self._remember("knowledge", "要点：通知监听不要用 NotificationListenerService 实现")
        new_tool = self._remember("knowledge", "要点：通知监听要用 NotificationListenerService 实现")
        self._set_times(old_style, created=self.now - 900, updated=self.now - 900)
        self._set_times(new_style, created=self.now - 100, updated=self.now - 100)
        self._set_times(old_coffee, created=self.now - 900, updated=self.now - 900)
        self._set_times(new_coffee, created=self.now - 100, updated=self.now - 100)
        self._set_times(old_tool, created=self.now - 900, updated=self.now - 900)
        self._set_times(new_tool, created=self.now - 100, updated=self.now - 100)

        r = self.dream.consolidate(now=self.now)
        self.assertGreaterEqual(r["conflicts"], 3)
        metas = self._meta_by_id()
        for old, new in ((old_style, new_style), (old_coffee, new_coffee), (old_tool, new_tool)):
            self.assertEqual("superseded", metas[old]["status"])
            self.assertEqual(new, metas[old]["superseded_by"])
            self.assertTrue(metas[old]["dream_reason"].startswith("conflict:"))
            self.assertEqual("active", metas[new]["status"])
        ids = [x["id"] for x in self.db.recall("通知监听 NotificationListenerService 实现", top_k=10)]
        self.assertIn(new_tool, ids)
        self.assertNotIn(old_tool, ids)

    def test_same_topic_non_conflict_both_active(self):
        a = self._remember("user_pref", "用户偏好：喜欢喝美式咖啡")
        b = self._remember("user_pref", "用户偏好：喜欢喝拿铁咖啡")
        self._set_times(a, created=self.now - 50, updated=self.now - 50)
        self._set_times(b, created=self.now - 10, updated=self.now - 10)
        r = self.dream.consolidate(now=self.now)
        self.assertEqual(0, r["conflicts"])
        metas = self._meta_by_id()
        self.assertEqual("active", metas[a]["status"])
        self.assertEqual("active", metas[b]["status"])

    def test_false_negation_marker_not_conflict(self):
        a = self._remember("user_pref", "用户偏好：方案不错，用简短格式")
        b = self._remember("user_pref", "用户偏好：方案不错，用详细格式")
        self._set_times(a, created=self.now - 50, updated=self.now - 50)
        self._set_times(b, created=self.now - 10, updated=self.now - 10)
        # 反义词仍应判冲突（简短/详细），但 polarity 不能误触发
        pa = self.dream._prep_entry(
            {"id": 1, "kind": "user_pref", "content": "用户偏好：方案不错，用简短格式",
             "created_at": 1, "updated_at": 1}, {})
        pb = self.dream._prep_entry(
            {"id": 2, "kind": "user_pref", "content": "用户偏好：方案不错，用详细格式",
             "created_at": 1, "updated_at": 1}, {})
        self.assertEqual("antonym:简短/详细", self.dream.conflict_reason(pa, pb))
        self.dream.consolidate(now=self.now)
        metas = self._meta_by_id()
        self.assertEqual("superseded", metas[a]["status"])
        self.assertEqual(b, metas[a]["superseded_by"])


class TestCuesAndState(DreamTestBase):

    def test_cues_exclude_otp_and_stale_and_serve_mindctx(self):
        recent = self._remember("notify", "取件码 246810｜菜鸟驿站")
        otp = self._remember("notify", "日程提醒 验证码 888888")
        stale = self._remember("user_pref", "用户偏好：很久以前的偏好")
        self._set_times(recent, created=self.now - 3600, updated=self.now - 3600)
        self._set_times(otp, created=self.now - 600, updated=self.now - 600)
        self._set_times(stale, created=self.now - 10 * 86400, updated=self.now - 10 * 86400)

        r = self.dream.consolidate(now=self.now)
        self.assertGreaterEqual(r["cues"], 1)
        state = self.dream.load_state()
        self.assertEqual(self.now, state["run_at"])
        self.assertEqual(1, state["version"])
        joined = json.dumps(state, ensure_ascii=False)
        self.assertIn("246810", joined)
        self.assertNotIn("888888", joined, "验证码永不进次日提示")
        self.assertNotIn("很久以前", joined, "陈年旧偏好不进次日提示")

        line = self.dream.cue_line(now=self.now + 60)
        self.assertTrue(line.startswith("记忆提示："))
        self.assertIn("246810", line)
        self.assertLessEqual(len(line), 50)
        self.assertEqual("", self.dream.cue_line(now=self.now + 37 * 3600), "过期提示不注入")

        from pyext import mindctx
        env = mindctx.situation_block(now=self.now + 60)
        self.assertIn("记忆提示", env)
        self.assertLessEqual(len(env), mindctx._ENV_BUDGET)
        self.assertEqual("", mindctx.situation_block(now=self.now + 37 * 3600))

    def test_cue_line_budget_and_empty_state(self):
        self.assertEqual("", self.dream.cue_line(now=self.now))
        st = {
            "run_at": self.now, "cues": [{"text": "甲" * 40}, {"text": "乙" * 40}],
        }
        from pyext import statestore
        statestore.put_json(self.dream.STATE_DOMAIN, st)
        line = self.dream.cue_line(now=self.now + 10, budget=30)
        self.assertLessEqual(len(line), 30)
        self.assertTrue(line.startswith("记忆提示："))

    def test_dspace_audit_written(self):
        self._remember("knowledge", "要点：审计留痕")
        self.dream.consolidate(now=self.now)
        from pyext import dspace
        rows = dspace.query("dream", limit=5)
        self.assertTrue(rows)
        self.assertIn("changed", rows[0])
        self.assertEqual(int(self.now * 1000), rows[0]["ts"])


class TestBackupAndRestore(DreamTestBase):

    def test_backup_failure_aborts_without_mutation(self):
        rid = self._remember("notify", "取件码 135790｜菜鸟驿站")
        self._set_times(rid, created=self.now - 8 * 86400, updated=self.now - 8 * 86400)
        before = json.dumps(self.db.scan(limit=100), sort_keys=True, ensure_ascii=False)
        with mock.patch.object(self.dream, "_write_backup", side_effect=OSError("disk full")):
            with self.assertRaises(RuntimeError):
                self.dream.consolidate(now=self.now)
        after = json.dumps(self.db.scan(limit=100), sort_keys=True, ensure_ascii=False)
        self.assertEqual(before, after, "备份失败不得动库")
        self.assertEqual({}, self.dream.load_state(), "备份失败不得写状态")

    def test_restore_latest_restores_exact_meta(self):
        old = self._remember("user_pref", "用户偏好：用简短回答", {"user_adj": 0.2})
        new = self._remember("user_pref", "用户偏好：用详细回答", {"user_adj": 0.1})
        old_pkg = self._remember("notify", "取件码 112233｜菜鸟驿站")
        self._set_times(old, created=self.now - 900, updated=self.now - 900)
        self._set_times(new, created=self.now - 100, updated=self.now - 100)
        self._set_times(old_pkg, created=self.now - 8 * 86400, updated=self.now - 8 * 86400)
        original = self._meta_by_id()
        self.dream.consolidate(now=self.now)
        self.assertEqual("superseded", self._meta_by_id()[old]["status"])
        self.assertEqual("expired", self._meta_by_id()[old_pkg]["status"])
        res = self.dream.restore_latest_dream()
        self.assertTrue(res["ok"])
        self.assertGreaterEqual(res["restored"], 3)
        restored = self._meta_by_id()
        for rid in (old, new, old_pkg):
            self.assertEqual(original[rid], restored[rid], "恢复必须整份还原旧 meta")
        self.assertTrue(self.db.recall("用户偏好 简短 详细"), "恢复后可再次召回")

    def test_rotate_backups_only_dream_and_keep_7(self):
        bdir = os.path.join(self.tmp, "backups")
        os.makedirs(bdir)
        for i in range(9):
            with open(os.path.join(bdir, "dream_2026010%d_000000.json" % i), "w") as f:
                f.write("{}")
        with open(os.path.join(bdir, "agent_memory_old.json"), "w") as f:
            f.write("{}")
        self.dream._rotate_backups()
        names = sorted(os.listdir(bdir))
        dreams = [n for n in names if n.startswith("dream_")]
        self.assertEqual(7, len(dreams))
        self.assertEqual("dream_20260102_000000.json", dreams[0])
        self.assertIn("agent_memory_old.json", names, "不删非 dream 备份")


class TestNoLlmAndStage(unittest.TestCase):

    def test_dream_source_no_llm_calls(self):
        with open(DREAM_PY, encoding="utf-8") as f:
            src = f.read()
        for token in ("openai_llm", "mimo_llm", "ollama_llm", "_llm_digest", "run_llm"):
            self.assertNotIn(token, src, "Dream v1 必须纯规则零 LLM：%s" % token)

    def test_nightops_dream_stage_lit(self):
        old_home = os.environ.get("HOME")
        tmp = tempfile.mkdtemp(prefix="dream_stage_")
        os.environ["HOME"] = tmp
        try:
            for m in list(sys.modules):
                if m.endswith(("nightops", "dream", "memdb", "dspace", "statestore")):
                    del sys.modules[m]
            from pyext import memdb, nightops
            memdb._DB = None
            res = nightops.run_stages(["dream"])
            self.assertTrue(res[0]["ok"], res[0].get("note"))
        finally:
            if old_home is not None:
                os.environ["HOME"] = old_home


if __name__ == "__main__":
    unittest.main()
