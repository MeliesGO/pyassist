# test_cancel_token.py —— Phase 1.2 任务级取消协议（Python 侧行为 + 双端源码契约/向量对拍）。
import json
import os
import sys
import tempfile
import threading
import time
import types
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
sys.path.insert(0, os.path.abspath(os.path.join(ROOT, "app", "src", "main", "python")))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import runner  # noqa: E402
from pyext import taskctx  # noqa: E402

VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "task_cancel.json")
JAVA = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist")
PY_SRC = os.path.join(ROOT, "app", "src", "main", "python")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestCancelTokenBehavior(unittest.TestCase):
    def tearDown(self):
        taskctx.clear()

    def test_check_and_sleep_raise_script_cancelled(self):
        ctx = taskctx.set(11)
        self.assertFalse(taskctx.is_cancelled())
        taskctx.check_cancel()
        ctx.token.set()
        with self.assertRaises(taskctx.ScriptCancelled):
            taskctx.check_cancel()
        with self.assertRaises(taskctx.ScriptCancelled):
            taskctx.sleep(5)
        self.assertIsInstance(taskctx.ScriptCancelled("x"), BaseException)

    def test_pending_cancel_before_set_is_consumed(self):
        self.assertFalse(taskctx.cancel(12))
        taskctx.set(12)
        self.assertTrue(taskctx.is_cancelled(), "排队中被取消：任务启动即带取消标记")
        taskctx.clear()
        taskctx.set(12)
        self.assertFalse(taskctx.is_cancelled(), "pending 标记一次性消费，不污染后续复用")

    def test_cancel_finished_id_returns_false_without_pending_leak(self):
        taskctx.set(13)
        taskctx.clear()
        self.assertFalse(taskctx.cancel(13))
        taskctx.set(13)
        self.assertFalse(taskctx.is_cancelled(), "已结束 logId 的迟到取消不得误伤新任务")

    def test_cancel_unset_unknown_id_and_cancel_requires_id(self):
        self.assertFalse(taskctx.cancel(0))
        self.assertFalse(taskctx.cancel(None))
        self.assertFalse(taskctx.cancel(9999))
        taskctx.set(9999)
        self.assertTrue(taskctx.is_cancelled())

    def test_bound_daemon_thread_receives_cooperative_cancel(self):
        ctx = taskctx.set(21)
        self.assertTrue(taskctx.cancel(21))
        done = []

        def worker():
            taskctx.bind_thread(21)
            try:
                with self.assertRaises(taskctx.ScriptCancelled):
                    taskctx.sleep(5)
                done.append(True)
            finally:
                taskctx.unbind_thread()

        t = threading.Thread(target=worker)
        t.start(); t.join(5)
        self.assertEqual([True], done)
        self.assertTrue(ctx.token.is_set())

    @unittest.skipUnless(taskctx.async_exc_available(), "ctypes PyThreadState_SetAsyncExc 不可用")
    def test_async_injection_interrupts_busy_loop(self):
        result = {}

        def worker():
            taskctx.set(31)
            try:
                while True:
                    pass
            except taskctx.ScriptCancelled:
                result["cancelled"] = True
            finally:
                taskctx.clear()

        t = threading.Thread(target=worker)
        t.start()
        time.sleep(0.15)
        self.assertTrue(taskctx.cancel(31))
        t.join(3)
        self.assertFalse(t.is_alive(), "异步异常注入必须打断死循环线程")
        self.assertTrue(result.get("cancelled"))

    def test_trace_fallback_cancels_when_async_injection_unavailable(self):
        stop = threading.Event()
        started = threading.Event()
        mod = types.ModuleType("pyext.cancelprobe")

        def main():
            started.set()
            while not stop.is_set():
                pass
            stop.set()

        mod.main = main
        sys.modules["pyext.cancelprobe"] = mod
        self.addCleanup(lambda: sys.modules.pop("pyext.cancelprobe", None))
        out = {}
        orig = taskctx.async_exc_available
        orig_inject = taskctx._inject_thread
        taskctx.async_exc_available = lambda: False
        taskctx._inject_thread = lambda tid: False
        try:
            def worker():
                out["res"] = runner.run_internal("cancelprobe", "{}", 41)
                out["ctx"] = taskctx.get()
            t = threading.Thread(target=worker)
            t.start()
            self.assertTrue(started.wait(3))
            self.assertTrue(taskctx.cancel(41))
            t.join(3)
            stop.set()
            self.assertFalse(t.is_alive(), "settrace 兜底必须打断忙等线程")
            self.assertEqual((False, taskctx.CANCELLED_MESSAGE), out.get("res"))
            self.assertIsNone(out.get("ctx"))
        finally:
            taskctx.async_exc_available = orig
            taskctx._inject_thread = orig_inject

    def test_single_task_cancel_does_not_touch_sibling(self):
        tmp = tempfile.mkdtemp(prefix="pyassist-cancel-pair-")
        cwd = os.getcwd()
        os.chdir(tmp)
        self.addCleanup(lambda: os.chdir(cwd))
        long_script = os.path.join(tmp, "long_one.py")
        short_script = os.path.join(tmp, "short_one.py")
        with open(long_script, "w", encoding="utf-8") as f:
            f.write("from pyext import taskctx\nfor _ in range(200):\n    taskctx.sleep(0.05)\n")
        with open(short_script, "w", encoding="utf-8") as f:
            f.write("from pyext import taskctx\nfor _ in range(4):\n    taskctx.sleep(0.02)\n")
        out = {}
        t1 = threading.Thread(target=lambda: out.setdefault("long", runner.run_script(long_script, "{}", 61)))
        t2 = threading.Thread(target=lambda: out.setdefault("short", runner.run_script(short_script, "{}", 62)))
        t1.start(); t2.start()
        time.sleep(0.15)
        self.assertTrue(taskctx.cancel(61))
        t1.join(3); t2.join(3)
        self.assertFalse(t1.is_alive())
        self.assertFalse(t2.is_alive())
        self.assertEqual((False, taskctx.CANCELLED_MESSAGE), out.get("long"))
        self.assertEqual((True, ""), out.get("short"), "取消单个任务不得连坐并发兄弟任务")

    def test_runner_maps_cancel_to_false_message_for_script_and_internal(self):
        tmp = tempfile.mkdtemp(prefix="pyassist-cancel-")
        cwd = os.getcwd()
        os.chdir(tmp)
        self.addCleanup(lambda: os.chdir(cwd))
        script = os.path.join(tmp, "cancel_me.py")
        with open(script, "w", encoding="utf-8") as f:
            f.write("from pyext import taskctx\ntaskctx.sleep(10)\n")

        started = threading.Event()
        out = {}

        def run_script():
            out["res"] = runner.run_script(script, "{}", 51)
            out["ctx"] = taskctx.get()

        t = threading.Thread(target=run_script)
        t.start()
        time.sleep(0.2)
        self.assertTrue(taskctx.cancel(51))
        t.join(3)
        self.assertFalse(t.is_alive())
        self.assertEqual((False, taskctx.CANCELLED_MESSAGE), out.get("res"))
        self.assertIsNone(out.get("ctx"))

        mod = types.ModuleType("pyext.cancelinternal")

        def main():
            started.set()
            taskctx.sleep(10)

        mod.main = main
        sys.modules["pyext.cancelinternal"] = mod
        self.addCleanup(lambda: sys.modules.pop("pyext.cancelinternal", None))
        out2 = {}

        def run_internal():
            out2["res"] = runner.run_internal("cancelinternal", "{}", 52)

        t2 = threading.Thread(target=run_internal)
        t2.start()
        self.assertTrue(started.wait(3))
        self.assertTrue(taskctx.cancel(52))
        t2.join(3)
        self.assertEqual((False, taskctx.CANCELLED_MESSAGE), out2.get("res"))


