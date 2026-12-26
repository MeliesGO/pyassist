# test_agent_journal_ref.py —— 缺口① Step2 行动审计：留痕撤销定位（Gate 4 Journal 升级）。
# _journal_ref 纯函数向量（白名单 tool → {kind,id[,snap]}；停用向 toggle/job_cancel/goal_archive/
# 显式归档更新/memory 合并更新无干净逆操作 → 仅留痕无 ref）+ _journal_action 集成（aid/ref 落账、
# 失败不留痕、MCP 写启发不回归）+ 双端契约（kind 集合与 Kotlin ActionAudit.UNDOABLE_KINDS 对齐、
# spec 键 ⊆ _JOURNAL_TOOLS）。
import os
import re
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, dspace  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
ACTION_AUDIT_KT = os.path.join(
    ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "ActionAudit.kt")

# 与 Kotlin ActionAudit.UNDOABLE_KINDS 同集合（双端契约，漂移即红）
EXPECTED_KINDS = {"trigger", "watch", "skill", "job", "goal", "followup",
                  "script", "ws_file", "memory"}


class JournalRefVectors(unittest.TestCase):
    """_journal_ref 纯函数：白名单逐族取值路径 + 边界（缺 id/空串/合并更新/非白名单）。"""

    def test_触发器族_result_id_与_args_id(self):
        self.assertEqual({"kind": "trigger", "id": "7"},
                         agent._journal_ref("create_trigger", {}, {"ok": True, "id": 7}))
        self.assertEqual({"kind": "trigger", "id": "9"},
                         agent._journal_ref("create_agent_trigger", {}, {"ok": True, "id": 9, "kind": "agent"}))
        # 启用向 toggle 可撤（撤销=停用）；停用向自身即终态，再停一次是 no-op → 仅留痕
        self.assertEqual({"kind": "trigger", "id": "7"},
                         agent._journal_ref("toggle_trigger", {"id": 7, "enabled": True}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("toggle_trigger", {"id": 7, "enabled": False}, {"ok": True}))

    def test_watch_族(self):
        self.assertEqual({"kind": "watch", "id": "3"},
                         agent._journal_ref("watch_create", {"name": "盯电量"}, {"ok": True, "id": 3}))
        self.assertEqual({"kind": "watch", "id": "3"},
                         agent._journal_ref("watch_toggle", {"id": 3, "enabled": True}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("watch_toggle", {"id": 3, "enabled": False}, {"ok": True}))
        # watch_toggle enabled 缺省=True（工具签名口径）→ 留 ref
        self.assertEqual({"kind": "watch", "id": "3"},
                         agent._journal_ref("watch_toggle", {"id": 3}, {"ok": True}))

    def test_skill_与_job_族(self):
        self.assertEqual({"kind": "skill", "id": "12"},
                         agent._journal_ref("create_skill", {"name": "早报"}, {"ok": True, "id": 12, "name": "早报"}))
        self.assertEqual({"kind": "job", "id": "44"},
                         agent._journal_ref("job_enqueue", {}, {"ok": True, "id": 44}))
        # job_cancel 自身即"取消"终态（逆操作=重新入队，超出停用优先力度）→ 仅留痕
        self.assertIsNone(agent._journal_ref("job_cancel", {"job_id": 44}, {"ok": True}))

    def test_goal_族_嵌套_result_与_args_id(self):
        self.assertEqual({"kind": "goal", "id": "g_1730000000000"},
                         agent._journal_ref("goal_create", {"title": "背单词"},
                                            {"ok": True, "goal": {"id": "g_1730000000000"}}))
        # merged 合并更新同样带 goal.id（可定位既有目标）
        self.assertEqual({"kind": "goal", "id": "g_1"},
                         agent._journal_ref("goal_create", {}, {"ok": True, "merged": True, "goal": {"id": "g_1"}}))
        self.assertEqual({"kind": "goal", "id": "g_1"},
                         agent._journal_ref("goal_update", {"id": "g_1", "title": "改标题"}, {"ok": True}))
        # goal_archive / 显式归档更新自身即终态 → 仅留痕
        self.assertIsNone(agent._journal_ref("goal_archive", {"id": "g_1", "done": False}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("goal_update", {"id": "g_1", "status": "archived"}, {"ok": True}))

    def test_followup_按_text_定位(self):
        self.assertEqual({"kind": "followup", "id": "改天弄报表"},
                         agent._journal_ref("follow_up", {"kind": "promise", "text": "改天弄报表"},
                                            {"ok": True, "action": "added"}))

    def test_script_族(self):
        self.assertEqual({"kind": "script", "id": "5"},
                         agent._journal_ref("create_script", {"name": "x"}, {"ok": True, "id": 5}))
        for t in ("update_script", "patch_script", "rollback_script"):
            self.assertEqual({"kind": "script", "id": "5"},
                             agent._journal_ref(t, {"id": 5}, {"ok": True}), t)

    def test_ws_file_带改前快照_snap(self):
        self.assertEqual({"kind": "ws_file", "id": "shared/a.md", "snap": "20261222_101010_123"},
                         agent._journal_ref("ws_write", {"path": "shared/a.md"},
                                            {"ok": True, "snapshot": "20261222_101010_123"}))
        self.assertEqual({"kind": "ws_file", "id": "shared/a.md", "snap": "20261222_101010_123"},
                         agent._journal_ref("ws_delete", {"path": "shared/a.md"},
                                            {"ok": True, "snapshot": "20261222_101010_123"}))
        # 新建文件无改前快照 → ref 无 snap（Kotlin 侧回落最新快照/明确报错，不猜）
        self.assertEqual({"kind": "ws_file", "id": "new.py"},
                         agent._journal_ref("ws_write", {"path": "new.py"}, {"ok": True}))
        self.assertEqual({"kind": "ws_file", "id": "shared/a.md"},
                         agent._journal_ref("ws_edit", {"path": "shared/a.md"}, {"ok": True, "snapshot": None}))

    def test_memory_新增留_ref_合并更新不留(self):
        self.assertEqual({"kind": "memory", "id": "31"},
                         agent._journal_ref("memory_save", {"content": "x"},
                                            {"ok": True, "id": 31, "updated": False}))
        # 同内容合并更新：删它会灭掉动作前就存在的旧记忆，不是干净逆操作 → 仅留痕
        self.assertIsNone(agent._journal_ref("memory_save", {"content": "x"},
                                             {"ok": True, "id": 31, "updated": True}))

    def test_非白名单与缺_id_不留_ref(self):
        self.assertIsNone(agent._journal_ref("notify", {"title": "x"}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("memory_search", {"query": "x"}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("mcp__notion__write", {}, {"ok": True}))
        self.assertIsNone(agent._journal_ref("create_trigger", {}, {"ok": True}))          # result 缺 id
        self.assertIsNone(agent._journal_ref("toggle_trigger", {}, {"ok": True}))          # args 缺 id
        self.assertIsNone(agent._journal_ref("toggle_trigger", {"id": ""}, {"ok": True}))  # 空串
        self.assertIsNone(agent._journal_ref("goal_create", {}, {"ok": True, "goal": {}}))  # 嵌套缺 id
        self.assertIsNone(agent._journal_ref("create_trigger", None, None))                 # 双 None 不炸


class JournalActionIntegration(unittest.TestCase):
    """_journal_action 落账形状：aid（12 位 hex）+ ref + 原有四字段；失败/只读不留痕。"""

    def _capture(self, name, args, result):
        with mock.patch.object(dspace, "append") as ap:
            agent._journal_action(name, args, result)
            return ap

    def test_成功写类落账带_aid_与_ref(self):
        ap = self._capture("create_trigger", {"script_id": 1, "type": "SCHEDULE"},
                           {"ok": True, "id": 7, "type": "SCHEDULE"})
        ap.assert_called_once()
        space, rec = ap.call_args[0]
        self.assertEqual("actions", space)
        self.assertEqual("create_trigger", rec["tool"])
        self.assertIn("label", rec)
        self.assertIn("brief", rec)
        self.assertIn("source", rec)
        self.assertRegex(rec["aid"], r"^[0-9a-f]{12}$")
        self.assertEqual({"kind": "trigger", "id": "7"}, rec["ref"])

    def test_非白名单写类有_aid_无_ref(self):
        ap = self._capture("notify", {"title": "提醒", "text": "x"}, {"ok": True})
        ap.assert_called_once()
        rec = ap.call_args[0][1]
        self.assertRegex(rec["aid"], r"^[0-9a-f]{12}$")
        self.assertNotIn("ref", rec)

    def test_失败结果不留痕(self):
        ap = self._capture("create_trigger", {}, {"ok": False, "error": "cron 非法"})
        ap.assert_not_called()

    def test_只读工具不留痕(self):
        ap = self._capture("list_triggers", {}, {"ok": True, "triggers": []})
        ap.assert_not_called()

    def test_mcp_写启发留痕_source_标服务名_无_ref(self):
        ap = self._capture("mcp__notion__create_page", {"title": "x"}, {"ok": True})
        ap.assert_called_once()
        rec = ap.call_args[0][1]
        self.assertIn("MCP:notion", rec["source"])
        self.assertNotIn("ref", rec)
        # 只读启发不回归
        ap2 = self._capture("mcp__notion__search_pages", {}, {"ok": True})
        ap2.assert_not_called()

    def test_留痕异常不阻塞主路径(self):
        with mock.patch.object(dspace, "append", side_effect=RuntimeError("db locked")):
            agent._journal_action("create_trigger", {}, {"ok": True, "id": 1})  # 不抛即过


class CrossLanguageContract(unittest.TestCase):
    """双端契约：kind 集合与 Kotlin UNDOABLE_KINDS 对齐；spec 键全部在册 _JOURNAL_TOOLS。"""

    def test_kind_集合与_Kotlin_对齐(self):
        kinds = {kind for kind, _path in agent._JOURNAL_REF_SPECS.values()}
        self.assertEqual(EXPECTED_KINDS, kinds)
        with open(ACTION_AUDIT_KT, encoding="utf-8") as f:
            src = f.read()
        m = re.search(r"UNDOABLE_KINDS\s*=\s*setOf\(([^)]*)\)", src, re.S)
        self.assertIsNotNone(m, "Kotlin UNDOABLE_KINDS 声明缺失")
        kt_kinds = set(re.findall(r'"([a-z_]+)"', m.group(1)))
        self.assertEqual(kinds, kt_kinds, "Python ref kind 与 Kotlin 可撤销族漂移")

    def test_spec_键全部是留痕工具(self):
        for t in agent._JOURNAL_REF_SPECS:
            self.assertIn(t, agent._JOURNAL_TOOLS, "%s 有 ref spec 却不在留痕集合" % t)


if __name__ == "__main__":
    unittest.main()