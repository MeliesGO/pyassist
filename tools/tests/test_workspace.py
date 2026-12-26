# test_workspace.py —— pyext/workspace.py（agent 编码工作区）宿主用例。
# 覆盖：沙箱逃逸拒绝（../、绝对路径、软链）/ 快照创建与回滚（回滚前再快照）/ 保留策略 prune /
# edit 唯一性语义 / list 排除 .snapshots / run 接线（runner 与桥均可 mock）。
import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

_HOME = tempfile.mkdtemp(prefix="pyassist-test-")
os.environ["HOME"] = _HOME

from pyext import workspace  # noqa: E402

WS = os.path.join(_HOME, "workspace")


def _write_raw(rel, content):
    p = os.path.join(WS, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        f.write(content)


class _WsTestCase(unittest.TestCase):
    def setUp(self):
        self._prev_home = os.environ.get("HOME")
        os.environ["HOME"] = _HOME
        shutil.rmtree(WS, ignore_errors=True)
        os.makedirs(WS, exist_ok=True)

    def tearDown(self):
        if self._prev_home is None:
            os.environ.pop("HOME", None)
        else:
            os.environ["HOME"] = self._prev_home


class TestSandbox(_WsTestCase):
    """沙箱硬约束：realpath 前缀外一律拒绝。"""

    def test_parent_escape_rejected(self):
        _write_raw("ok.py", "x = 1")
        outside = os.path.join(os.environ["HOME"], "secret.txt")
        with open(outside, "w") as f:
            f.write("机密")
        for evil in ("../secret.txt", "a/../../secret.txt", "..", "sub/../../.."):
            r = workspace.read_file(evil)
            self.assertFalse(r["ok"], evil)
            self.assertIn("沙箱", r["error"], evil)
        self.assertFalse(workspace.write_file("../evil.py", "x").get("ok"))
        self.assertFalse(workspace.delete_path("../secret.txt").get("ok"))
        self.assertTrue(os.path.exists(outside))   # 越界目标毫发无损

    def test_absolute_path_rejected(self):
        r = workspace.read_file("/etc/hostname")
        self.assertFalse(r["ok"])
        self.assertFalse(workspace.write_file("/tmp/evil.py", "x").get("ok"))
        self.assertFalse(os.path.exists("/tmp/evil.py"))

    def test_symlink_escape_rejected(self):
        outside = tempfile.mkdtemp(prefix="pyassist-outside-")
        with open(os.path.join(outside, "x.py"), "w") as f:
            f.write("x = 1")
        link = os.path.join(WS, "linkdir")
        os.symlink(outside, link)
        r = workspace.read_file("linkdir/x.py")
        self.assertFalse(r["ok"], "软链逃逸必须拦")   # realpath 解析到 workspace 外 → 拒绝
        # workspace 内的正常软链（指向内部）放行
        _write_raw("real/a.py", "y = 2")
        os.symlink(os.path.join(WS, "real"), os.path.join(WS, "alias"))
        r2 = workspace.read_file("alias/a.py")
        self.assertTrue(r2["ok"])

    def test_read_ok_and_line_numbers(self):
        _write_raw("a.py", "l1\nl2\nl3\n")
        r = workspace.read_file("a.py")
        self.assertTrue(r["ok"])
        self.assertEqual(3, r["total_lines"])
        self.assertIn("   1 | l1", r["content"])
        # 截断：头尾各半 + 省略标记
        _write_raw("big.txt", "\n".join("行%d" % i for i in range(1000)))
        r2 = workspace.read_file("big.txt", max_lines=100)
        self.assertTrue(r2["truncated"])
        self.assertEqual(1000, r2["total_lines"])
        self.assertIn("省略 900 行", r2["content"])


class TestReadPagination(_WsTestCase):
    """ws_read 分页：offset 窗口 + has_more/next_offset 续读信号（评审项 1）。"""

    BIG = "\n".join("行%d" % i for i in range(1, 1001))   # 行1..行1000

    def test_head_tail_gives_paging_signals(self):
        _write_raw("big.txt", self.BIG)
        r = workspace.read_file("big.txt", max_lines=100)
        self.assertTrue(r["truncated"])
        self.assertTrue(r["has_more"])
        self.assertEqual(51, r["next_offset"])           # 头半 50 行之后的中段起点
        self.assertIn("offset=51", r["hint"])

    def test_offset_window_and_follow_through(self):
        _write_raw("big.txt", self.BIG)
        r = workspace.read_file("big.txt", max_lines=100, offset=101)
        self.assertTrue(r["ok"])
        self.assertIn(" 101 | 行101", r["content"])
        self.assertIn(" 200 | 行200", r["content"])
        self.assertNotIn("省略", r["content"])           # offset 窗口不做头尾省略
        self.assertTrue(r["has_more"])
        self.assertEqual(201, r["next_offset"])
        self.assertIn("offset=201", r["hint"])
        # 逐页走到尾页：中段信息（原头尾省略丢掉的部分）完整可取回
        seen = []
        off = 51
        while off is not None:
            page = workspace.read_file("big.txt", max_lines=100, offset=off)
            seen += [ln.split(" | ", 1)[1] for ln in page["content"].splitlines()]
            off = page["next_offset"] if page["has_more"] else None
        self.assertEqual(["行%d" % i for i in range(51, 1001)], seen)

    def test_offset_tail_page_no_more(self):
        _write_raw("big.txt", self.BIG)
        r = workspace.read_file("big.txt", max_lines=100, offset=901)
        self.assertFalse(r["has_more"])
        self.assertIsNone(r["next_offset"])
        self.assertNotIn("hint", r)
        self.assertTrue(r["truncated"])                  # 非全文（起点不在 1）
        self.assertIn("1000 | 行1000", r["content"])

    def test_offset_clamped_and_small_file_unaffected(self):
        _write_raw("big.txt", self.BIG)
        r = workspace.read_file("big.txt", max_lines=100, offset=99999)   # 越界钳到尾
        self.assertTrue(r["ok"])
        self.assertFalse(r["has_more"])
        _write_raw("s.py", "a\nb\n")
        r2 = workspace.read_file("s.py")
        self.assertFalse(r2["truncated"])
        self.assertFalse(r2["has_more"])
        self.assertIsNone(r2["next_offset"])


class TestSearch(_WsTestCase):
    """ws_search：正则/字面量检索、路径过滤、大小写开关、上限截断（评审项 2）。"""

    def test_basic_hits_and_case_switch(self):
        _write_raw("proj/a.py", "def calc():\n    return 1\n")
        _write_raw("proj/sub/b.md", "see CALC here\n")
        r = workspace.search("calc", "proj")
        self.assertTrue(r["ok"])
        files = {(m["file"], m["line"]) for m in r["matches"]}
        self.assertEqual({("proj/a.py", 1), ("proj/sub/b.md", 1)}, files)  # 默认大小写不敏感
        self.assertEqual("def calc():", r["matches"][0]["text"])
        r2 = workspace.search("calc", "proj", case_sensitive=True)
        self.assertEqual(["proj/a.py"], sorted({m["file"] for m in r2["matches"]}))

    def test_regex_and_literal_fallback(self):
        _write_raw("a.txt", "x + y\nx   y\nx (\n")
        r = workspace.search(r"x \+ y", ".")
        self.assertEqual(1, r["count"])                  # 正则命中字面 "x + y"
        r2 = workspace.search("x (", ".")                # 非法正则 → 按字面量搜
        self.assertEqual(1, r2["count"])
        self.assertEqual(3, r2["matches"][0]["line"])

    def test_path_filter_single_file_and_no_match(self):
        _write_raw("proj/a.py", "needle\n")
        _write_raw("proj/b.py", "needle\n")
        r = workspace.search("needle", "proj/a.py")
        self.assertEqual(["proj/a.py"], [m["file"] for m in r["matches"]])
        self.assertEqual(0, workspace.search("nothing-here", "proj")["count"])
        self.assertFalse(workspace.search("needle", "nosuchdir")["ok"])
        self.assertFalse(workspace.search("  ", "proj")["ok"])   # 空 pattern 拒绝

    def test_max_results_truncated_and_snapshots_skipped(self):
        _write_raw("m.txt", "\n".join("hit %d" % i for i in range(100)))
        r = workspace.search("hit", ".", max_results=10)
        self.assertEqual(10, r["count"])
        self.assertTrue(r["truncated"])
        # 快照目录不参与检索
        workspace.write_file("m.txt", "hit 改版")
        r2 = workspace.search("hit", ".", max_results=200)
        self.assertFalse(any(".snapshots" in m["file"] for m in r2["matches"]), r2["matches"])


class TestSnapshotAndRestore(_WsTestCase):
    """快照：写/改/删/回滚前自动留；回滚前现场也留一份。"""

    def test_snapshot_on_overwrite_not_on_create(self):
        r1 = workspace.write_file("a.txt", "v1")
        self.assertTrue(r1["ok"])
        self.assertNotIn("snapshot", r1)          # 新建无旧版可快
        r2 = workspace.write_file("a.txt", "v2")
        self.assertIn("snapshot", r2)             # 覆盖前快照
        h = workspace.history("a.txt")
        self.assertEqual(1, h["count"])

    def test_restore_and_presnapshot(self):
        workspace.write_file("a.txt", "v1")
        workspace.write_file("a.txt", "v2")
        ts = workspace.history("a.txt")["snapshots"][0]["ts"]
        r = workspace.restore("a.txt", ts)
        self.assertTrue(r["ok"])
        self.assertIn("snapshot", r)              # 回滚前对 v2 现场也留了快照
        self.assertEqual("v1", workspace.read_file("a.txt")["content"].split("| ", 1)[1])
        # 回滚可再回滚（v2 现场快照在册）
        h = workspace.history("a.txt")
        self.assertEqual(2, h["count"])

    def test_delete_snapshots_first(self):
        workspace.write_file("a.txt", "bye")
        r = workspace.delete_path("a.txt")
        self.assertTrue(r["ok"])
        self.assertIn("snapshot", r)
        self.assertFalse(os.path.exists(os.path.join(WS, "a.txt")))
        # 找回
        ts = workspace.history("a.txt")["snapshots"][0]["ts"]
        self.assertTrue(workspace.restore("a.txt", ts)["ok"])
        self.assertEqual("bye", workspace.read_file("a.txt")["content"].split("| ", 1)[1])
        # 目录只删空目录
        os.makedirs(os.path.join(WS, "d"))
        self.assertTrue(workspace.delete_path("d")["ok"])
        _write_raw("d2/f.txt", "x")
        self.assertFalse(workspace.delete_path("d2")["ok"])   # 非空目录拒绝递归删
        self.assertTrue(os.path.exists(os.path.join(WS, "d2", "f.txt")))

    def test_prune_per_file_limit(self):
        with mock.patch.object(workspace, "_MAX_PER_FILE", 3):
            for i in range(6):
                workspace.write_file("a.txt", "v%d" % i)
        h = workspace.history("a.txt")
        self.assertEqual(3, h["count"])           # 只留最新 3 份（6 次覆盖 → 6 份快照 → 裁到 3）

    def test_prune_total_bytes(self):
        _write_raw("big.bin", "x" * 2048)
        with mock.patch.object(workspace, "_MAX_TOTAL_BYTES", 3000):
            for i in range(4):                    # 4 份 × 2KB ≈ 8KB > 3KB 上限 → 从最旧清
                with open(os.path.join(WS, "big.bin"), "a") as f:
                    f.write("y")
                workspace.write_file("big.bin", "x" * 2048)
        h = workspace.history("big.bin")
        snap_root = os.path.join(WS, ".snapshots")
        total = sum(os.path.getsize(os.path.join(dp, f))
                    for dp, _, fns in os.walk(snap_root) for f in fns)
        self.assertLessEqual(total, 3000 + 2048)  # 写后 prune 到上限附近（最后一份写入后可略超一轮）
        self.assertLess(h["count"], 4)


class TestEdit(_WsTestCase):
    """ws_edit 唯一性语义：0 次报未找到，>1 次报 occurrences，=1 精确替换。"""

    def test_unique_replace(self):
        _write_raw("a.py", "def f():\n    return 1\n")
        r = workspace.edit_file("a.py", "return 1", "return 42")
        self.assertTrue(r["ok"])
        self.assertIn("return 42", workspace.read_file("a.py")["content"])

    def test_not_found(self):
        _write_raw("a.py", "x = 1\n")
        r = workspace.edit_file("a.py", "不存在的文本", "y")
        self.assertFalse(r["ok"])
        self.assertIn("未找到", r["error"])

    def test_ambiguous_rejected_with_occurrences(self):
        _write_raw("a.py", "x = 1\ny = 1\nz = 1\n")
        r = workspace.edit_file("a.py", "= 1", "= 2")
        self.assertFalse(r["ok"])
        self.assertEqual(3, r["occurrences"])
        self.assertIn("不唯一", r["error"])
        # 原文未动
        self.assertIn("z = 1", workspace.read_file("a.py")["content"])


class TestList(_WsTestCase):
    def test_tree_excludes_snapshots(self):
        _write_raw("proj/main.py", "x")
        _write_raw("proj/lib/util.py", "y")
        workspace.write_file("proj/main.py", "x2")   # 产生快照
        r = workspace.list_tree(".")
        self.assertTrue(r["ok"])
        self.assertIn("proj/", r["tree"])
        self.assertIn("proj/main.py", r["tree"])
        self.assertIn("proj/lib/", r["tree"])
        self.assertFalse(any(".snapshots" in p for p in r["tree"]), r["tree"])


class TestRun(_WsTestCase):
    """ws_run 接线：.py 同进程 runner（mock）；.js 走桥（mock AgentApi）。"""

    def test_py_runs_via_runner_with_runlog_bookkeeping(self):
        _write_raw("t.py", "print('hi')")
        calls = []

        import types
        fake_runner = types.ModuleType("runner")
        fake_runner.run_script = lambda path, params, log_id: (calls.append(
            (path, json.loads(params))) or (True, ""))
        api = mock.Mock()
        api.startRunLog.return_value = json.dumps({"logId": 77})
        api.finishRunLog.return_value = "{}"
        with mock.patch.dict(sys.modules, {"runner": fake_runner}), \
                mock.patch.object(workspace, "_agent_api", return_value=api):
            r = workspace.run_file("t.py", {"k": "v"})
        self.assertTrue(r["ok"])
        self.assertEqual("SUCCESS", r["status"])
        self.assertEqual(77, r["logId"])
        self.assertTrue(calls[0][0].endswith("t.py"))
        self.assertEqual("agent_ws", calls[0][1]["trigger"])   # trigger 固定注入
        self.assertEqual("v", calls[0][1]["k"])
        api.finishRunLog.assert_called_once_with(77, "SUCCESS", mock.ANY)

    def test_js_goes_through_bridge(self):
        _write_raw("t.js", "console.log(1)")
        api = mock.Mock()
        api.runJsFile.return_value = json.dumps(
            {"status": "SUCCESS", "logId": 88, "output": "1\n"})
        with mock.patch.object(workspace, "_agent_api", return_value=api):
            r = workspace.run_file("t.js")
        self.assertTrue(r["ok"])
        self.assertEqual(88, r["logId"])
        self.assertEqual("1", r["output"].strip())
        # 桥拿到的是 workspace 内绝对路径
        self.assertTrue(api.runJsFile.call_args[0][0].startswith(WS))

    def test_run_rejects_bad_path_and_missing(self):
        self.assertFalse(workspace.run_file("../x.py")["ok"])
        self.assertFalse(workspace.run_file("nosuch.py")["ok"])
        _write_raw("t.txt", "x")
        self.assertFalse(workspace.run_file("t.txt")["ok"])   # 限 .py/.js

    def test_write_validates_py_when_given(self):
        def fake_validate(code):
            return ["语法错误: 第 1 行"] if "broken" in code else []
        r = workspace.write_file("bad.py", "def broken(:", validate_py=fake_validate)
        self.assertFalse(r["ok"])
        self.assertIn("静态校验未通过", r["error"])
        self.assertFalse(os.path.exists(os.path.join(WS, "bad.py")))

    def test_run_output_truncated_marker(self):
        """ws_run 静默截尾契约修复（评审项 1③/评审 7）：大输出必须带 truncated 标记与剩余提示。"""
        _write_raw("t.py", "print('x' * 3000)")
        import types
        fake_runner = types.ModuleType("runner")

        def _run(path, params, log_id):
            print("x" * 3000)
            return True, ""
        fake_runner.run_script = _run
        api = mock.Mock()
        api.startRunLog.return_value = json.dumps({"logId": 66})
        api.finishRunLog.return_value = "{}"
        with mock.patch.dict(sys.modules, {"runner": fake_runner}), \
                mock.patch.object(workspace, "_agent_api", return_value=api):
            r = workspace.run_file("t.py")
        self.assertTrue(r["ok"])
        self.assertEqual(1500, len(r["output"]))
        self.assertTrue(r["truncated"])
        self.assertIn("输出已截断", r["note"])
        # 完整输出仍进 run_logs（截断只发生在回喂模型的通道）
        self.assertEqual(3000, len(api.finishRunLog.call_args[0][2]))
        # 小输出不带标记
        fake_runner.run_script = lambda path, params, log_id: (print("短"), (True, ""))[1]
        with mock.patch.dict(sys.modules, {"runner": fake_runner}), \
                mock.patch.object(workspace, "_agent_api", return_value=api):
            r2 = workspace.run_file("t.py")
        self.assertNotIn("truncated", r2)


class TestWsRootMarker(unittest.TestCase):
    """工作区根跟随 App 侧标记（产物归工作区 P1）：$HOME/workspace_root.json 有 root 用它，
    缺失/损坏/空值一律回落 $HOME/workspace；沙箱前缀同步生效。"""

    MARKER = os.path.join(_HOME, "workspace_root.json")

    def setUp(self):
        self._prev_home = os.environ.get("HOME")
        os.environ["HOME"] = _HOME

    def tearDown(self):
        if os.path.exists(self.MARKER):
            os.remove(self.MARKER)
        if self._prev_home is None:
            os.environ.pop("HOME", None)
        else:
            os.environ["HOME"] = self._prev_home

    def test_fallback_without_marker(self):
        self.assertEqual(os.path.realpath(WS), workspace.ws_root())

    def test_follows_marker(self):
        custom = tempfile.mkdtemp(prefix="pyassist-custom-ws-")
        with open(self.MARKER, "w", encoding="utf-8") as f:
            json.dump({"root": custom}, f)
        self.assertEqual(os.path.realpath(custom), workspace.ws_root())
        # 沙箱同步：新根内可读写，旧根路径反而越界
        os.makedirs(os.path.join(custom, "sub"), exist_ok=True)
        r = workspace.write_file("sub/a.py", "x = 1\n")
        self.assertTrue(r["ok"], r)
        self.assertTrue(os.path.isfile(os.path.join(custom, "sub", "a.py")))
        rel_to_old = os.path.relpath(os.path.join(WS, "s.py"), custom)
        self.assertFalse(workspace.write_file(rel_to_old, "x")["ok"])

    def test_corrupt_or_blank_marker_falls_back(self):
        with open(self.MARKER, "w", encoding="utf-8") as f:
            f.write("{oops")
        self.assertEqual(os.path.realpath(WS), workspace.ws_root())
        with open(self.MARKER, "w", encoding="utf-8") as f:
            json.dump({"root": ""}, f)
        self.assertEqual(os.path.realpath(WS), workspace.ws_root())


if __name__ == "__main__":
    unittest.main()
