# test_shizuku.py —— pyext.shizuku（Shizuku shell 级执行门面）宿主用例。
# 覆盖：缺桥/旧桥降级（不崩、可操作文案）/ 参数校验与超时钳制 / 状态映射 / 结果键位与截断透传。
# 桥经 mock.patch pyassist._bridge.get_bridge 注入（与真机 Chaquopy 注入同路径）。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import shizuku  # noqa: E402


def _bridge(state="ready", enabled=True, run_result=None, uid=2000):
    """仿 Kotlin ShizukuBridge 闸门行为的 mock：非 ready / 开关关时 run 直接回结构化错误。"""
    b = mock.Mock()
    b.shizuku.state.return_value = json.dumps({
        "ok": True, "state": state, "enabled": enabled,
        "uid": uid if state == "ready" else -1,
        "version": 13 if state in ("ready", "not_authorized") else -1,
        "sui": False})
    if run_result is not None:
        b.shizuku.run.return_value = json.dumps(run_result)
    elif state != "ready":
        msgs = {
            "not_installed": "未安装 Shizuku——先安装并用 ADB/无线调试启动",
            "not_running": "Shizuku 服务未运行——打开 Shizuku 应用启动服务",
            "not_authorized": "未授权 PyAssist 使用 Shizuku——工具 → Shizuku → 去授权",
        }
        b.shizuku.run.return_value = json.dumps({"ok": False, "error": msgs[state], "state": state})
    elif not enabled:
        b.shizuku.run.return_value = json.dumps({
            "ok": False, "state": "disabled",
            "error": "Shizuku 已授权但脚本调用开关未开——工具 → Shizuku 打开「允许脚本使用 Shizuku」"})
    else:
        b.shizuku.run.return_value = json.dumps({
            "ok": True, "exitCode": 0, "stdout": "uid=2000(shell)", "stderr": "",
            "truncated": False, "error": ""})
    return b


class TestShizukuPyext(unittest.TestCase):
    # ─── 缺桥降级（host/旧版 App/非 PyAssist 环境一律不崩） ───

    def test_bridge_missing_degrades(self):
        with mock.patch.object(shizuku._bridge, "get_bridge", side_effect=RuntimeError("未初始化")):
            self.assertFalse(shizuku.available())
            self.assertFalse(shizuku.authorized())
            st = shizuku.state()
            self.assertEqual("bridge_missing", st["state"])
            r = shizuku.run("id")
            self.assertFalse(r["ok"])
            self.assertEqual(-1, r["code"])
            self.assertIn("桥不可用", r["stderr"])

    def test_legacy_bridge_without_shizuku_field(self):
        legacy = mock.Mock(spec=[])  # 无 shizuku 属性 → AttributeError
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=legacy):
            self.assertFalse(shizuku.available())
            r = shizuku.run("id")
            self.assertFalse(r["ok"])
            self.assertIn("桥不可用", r["error"])

    # ─── 参数校验（不触桥） ───

    def test_blank_command_rejected_without_bridge(self):
        with mock.patch.object(shizuku._bridge, "get_bridge", side_effect=AssertionError("不应触桥")):
            r = shizuku.run("   ")
        self.assertFalse(r["ok"])
        self.assertIn("命令为空", r["error"])
        r2 = shizuku.run(None)
        self.assertFalse(r2["ok"])

    def test_timeout_coercion(self):
        b = _bridge()
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            shizuku.run("id")                              # 缺省 30
            shizuku.run("id", timeout="abc")               # 非法 → 30
            shizuku.run("id", timeout=9999)                # 钳到 600
            shizuku.run("id", timeout=0)                   # 钳到 1
        seen = [c[0][1] for c in b.shizuku.run.call_args_list]
        self.assertEqual([30, 30, 600, 1], seen)

    # ─── 状态映射与错误透传 ───

    def test_state_passthrough(self):
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=_bridge("ready", True)):
            st = shizuku.state()
        self.assertEqual("ready", st["state"])
        self.assertTrue(st["enabled"])
        self.assertEqual(2000, st["uid"])

    def test_unavailable_states(self):
        for state, kw in (("not_installed", "未安装"), ("not_running", "未运行"), ("not_authorized", "授权")):
            with mock.patch.object(shizuku._bridge, "get_bridge", return_value=_bridge(state, False)):
                self.assertFalse(shizuku.available())
                self.assertFalse(shizuku.authorized())
                r = shizuku.run("id")
                self.assertFalse(r["ok"])
                self.assertEqual(state, r["state"])
                self.assertIn(kw, r["error"])

    def test_authorized_but_switch_off(self):
        b = _bridge("ready", enabled=False, run_result={
            "ok": False, "error": "Shizuku 已授权但脚本调用开关未开——工具 → Shizuku 打开「允许脚本使用 Shizuku」",
            "state": "disabled"})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            self.assertFalse(shizuku.available())          # ready 但开关关
            self.assertTrue(shizuku.authorized())          # 授权本身在
            r = shizuku.run("id")
            self.assertFalse(r["ok"])
            self.assertEqual("disabled", r["state"])
            self.assertIn("开关", r["error"])

    # ─── 结果映射 ───

    def test_run_ok_mapping(self):
        b = _bridge(run_result={"ok": True, "exitCode": 0, "stdout": "hello", "stderr": "",
                                "truncated": False, "error": ""})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("echo hello", timeout=15)
        self.assertTrue(r["ok"])
        self.assertEqual(0, r["code"])
        self.assertEqual("hello", r["stdout"])
        self.assertFalse(r["truncated"])
        self.assertEqual(("echo hello", 15), b.shizuku.run.call_args[0])

    def test_shell_failure_is_data(self):
        # exitCode 非零仍 ok=True（与 shell.py/TermuxBridge 同契约：shell 失败是数据）
        b = _bridge(run_result={"ok": True, "exitCode": 1, "stdout": "", "stderr": "Permission denied",
                                "truncated": False, "error": ""})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("pm uninstall com.x")
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["code"])
        self.assertEqual("Permission denied", r["stderr"])

    def test_timeout_partial_output_kept(self):
        b = _bridge(run_result={"ok": False, "error": "命令超时（>5s），进程已强制终止",
                                "stdout": "部分输出", "stderr": "", "truncated": False, "timeout": True})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("sleep 999", timeout=5)
        self.assertFalse(r["ok"])
        self.assertTrue(r["timeout"])
        self.assertEqual("部分输出", r["stdout"])
        self.assertIn("超时", r["error"])

    def test_truncated_passthrough(self):
        b = _bridge(run_result={"ok": True, "exitCode": 0, "stdout": "x", "stderr": "",
                                "truncated": True, "error": ""})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("cat /big/file")
        self.assertTrue(r["ok"])
        self.assertTrue(r["truncated"])

    def test_bridge_exception_normalized(self):
        b = mock.Mock()
        b.shizuku.run.side_effect = RuntimeError("binder died")
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("id")
        self.assertFalse(r["ok"])
        self.assertIn("桥不可用", r["error"])

    def test_unparseable_bridge_reply(self):
        b = mock.Mock()
        b.shizuku.run.return_value = "not-json"
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            r = shizuku.run("id")
        self.assertFalse(r["ok"])
        self.assertIn("不可解析", r["error"])

    def test_output_helper(self):
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=_bridge()):
            self.assertEqual("uid=2000(shell)", shizuku.output("id"))
        b = _bridge(run_result={"ok": True, "exitCode": 3, "stdout": "x", "stderr": "",
                                "truncated": False, "error": ""})
        with mock.patch.object(shizuku._bridge, "get_bridge", return_value=b):
            self.assertIsNone(shizuku.output("false"))     # code!=0 → None


