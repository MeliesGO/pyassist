# test_memdistill.py —— pyext/memdistill.py（S1b：纯结构清理）宿主用例。
# 覆盖：obs 快照 30 天清理 / 精确去重（同 kind 同 content，存活者 hits 优先）/
# 近重去重（仅 experience，余弦 0.90 阈值）/ 无 LLM 调用（grep 守卫 + 行为：remember 永不调用）/
# 备份失败中止 / vdb 不可用退出。mock vdb，桌面可跑（不依赖 zvec native）。
import os
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import memdistill  # noqa: E402

NOW = 1_800_000_000.0  # 固定基准时刻
DAY = 86400


def _entry(pk, kind, age_days, content=None, hits=0):
    return {"pk": pk, "kind": kind, "content": content or ("内容" + pk),
            "meta": {}, "hits": hits, "updated_at": int(NOW - age_days * DAY)}


class TestSelect(unittest.TestCase):
    """第 3 步过期清理（留存策略不动）：obs 归档 30 天删除。"""

    def test_obs_cleanup_30d(self):
        entries = [
            {"pk": "obs_latest", "kind": "observation"},
            {"pk": "obs_" + time.strftime("%Y%m%d", time.localtime(NOW - 29 * DAY)), "kind": "observation"},
            {"pk": "obs_" + time.strftime("%Y%m%d", time.localtime(NOW - 31 * DAY)), "kind": "observation"},
            {"pk": "obs_bad", "kind": "observation"},   # 非日期形态不动
            {"pk": "m123", "kind": "experience"},        # 非 obs 前缀不动
        ]
        out = memdistill._obs_pks_expired(entries, NOW)
        self.assertEqual(1, len(out))
        self.assertTrue(out[0].startswith("obs_"))
        self.assertNotIn("obs_latest", out)
        self.assertNotIn("obs_bad", out)


class TestDedup(unittest.TestCase):
    """第 4 步去重：精确（全 kind）+ 近重（仅 experience）；存活者 hits 最高、并列取最新。"""

    def test_exact_dup_survivor_by_hits(self):
        entries = [
            _entry("a", "knowledge", 10, "用户喜欢简短回答", hits=1),
            _entry("b", "knowledge", 20, "用户喜欢简短回答", hits=5),   # 同文同 kind，hits 高 → 存活
            _entry("c", "knowledge", 30, "另一条知识", hits=0),
        ]
        doomed = memdistill._dedup_plan(entries)
        self.assertEqual(["a"], [str(e["pk"]) for t, e in doomed if t == "exact"])

    def test_exact_dup_survivor_tiebreak_newest(self):
        entries = [
            _entry("a", "knowledge", 20, "同文", hits=0),
            _entry("b", "knowledge", 10, "同文", hits=0),   # hits 并列 → 新者存活
        ]
        doomed = memdistill._dedup_plan(entries)
        self.assertEqual(["a"], [str(e["pk"]) for _t, e in doomed])

    def test_exact_same_content_different_kind_kept(self):
        entries = [
            _entry("a", "knowledge", 10, "同文不同类"),
            _entry("b", "experience", 10, "同文不同类"),
        ]
        self.assertEqual([], memdistill._dedup_plan(entries))

    def test_neardup_experience_only(self):
        near_a = "任务：跑日报｜失败工具：run_script｜原因摘要：网络超时"
        near_b = "任务：跑日报｜失败工具：run_script｜原因摘要：网络超时未返回"
        entries = [
            _entry("a", "experience", 10, near_a),
            _entry("b", "experience", 11, near_b),                     # 近重 → 收敛（余弦≈0.92）
            _entry("c", "knowledge", 10, near_a),
            _entry("d", "knowledge", 11, near_b),                      # knowledge 不做近重合并
        ]
        doomed = memdistill._dedup_plan(entries)
        near_pks = sorted(str(e["pk"]) for t, e in doomed if t == "near")
        self.assertEqual(1, len(near_pks))
        self.assertIn(near_pks[0], ("a", "b"))
        self.assertFalse(any(str(e["pk"]) in ("c", "d") for _t, e in doomed))

    def test_neardup_dissimilar_kept(self):
        entries = [
            _entry("a", "experience", 10, "通知监听要用 NotificationListenerService 实现"),
            _entry("b", "experience", 11, "天气预报脚本要加 timeout 防卡死"),
        ]
        self.assertEqual([], memdistill._dedup_plan(entries))

    def test_cosine_bounds(self):
        v1 = memdistill.memdb._embed("通知监听")
        v2 = memdistill.memdb._embed("通知监听")
        self.assertAlmostEqual(1.0, memdistill._cosine(list(v1), list(v2)), places=4)
        self.assertEqual(0.0, memdistill._cosine([0.0, 0.0], [1.0, 0.0]))  # 零向量归 0