class TestCancelContractVectorAndSource(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)
        cls.bus = _read(os.path.join(JAVA, "engine", "ExecutionBus.kt"))
        cls.svc = _read(os.path.join(JAVA, "engine", "PythonService.kt"))
        cls.executor = _read(os.path.join(JAVA, "engine", "PythonExecutor.kt"))
        cls.policy = _read(os.path.join(JAVA, "engine", "ExecutionCancelPolicy.kt"))
        cls.ops = _read(os.path.join(JAVA, "engine", "ExecutionOpsService.kt"))
        cls.taskctx_py = _read(os.path.join(PY_SRC, "pyext", "taskctx.py"))
        cls.runner_py = _read(os.path.join(PY_SRC, "runner.py"))
        cls.pybus_py = _read(os.path.join(PY_SRC, "pybus.py"))
        cls.workflow_py = _read(os.path.join(PY_SRC, "workflow_runner.py"))
        cls.agent_py = _read(os.path.join(PY_SRC, "pyext", "agent.py"))
        cls.assistant_py = _read(os.path.join(PY_SRC, "pyext", "assistant.py"))

    def test_vector_protocol_matches_python_and_kotlin_constants(self):
        p = self.vec["protocol"]
        self.assertEqual(taskctx.CANCELLED_MESSAGE, p["cancelled_error"])
        self.assertEqual(p["cancelled_error"], "任务已取消")
        self.assertEqual(p["cancel_message_id"], 15)
        self.assertEqual(p["forced_stop_message_id"], 2)
        self.assertGreater(p["grace_ms"], 0)
        self.assertIn("MSG_CANCEL_EXECUTION = %d" % p["cancel_message_id"], self.bus)
        self.assertIn("MSG_STOP = %d" % p["forced_stop_message_id"], self.bus)
        self.assertIn('KEY_CANCEL_REASON = "%s"' % p["cancel_reason_key"], self.bus)
        self.assertIn("GRACE_MS = %sL" % format(p["grace_ms"], "_"), self.policy)
        self.assertIn('CANCELLED_ERROR = "%s"' % p["cancelled_error"], self.policy)
        for reason in p["reasons"].values():
            self.assertIn('"%s"' % reason, self.policy)

    def test_status_normalization_vector_matches_policy_source(self):
        cases = self.vec["status_normalization"]
        names = {c["name"] for c in cases}
        self.assertIn("manual_stop_maps_canceled_to_KILLED", names)
        self.assertIn("timeout_maps_canceled_to_TIMEOUT", names)
        self.assertIn("manual_stop_wins_race_over_timeout", names)
        self.assertIn("normalizeTerminalStatus", self.policy)
        self.assertIn("STATUS_CANCELED", self.policy)
        self.assertIn("manualStop -> LogRepository.STATUS_KILLED", self.policy)
        self.assertIn("timedOut -> LogRepository.STATUS_TIMEOUT", self.policy)

    def test_kotlin_cancel_protocol_wiring(self):
        self.assertIn("requestTaskCancel(logId, ExecutionCancelPolicy.REASON_TIMEOUT)", self.bus)
        self.assertIn("requestTaskCancel(logId, ExecutionCancelPolicy.REASON_USER)", self.bus)
        self.assertIn("requestTaskCancel(it, ExecutionCancelPolicy.REASON_STOP_ALL)", self.bus)
        self.assertIn("sendCancel(logId, reason)", self.bus)
        self.assertIn("normalizeTerminalStatus(rawStatus, manual, timedOut)", self.bus)
        self.assertIn("logId !in runningLogs", self.bus)
        # 正常路径不得发 MSG_STOP：唯一调用点是宽限期兜底与显式 sendStop 定义/常量
        normal_path = self.bus.split("private fun requestTaskCancel", 1)[0]
        self.assertNotIn("sendStop()", normal_path, "超时/手动停止正常路径禁止杀进程")
        self.assertEqual(1, len([m for m in __import__("re").findall(r"sendStop\(\)", self.bus)]) - 1,
                         "sendStop 只允许宽限期兜底单点调用")
        self.assertIn("MSG_CANCEL_EXECUTION ->", self.svc)
        self.assertIn("forceStopProcess(", self.svc)
        self.assertEqual(1, self.svc.count("Process.killProcess("), "唯一强杀出口")
        self.assertIn("handleStopAll", self.svc)
        self.assertIn("cancelAllActive(ExecutionCancelPolicy.REASON_STOP_ALL)", self.svc)
        self.assertIn("pyext.taskctx", self.executor)
        self.assertIn("callAttr(\"cancel\", logId)", self.executor)
        self.assertIn("STATUS_CANCELED", self.executor)
        self.assertIn("ExecutionCancelPolicy.CANCELLED_ERROR", self.executor)
        self.assertIn("alreadyStopped", self.ops)

    def test_python_runner_and_taskctx_contract(self):
        self.assertIn("class ScriptCancelled(BaseException)", self.taskctx_py)
        self.assertIn("PyThreadState_SetAsyncExc", self.taskctx_py)
        self.assertIn("def cancel_trace", self.taskctx_py)
        self.assertIn("def cancel(log_id)", self.taskctx_py)
        self.assertIn("return False, taskctx.CANCELLED_MESSAGE", self.runner_py)
        self.assertIn("taskctx.ScriptCancelled", self.runner_py)
        self.assertNotIn("PYASSIST_OUTBOX", self.runner_py)
        self.assertNotIn("set_bridge", self.runner_py)

    def test_cooperative_cancel_wired_in_busy_loops(self):
        for name, src in (
            ("pybus", self.pybus_py),
            ("workflow_runner", self.workflow_py),
            ("agent", self.agent_py),
            ("assistant", self.assistant_py),
        ):
            self.assertIn("taskctx", src, name + " 未接任务取消")
        self.assertIn("taskctx.check_cancel()", self.pybus_py)
        self.assertIn("taskctx.sleep(", self.pybus_py)
        self.assertIn("taskctx.check_cancel()", self.workflow_py)
        self.assertIn("taskctx.check_cancel()", self.agent_py)
        self.assertIn("taskctx.sleep(delay)", self.agent_py)
        self.assertIn("except taskctx.ScriptCancelled:", self.assistant_py)


if __name__ == "__main__":
    unittest.main()