# ─── agent shizuku_run 工具挂载（G5 危险确认族 + 行动留痕；实现经 pyext.shizuku 薄封装） ───

from pyext import agent  # noqa: E402


class TestShizukuAgentTool(unittest.TestCase):
    def test_empty_command_rejected(self):
        r = agent._ti_shizuku_run({"command": "  "})
        self.assertFalse(r["ok"])
        self.assertIn("command", r["error"])

    def test_run_ok_mapping_and_tail_trim(self):
        with mock.patch.object(shizuku, "run", return_value={
                "ok": True, "code": 0, "stdout": "s" * 2000, "stderr": "e" * 800,
                "truncated": False}) as m:
            r = agent._ti_shizuku_run({"command": "dumpsys power", "timeout_sec": 10})
        self.assertTrue(r["ok"])
        self.assertEqual(0, r["exit_code"])
        self.assertEqual(1500, len(r["stdout"]))          # LLM 上下文友好：尾部 1500
        self.assertEqual(500, len(r["stderr"]))
        self.assertNotIn("truncated", r)
        self.assertEqual(("dumpsys power", 10), m.call_args[0])

    def test_gate_error_passthrough_with_state(self):
        with mock.patch.object(shizuku, "run", return_value={
                "ok": False, "code": -1, "stdout": "", "state": "not_authorized",
                "error": "未授权 PyAssist 使用 Shizuku——工具 → Shizuku → 去授权"}):
            r = agent._ti_shizuku_run({"command": "id"})
        self.assertFalse(r["ok"])
        self.assertEqual("not_authorized", r["state"])
        self.assertIn("去授权", r["error"])

    def test_timeout_flag_passthrough(self):
        with mock.patch.object(shizuku, "run", return_value={
                "ok": False, "code": -1, "stdout": "部分", "timeout": True,
                "error": "命令超时（>5s），进程已强制终止"}):
            r = agent._ti_shizuku_run({"command": "sleep 999", "timeout_sec": 5})
        self.assertFalse(r["ok"])
        self.assertTrue(r["timeout"])

    def test_truncated_passthrough(self):
        with mock.patch.object(shizuku, "run", return_value={
                "ok": True, "code": 0, "stdout": "x", "stderr": "", "truncated": True}):
            r = agent._ti_shizuku_run({"command": "cat /big"})
        self.assertTrue(r["ok"])
        self.assertTrue(r["truncated"])

    def test_pyext_exception_normalized(self):
        with mock.patch.object(shizuku, "run", side_effect=RuntimeError("boom")):
            r = agent._ti_shizuku_run({"command": "id"})
        self.assertFalse(r["ok"])
        self.assertIn("Shizuku 执行异常", r["error"])

    def test_danger_gate_journal_group_and_prompt_registered(self):
        # high 每次确认（uid 2000 系统面）；写类留痕进 actions；领域组登记；
        # S1b 起联动说明从 SYSTEM_PROMPT 迁入领域组索引（每轮注入，发现性不回归）；
        # S2b 起 shizuku 组与 termux/vision 并入 device_ops（本机系统面重操作）
        self.assertEqual("high", agent._DANGER_LEVEL["shizuku_run"])
        self.assertIn("shizuku_run", agent._JOURNAL_TOOLS)
        self.assertIn("shizuku_run", agent._TOOL_GROUPS["device_ops"][1])
        self.assertNotIn("shizuku", agent._TOOL_GROUPS)
        from pyext import capability
        idx = capability.groups_index_text()
        self.assertIn("shizuku_run", idx)
        self.assertIn("工具 → Shizuku", idx)


if __name__ == "__main__":
    unittest.main()
