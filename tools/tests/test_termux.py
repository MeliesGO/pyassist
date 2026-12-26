# test_termux.py —— agent termux_run 工具（路线 3 外挂互操作）宿主用例。
# 覆盖：参数校验 / 三态结构化错误（未安装/未授权不崩）/ 桥异常归一 / 结果映射与截断透传 /
# 风险闸门与留痕登记。桥经 mock.patch agent._agent_api 注入。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


def _api(state="ready", run_result=None):
    api = mock.Mock()
    api.termuxState.return_value = json.dumps({"state": state})
    api.termuxRun.return_value = json.dumps(run_result or {
        "ok": True, "exitCode": 0, "stdout": "ffmpeg version 6.1", "stderr": "",
        "truncated": False, "errmsg": "", "error": ""})
    return api


class TestTermuxTool(unittest.TestCase):
    def test_empty_command_rejected(self):
        r = agent._ti_termux_run({"command": "   "})
        self.assertFalse(r["ok"])
        self.assertIn("command", r["error"])

    def test_not_installed_structured(self):
        with mock.patch.object(agent, "_agent_api", return_value=_api(state="not_installed")):
            r = agent._ti_termux_run({"command": "ffmpeg -version"})
        self.assertFalse(r["ok"])
        self.assertEqual("not_installed", r["state"])
        self.assertIn("F-Droid", r["error"])          # 引导安装文案

    def test_not_granted_structured(self):
        with mock.patch.object(agent, "_agent_api", return_value=_api(state="not_granted")):
            r = agent._ti_termux_run({"command": "ls"})
        self.assertFalse(r["ok"])
        self.assertEqual("not_granted", r["state"])
        self.assertIn("权限与授权", r["error"])        # 引导授权文案

    def test_run_ok_mapping(self):
        api = _api()
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_termux_run({"command": "ffmpeg -version", "timeout_sec": 30})
        self.assertTrue(r["ok"])
        self.assertEqual(0, r["exit_code"])
        self.assertIn("ffmpeg version", r["stdout"])
        self.assertNotIn("truncated", r)               # 未截断不带该字段
        # 桥调用参数透传（workdir 缺省空串）
        args = api.termuxRun.call_args[0]
        self.assertEqual("ffmpeg -version", args[0])
        self.assertEqual("", args[1])
        self.assertEqual(30, args[2])

    def test_truncated_and_errmsg_passthrough(self):
        api = _api(run_result={"ok": True, "exitCode": 0, "stdout": "长输出",
                               "stderr": "", "truncated": True, "errmsg": "", "error": ""})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_termux_run({"command": "big"})
        self.assertTrue(r["ok"])
        self.assertTrue(r["truncated"])                # 截断标记透传

    def test_bridge_exception_normalized(self):
        api = mock.Mock()
        api.termuxState.return_value = json.dumps({"state": "ready"})
        api.termuxRun.side_effect = RuntimeError("boom")
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_termux_run({"command": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("Termux 执行异常", r["error"])

    def test_error_field_marks_not_ok(self):
        api = _api(run_result={"ok": False, "exitCode": -1, "stdout": "", "stderr": "",
                               "truncated": False, "errmsg": "", "error": "等待 Termux 结果超时"})
        with mock.patch.object(agent, "_agent_api", return_value=api):
            r = agent._ti_termux_run({"command": "sleep 999"})
        self.assertFalse(r["ok"])
        self.assertIn("超时", r["error"])

    def test_danger_gate_and_journal_registered(self):
        # high 每次确认（Termux 能碰共享存储）；写类留痕进 actions
        self.assertEqual("high", agent._DANGER_LEVEL["termux_run"])
        self.assertIn("termux_run", agent._JOURNAL_TOOLS)
        # S1b 起联动说明从 SYSTEM_PROMPT 迁入领域组索引（每轮注入）
        from pyext import capability
        idx = capability.groups_index_text()
        self.assertIn("termux_run", idx)
        self.assertIn("Termux 联动", idx)


if __name__ == "__main__":
    unittest.main()