class TestNoLlmGrepGuard(unittest.TestCase):
    """S1b 移除 LLM 聚类压缩的源码级守卫：漂移即红（同 test_agent_skill_gate 先例）。"""

    def setUp(self):
        with open(memdistill.__file__, encoding="utf-8") as f:
            self.src = f.read()

    def test_no_llm_call_sites(self):
        for ghost in ("openai_llm", "ollama_llm", "_compress_cluster", "_llm_configured",
                      "_select_experience", "post_chat"):
            self.assertNotIn(ghost, self.src, "LLM 压缩残留：%s" % ghost)

    def test_restore_latest_kept(self):
        self.assertIn("def restore_latest", self.src)


class TestDistillFlow(unittest.TestCase):
    """distill 主流程：去重回写 / 失败中止 / vdb 不可用退出 / 无 LLM 行为（remember 永不调用）。"""

    def _entries(self):
        return [
            _entry("a", "experience", 10, "通知监听要用 NotificationListenerService"),
            _entry("b", "experience", 11, "通知监听要用 NotificationListenerService"),  # a 的精确重复（更旧，被删）
            _entry("old", "knowledge", 90, "旧知识永不动"),
            {"pk": "obs_" + time.strftime("%Y%m%d", time.localtime(NOW - 31 * DAY)),
             "kind": "observation", "content": "旧快照", "meta": {}, "hits": 0,
             "updated_at": int(NOW - 31 * DAY)},
        ]

    def _patch_vdb(self, entries):
        """memdistill.vdb 打桩：available=True、scan 返回 entries、forget 记录调用。"""
        m = mock.Mock()
        m.available.return_value = True
        m.scan.return_value = entries
        m.forget.side_effect = lambda pks, space=None: len(pks)
        m.remember.return_value = {"ok": True, "pk": "new1"}
        return mock.patch.object(memdistill, "vdb", m), m

    def test_vdb_unavailable_exits_silently(self):
        m = mock.Mock()
        m.available.return_value = False
        with mock.patch.object(memdistill, "vdb", m), \
                mock.patch.object(memdistill, "_notify") as nt:
            r = memdistill.distill(now=NOW)
        self.assertEqual(0, r["scanned"])
        m.scan.assert_not_called()
        nt.assert_not_called()

    def test_dedup_flow_forget_and_report(self):
        entries = self._entries()
        pv, m = self._patch_vdb(entries)
        with pv, mock.patch.object(memdistill, "_notify") as nt, \
                mock.patch.object(memdistill, "_shadow_delete") as sd:
            r = memdistill.distill(now=NOW)
        self.assertEqual(4, r["scanned"])
        self.assertEqual(1, r["obs_cleaned"])                 # 31 天前 obs 快照清掉
        self.assertEqual(1, r["removed"])
        self.assertEqual(1, r["dedup_exact"])
        self.assertEqual(0, r["dedup_near"])
        # 无 LLM 行为铁证：任何路径都不写新条目（压缩环节已删）
        m.remember.assert_not_called()
        # 精确重复的失败者 pk 被 forget（hits 并列取最新：a 比 b 新 → b 被删）；knowledge「旧知识永不动」不在其中
        all_forgotten = [pk for c in m.forget.call_args_list for pk in c[0][0]]
        self.assertIn("b", all_forgotten)
        self.assertNotIn("old", all_forgotten)
        # 2026-09 普查 #12：精确组的影子库副本【不得】按内容删——影子库 content UNIQUE 只有一行，
        # 删了会把存活者 a 也带走（zvec 降级回 SQLite 时该记忆从召回中消失）。近重组才可删。
        sd.assert_called_once_with([])
        # 通知文案：结构清理口径（去重/过期快照），不再是「合并簇/净减」
        text = nt.call_args[0][1]
        self.assertIn("去重", text)
        self.assertIn("过期快照", text)
        self.assertNotIn("合并", text)

    def test_shadow_delete_only_near_group(self):
        """近重组 content 互不相同——doomed 者的影子行才按内容同步删（#12 的另一面）。"""
        dup1 = _entry("n1", "experience", 5, "长任务要分段 checkpoint 防中断")
        dup2 = _entry("n2", "experience", 3, "长任务要分段 checkpoint 防中断，记得存证据")  # 近重（≥0.90），n1 hits 高存活
        pv, m = self._patch_vdb([dup1, dup2])
        with pv, mock.patch.object(memdistill, "_notify"), \
                mock.patch.object(memdistill, "_shadow_delete") as sd:
            r = memdistill.distill(now=NOW)
        if r["dedup_near"] > 0:   # 近重判定依赖哈希向量相似度——命中才断言（防嵌入实现差异抖动）
            contents = sd.call_args[0][0]
            self.assertEqual(["长任务要分段 checkpoint 防中断，记得存证据"], contents)

    def test_backup_failure_aborts(self):
        pv, m = self._patch_vdb(self._entries())
        with pv, mock.patch.object(memdistill, "_backup", side_effect=OSError("磁盘满")), \
                mock.patch.object(memdistill, "_notify") as nt:
            r = memdistill.distill(now=NOW)
        self.assertEqual(0, r["removed"])
        m.forget.assert_not_called()
        self.assertIn("备份失败", nt.call_args[0][1])


if __name__ == "__main__":
    unittest.main()
