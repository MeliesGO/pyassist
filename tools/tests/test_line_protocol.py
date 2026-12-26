# test_line_protocol.py —— __PA__ 行协议事件契约（双端）。
# 向量：tools/tests/vectors/line_protocol.json（Kotlin 侧 LineProtocolVectorTest 同文件驱动
# AgentEventParser 解析断言；本文件校验 Python 发射端形状 + Kotlin 源码对拍防漂移）。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402
from pyext import assistant  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "line_protocol.json")
PARSER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                      "engine", "AgentEventParser.kt")
VIEWMODEL = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                         "ui", "ai", "AiChatViewModel.kt")


def _emit_capture(fn, *args, **kwargs):
    """捕获 __PA__ 行并还原 JSON（发射端语义形状）。"""
    buf = io.StringIO()
    with redirect_stdout(buf):
        fn(*args, **kwargs)
    out = buf.getvalue().strip()
    assert out.startswith("__PA__"), out
    return json.loads(out[len("__PA__"):])


class TestLineProtocolVector(unittest.TestCase):
    """发射端形状 == 向量 emit 字段（语义等价，键序无关）。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)

    def test_vector_well_formed(self):
        for ev in self.vec["events"]:
            self.assertIn("name", ev)
            self.assertIn("expect_kind", ev)
            if ev.get("emit"):
                self.assertIn("type", ev["emit"])

    def test_agent_emit_ui_matches_vector(self):
        for ev in self.vec["events"]:
            emit = ev.get("emit")
            if not emit:
                continue
            kwargs = {k: v for k, v in emit.items() if k != "type"}
            got = _emit_capture(agent._emit_ui, emit["type"], **kwargs)
            self.assertEqual(emit, got, "事件 %s 发射形状漂移" % ev["name"])

    def test_assistant_emit_matches_vector(self):
        for ev in self.vec["events"]:
            emit = ev.get("emit")
            if not emit or emit["type"] not in ("say", "stage", "stream"):
                continue
            kwargs = {k: v for k, v in emit.items() if k != "type"}
            got = _emit_capture(assistant._emit, emit["type"], **kwargs)
            self.assertEqual(emit, got, "事件 %s（assistant 通道）发射形状漂移" % ev["name"])

    def test_status_marks_consistent(self):
        # 向量内标记与 expect_brief 实际使用的标记一致（防向量自相矛盾）
        marks = self.vec["status_marks"]
        self.assertEqual("✓", marks["done"])
        self.assertEqual("→", marks["in_progress"])
        self.assertEqual("○", marks["pending"])


class TestKotlinSourceDriftGuard(unittest.TestCase):
    """Kotlin 解析端源码对拍（host 跑不了 Android，按 test_scene_api 先例正则断言源码）。"""

    @classmethod
    def setUpClass(cls):
        with open(PARSER, encoding="utf-8") as f:
            cls.parser_src = f.read()
        with open(VIEWMODEL, encoding="utf-8") as f:
            cls.vm_src = f.read()

    def test_parser_reads_steps_array_not_text(self):
        # plan 事件解析必须读 steps 数组（P5 修复：读 text 曾导致持久化条目恒空）
        self.assertIn('optJSONArray("steps")', self.parser_src)
        self.assertIn('in_progress', self.parser_src)

    def test_parser_delegate_marker(self):
        self.assertIn('"[子代理] "', self.parser_src)
        self.assertIn('optBoolean("delegate")', self.parser_src)

    def test_parser_say_cap_relaxed(self):
        # say 持久化上限 4000（此前 500，进程死亡恢复路径长回答截半）
        self.assertRegex(self.parser_src, r'"say" -> Parsed\("say", "", o\.optString\("content"\)\.take\(4000\)')

    def test_viewmodel_in_progress_mark(self):
        self.assertIn('"in_progress" -> "→"', self.vm_src)
        self.assertNotIn('"doing" -> "→"', self.vm_src, "旧枚举 doing 残留（发射端从不发 doing）")

    def test_viewmodel_delegate_marker(self):
        self.assertIn('optBoolean("delegate")', self.vm_src)
        self.assertIn("子代理·", self.vm_src)


if __name__ == "__main__":
    unittest.main()
