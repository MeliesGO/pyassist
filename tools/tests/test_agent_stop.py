# test_agent_stop.py —— agent stop_execution 工具用例（评审 B1 修复，P1 批 2）。
# 背景：语音说「停掉它/别跑了」进 agent 后无任何 stop 工具，只能幻觉「已停止」。
# 修复：stop_execution 桥到主进程 ExecutionBus.stopExecution（bridge.agent listRunning/
# stopExecution；ExecutionOpsService 跨进程），停止「别的运行中脚本/任务」而非自杀——
# 自己任务（taskctx 归属 logId）与 Python 侧同进程目标只说明不动手；JS 任务可安全停止。
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
AGENT_API = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "api", "AgentApi.kt")
OPS_SVC = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "engine", "ExecutionOpsService.kt")
MANIFEST = os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()

MY_LOG = 99
RUNNING = [
    {"logId": 11, "scriptId": 5, "name": "看板.js", "triggerType": "MANUAL", "startedAt": 1, "isJs": True},
    {"logId": 22, "scriptId": 7, "name": "备份", "triggerType": "SCHEDULE", "startedAt": 2, "isJs": False},
    {"logId": MY_LOG, "scriptId": -1, "name": "语音助手/agent 任务", "triggerType": "VOICE", "startedAt": 3, "isJs": False},
]


def _fake_bridge(calls, running):
    def fake(method, *args):
        calls.append((method,) + args)
        if method == "listRunning":
            return {"ok": True, "running": running}
        if method == "stopExecution":
            return {"ok": True, "logId": args[0]}
        return {"ok": False, "error": "unexpected " + method}
    return fake


class TestStopToolRegistration(unittest.TestCase):
    """注册形态：核心常驻 + mid 确认 + 留痕（spec 钉死）。"""

    def test_registered_and_core(self):
        self.assertIn("stop_execution", agent._DISPATCH)
        self.assertIn("stop_execution", agent._CORE_TOOLS, "核心常驻工具集必须含 stop_execution")

    def test_danger_mid_and_journaled(self):
        self.assertEqual("mid", agent._DANGER_LEVEL["stop_execution"], "停止别人=执行面同级 mid")
        self.assertIn("stop_execution", agent._JOURNAL_TOOLS)


class TestStopToolBehavior(unittest.TestCase):
    """分流语义：JS 停、Python 说明不动手、自己排除/拒绝。"""

    def _run(self, args, running=RUNNING, my_log=MY_LOG):
        calls = []
        with mock.patch.object(agent, "_bridge_tool", side_effect=_fake_bridge(calls, running)), \
                mock.patch.object(agent.taskctx, "get", return_value=my_log):
            r = agent._ti_stop_execution(args)
        return r, calls

    def test_stop_all_others_mixed(self):
        r, calls = self._run({})
        self.assertTrue(r["ok"], r)
        self.assertEqual([11], [s["logId"] for s in r["stopped"]], "JS 任务被停止")
        self.assertEqual([22], [s["logId"] for s in r["skipped_python"]], "Python 任务只说明不动手")
        self.assertIn("本地快速停止", r["note"])
        # 桥调用形态：listRunning 一次 + stopExecution 仅对 JS logId（Python/自己一律不停）
        self.assertIn(("listRunning",), calls)
        self.assertIn(("stopExecution", 11), calls)
        self.assertNotIn(("stopExecution", 22), calls)
        self.assertNotIn(("stopExecution", MY_LOG), calls)

    def test_stop_self_excluded_from_default_list(self):
        # 不带 log_id：自己的 RUNNING 行天然被排除（只剩 JS+Python 两个候选）
        r, _ = self._run({}, running=[dict(RUNNING[2])])
        self.assertTrue(r["ok"], r)
        self.assertEqual([], r["stopped"])
        self.assertIn("没有别的运行中任务", r["note"])

    def test_stop_self_by_id_refused(self):
        r, calls = self._run({"log_id": MY_LOG})
        self.assertFalse(r["ok"])
        self.assertIn("自己", r["error"])
        self.assertNotIn(("stopExecution", MY_LOG), calls)

    def test_stop_unknown_id(self):
        r, _ = self._run({"log_id": 555})
        self.assertFalse(r["ok"])
        self.assertIn("不在运行中", r["error"])

    def test_stop_single_js_by_id(self):
        r, calls = self._run({"log_id": 11})
        self.assertTrue(r["ok"], r)
        self.assertEqual([("listRunning",), ("stopExecution", 11)], calls)
        self.assertIn("已停止", r["note"])

    def test_stop_single_python_by_id_explains(self):
        r, calls = self._run({"log_id": 22})
        self.assertTrue(r["ok"], r)
        self.assertEqual([], r["stopped"])
        self.assertEqual([22], [s["logId"] for s in r["skipped_python"]])
        self.assertNotIn(("stopExecution", 22), calls)

    def test_no_task_context_still_works(self):
        # taskctx 无归属（host/直跑）：按无自己处理，JS 照停
        r, calls = self._run({}, running=[dict(RUNNING[0])], my_log=None)
        self.assertTrue(r["ok"], r)
        self.assertIn(("stopExecution", 11), calls)


class TestStopBridgeContract(unittest.TestCase):
    """Kotlin 侧桥形态（源码级契约断言，漂移即红）：AgentApi → ExecutionOpsService → 主进程 ExecutionBus。"""

    def test_agent_api_surfaces(self):
        src = _read(AGENT_API)
        self.assertIn("fun listRunning()", src, "运行中清单面缺失")
        self.assertIn("fun stopExecution(logId: Long)", src, "停止面缺失")
        self.assertIn("ExecutionOpsService.call(", src, "停止必须跨进程走主进程 ExecutionOpsService")
        self.assertIn(".extension.equals(\"js\", ignoreCase = true)", src, "isJs 分流依据=.js 后缀")

    def test_ops_service_wires_main_bus(self):
        src = _read(OPS_SVC)
        self.assertIn("ep.executionBus().stopExecution(logId)", src, "必须触达主进程 ExecutionBus.stopExecution")
        self.assertIn("getRunning()", src, "停止前必须核对 logId 确在运行中（不瞎停）")

    def test_manifest_registers_service(self):
        src = _read(MANIFEST)
        self.assertIn(".engine.ExecutionOpsService", src, "ExecutionOpsService 未注册到 manifest")


if __name__ == "__main__":
    unittest.main()
