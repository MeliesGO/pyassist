# test_chat_events.py —— AI 聊天页渲染链路的 __PA__ 结构化事件契约用例。
# 覆盖：say/stream 原文直通（不双重转义，历史 bug：_enc 后过 JSON 通道 → 聊天页显示字面 \n）、
# step 思维链事件结构（kind 枚举 + tool/tool_done 配对字段）、_brief_result 摘要提取。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, assistant  # noqa: E402


def _emit_events(f, *args, **kw):
    """捕获 f 的 stdout，逐行解析 __PA__ 事件返回 list[dict]。"""
    buf = io.StringIO()
    with redirect_stdout(buf):
        f(*args, **kw)
    out = []
    for line in buf.getvalue().splitlines():
        if line.startswith("__PA__"):
            out.append(json.loads(line[len("__PA__"):]))
    return out


class TestEmitNoDoubleEscape(unittest.TestCase):
    """__PA__ JSON 通道自带转义：_enc 转义链必须消失，否则 UI 显示字面 \\n。"""

    def test_say_multiline_roundtrip(self):
        events = _emit_events(assistant._emit_say, "第一行\n第二行\n- 列表")
        self.assertEqual(1, len(events))
        self.assertEqual("say", events[0]["type"])
        self.assertEqual("第一行\n第二行\n- 列表", events[0]["content"])

    def test_stream_cb_raw_passthrough(self):
        assistant._last_stream_ts[0] = 0.0  # 绕过节流
        events = _emit_events(assistant._stream_cb, "**粗体**\n换行")
        self.assertEqual(1, len(events))
        self.assertEqual("stream", events[0]["type"])
        self.assertEqual("**粗体**\n换行", events[0]["content"])

    def test_stream_cb_empty_dropped(self):
        assistant._last_stream_ts[0] = 0.0
        events = _emit_events(assistant._stream_cb, "")
        self.assertEqual([], events)


class TestStepEvents(unittest.TestCase):
    """P4 思维链事件：kind ∈ tool/tool_done/thought/plan，tool 与 tool_done 靠 id 配对。"""

    def test_tool_pair_fields(self):
        events = _emit_events(
            lambda: (agent._emit_ui("step", kind="tool", id=3, name="run_script", label="运行脚本"),
                     agent._emit_ui("step", kind="tool_done", id=3, ok=False, brief="✗ 运行脚本: boom")))
        self.assertEqual(2, len(events))
        self.assertEqual({"type": "step", "kind": "tool", "id": 3, "name": "run_script", "label": "运行脚本"},
                         events[0])
        self.assertEqual("tool_done", events[1]["kind"])
        self.assertEqual(3, events[1]["id"])
        self.assertFalse(events[1]["ok"])

    def test_thought_and_plan(self):
        events = _emit_events(
            lambda: (agent._emit_ui("step", kind="thought", text="先查脚本"),
                     agent._emit_ui("step", kind="plan", steps=[{"text": "查", "status": "done"}])))
        self.assertEqual("thought", events[0]["kind"])
        self.assertEqual("plan", events[1]["kind"])
        self.assertEqual("done", events[1]["steps"][0]["status"])


class TestBriefResult(unittest.TestCase):
    def test_error_first(self):
        self.assertEqual("✗ 运行脚本: boom", agent._brief_result({"ok": False, "error": "boom"}, "run_script"))

    def test_count_output_message_priority(self):
        self.assertEqual("✓ 查看脚本列表: 5", agent._brief_result({"ok": True, "count": 5}, "list_scripts"))
        r = agent._brief_result({"ok": True, "output": "hello"}, "run_script")
        self.assertTrue(r.startswith("✓") and "hello" in r)

    def test_bare_ok(self):
        self.assertTrue(agent._brief_result({"ok": True}, "think").startswith("✓"))

    def test_truncation(self):
        r = agent._brief_result({"ok": True, "output": "x" * 500}, "run_script")
        self.assertLessEqual(len(r), 100)


class TestBriefResultEntityKeys(unittest.TestCase):
    """P0-2：list 类结果 →「名称:id」紧凑表，实体 id 不丢（压缩摘要后可跟进 get/run/toggle）。"""

    def test_scripts_compact_table_keeps_ids(self):
        r = agent._brief_result({"ok": True, "count": 2, "scripts": [
            {"id": 12, "name": "日报"}, {"id": 13, "name": "天气播报"}]}, "list_scripts")
        self.assertIn("日报:12", r)
        self.assertIn("天气播报:13", r)
        self.assertTrue(r.startswith("✓"))

    def test_long_list_bounded_with_overflow_marker(self):
        scripts = [{"id": i, "name": "脚本名称很长很长的" * 8 + "_%d" % i} for i in range(50)]
        r = agent._brief_result({"ok": True, "scripts": scripts}, "list_scripts")
        self.assertLessEqual(len(r), 640, "紧凑表总长必须受限（标签 + 600 字符条目预算）")
        self.assertIn("…等50项", r)
        self.assertIn(":0", r, "前段条目的 id 必须保住")

    def test_per_item_capped_at_80_chars(self):
        r = agent._brief_result({"ok": True, "scripts": [
            {"id": 1, "name": "长" * 200}]}, "list_scripts")
        entry = r.split(": ", 1)[1]
        self.assertLessEqual(len(entry), 80)
        self.assertTrue(entry.endswith(":1"), "超长名称只裁名称段，id 必须完整保住")

    def test_trigger_without_name_falls_back_to_type(self):
        r = agent._brief_result({"ok": True, "triggers": [
            {"id": 3, "type": "SCHEDULE", "scriptId": 9, "enabled": True}]}, "list_triggers")
        self.assertIn("SCHEDULE:3", r)

    def test_memory_items_use_content_and_id(self):
        r = agent._brief_result({"ok": True, "count": 1, "items": [
            {"id": 7, "content": "用户偏好：早报要简短"}]}, "memory_search")
        self.assertIn("用户偏好：早报要简短:7", r)

    def test_webapps_use_appid_as_identity(self):
        r = agent._brief_result({"ok": True, "apps": [
            {"appId": "exam-prep", "name": "考公刷题", "files": ["index.js"]}]}, "list_webapps")
        self.assertIn("考公刷题:exam-prep", r)

    def test_empty_entity_list_falls_through_to_count(self):
        self.assertEqual("✓ 列服务: 0", agent._brief_result(
            {"ok": True, "count": 0, "services": []}, "svc_list"))

    def test_scalar_priority_unchanged_without_entity_lists(self):
        self.assertEqual("✓ 查看脚本列表: 5", agent._brief_result({"ok": True, "count": 5}, "list_scripts"))
        r = agent._brief_result({"ok": True, "output": "hello"}, "run_script")
        self.assertIn("hello", r)


if __name__ == "__main__":
    unittest.main()
