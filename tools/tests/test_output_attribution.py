# test_output_attribution.py —— internal: 通道输出归属（评审 A1：单槽 → 按任务上下文）。
# 向量：tools/tests/vectors/output_attribution.json（Kotlin 侧 OutputAttributionTest 同文件驱动
# TaskAttribution 路由断言；本文件校验 Python 侧任务上下文传播 + __PA__ log 字段发射形状 +
# Kotlin 源码对拍防漂移）。
import io
import json
import os
import sys
import tempfile
import threading
import types
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyext  # noqa: E402
import runner  # noqa: E402
from pyext import agent, assistant, taskctx  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "output_attribution.json")
EXECUTOR = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "engine", "PythonExecutor.kt")
DISPATCHER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                          "trigger", "voice", "VoiceCommandDispatcher.kt")


class _FakeAttrBridge:
    """模拟 Kotlin TaskAttribution：记录 bind/unbind 调用。"""

    def __init__(self):
        self.calls = []

    def bindThread(self, logId):
        self.calls.append(("bind", int(logId)))

    def unbindThread(self):
        self.calls.append(("unbind",))


def _emit_capture(fn, *args, **kwargs):
    """捕获单行 __PA__ 事件并还原 JSON（发射端语义形状）。"""
    buf = io.StringIO()
    with redirect_stdout(buf):
        fn(*args, **kwargs)
    out = buf.getvalue().strip()
    assert out.startswith("__PA__"), out
    return json.loads(out[len("__PA__"):])


class TestTaskCtx(unittest.TestCase):
    """taskctx 任务上下文语义：TLS 登记/读取/清除 + 守护线程 bind/unbind（桥记录对称）。"""

    def tearDown(self):
        taskctx.set_bridge(None)
        taskctx.clear()

    def test_set_get_clear(self):
        self.assertIsNone(taskctx.get())
        taskctx.set(101)
        self.assertEqual(101, taskctx.get())
        taskctx.clear()
        self.assertIsNone(taskctx.get())

    def test_tls_isolated_between_threads(self):
        taskctx.set(101)
        seen = []

        def _probe():
            seen.append(taskctx.get())  # 新线程 TLS 为空：不泄漏父线程上下文

        t = threading.Thread(target=_probe)
        t.start(); t.join()
        self.assertEqual([None], seen)
        self.assertEqual(101, taskctx.get())

    def test_bind_thread_registers_with_kotlin_bridge(self):
        bridge = _FakeAttrBridge()
        taskctx.set_bridge(bridge)
        seen = []

        def _probe():
            taskctx.bind_thread(202)
            seen.append(taskctx.get())
            taskctx.unbind_thread()
            seen.append(taskctx.get())

        t = threading.Thread(target=_probe)
        t.start(); t.join()
        self.assertEqual([202, None], seen)
        self.assertEqual([("bind", 202), ("unbind",)], bridge.calls)

    def test_bind_without_bridge_only_sets_tls(self):
        taskctx.set(303)
        taskctx.bind_thread()  # 无桥：不报错，缺省取已 set 值
        self.assertEqual(303, taskctx.get())
        taskctx.unbind_thread()
        self.assertIsNone(taskctx.get())

    def test_bind_none_is_noop_registration(self):
        bridge = _FakeAttrBridge()
        taskctx.set_bridge(bridge)
        taskctx.bind_thread(None)  # 无上下文：不向 Kotlin 注册
        self.assertEqual([], bridge.calls)
        taskctx.unbind_thread()
        self.assertEqual([], bridge.calls)


class TestRunnerInternalBinding(unittest.TestCase):
    """runner.run_internal 入口登记任务上下文（执行线程 TLS），finally 清除。"""

    def setUp(self):
        self._cwd = os.getcwd()
        self._tmp = tempfile.mkdtemp(prefix="pyassist-attrib-")
        os.chdir(self._tmp)  # run_internal 会 makedirs artifacts/outbox/<logId>，隔离到临时目录
        self._env = os.environ.get("PYASSIST_OUTBOX")

    def tearDown(self):
        os.chdir(self._cwd)
        if self._env is None:
            os.environ.pop("PYASSIST_OUTBOX", None)
        else:
            os.environ["PYASSIST_OUTBOX"] = self._env
        sys.modules.pop("pyext.attribprobe", None)
        taskctx.clear()

    def test_run_internal_sets_and_clears_taskctx(self):
        captured = {}
        mod = types.ModuleType("pyext.attribprobe")

        def main():
            captured["log_id"] = taskctx.get()  # internal 模块 main 在执行线程读到本任务 logId

        mod.main = main
        sys.modules["pyext.attribprobe"] = mod
        ok, err = runner.run_internal("attribprobe", "{}", 777)
        self.assertTrue(ok, err)
        self.assertEqual(777, captured["log_id"])
        self.assertIsNone(taskctx.get(), "run_internal 结束必须清除任务上下文（线程池复用防串台）")

    def test_run_internal_clears_taskctx_on_exception(self):
        mod = types.ModuleType("pyext.attribprobe")

        def main():
            raise RuntimeError("炸")

        mod.main = main
        sys.modules["pyext.attribprobe"] = mod
        ok, err = runner.run_internal("attribprobe", "{}", 778)
        self.assertFalse(ok)
        self.assertIn("炸", err)
        self.assertIsNone(taskctx.get(), "异常路径也必须清除任务上下文")


class TestAgentThreadPropagation(unittest.TestCase):
    """assistant._run_agent_maybe_bg：agent-task 守护线程透传任务上下文（A1 核心）。"""

    def setUp(self):
        self.bridge = _FakeAttrBridge()
        taskctx.set_bridge(self.bridge)
        self._real_agent = sys.modules.get("pyext.agent")
        self._real_attr = getattr(pyext, "agent", None)

    def tearDown(self):
        taskctx.set_bridge(None)
        taskctx.clear()
        if self._real_agent is not None:
            sys.modules["pyext.agent"] = self._real_agent
        else:
            sys.modules.pop("pyext.agent", None)
        if self._real_attr is not None:
            pyext.agent = self._real_attr

    def _install_fake_agent(self, seen):
        mod = types.ModuleType("pyext.agent")

        def run(task, **kw):
            seen.append(taskctx.get())  # agent 工作线程内读到透传的任务 logId
            return "完成"

        mod.run = run
        sys.modules["pyext.agent"] = mod
        pyext.agent = mod

    def test_agent_worker_thread_inherits_task_log_id(self):
        seen = []
        self._install_fake_agent(seen)
        taskctx.set(555)  # 模拟 runner.run_internal 在执行线程登记
        done, final = assistant._run_agent_maybe_bg("查一下", {"silent": True}, [], [])
        self.assertTrue(done)
        self.assertEqual("完成", final)
        self.assertEqual([555], seen, "agent-task 守护线程必须继承本任务 logId")
        # 守护线程出口对称注销（线程表不泄漏）
        self.assertEqual([("bind", 555), ("unbind",)], self.bridge.calls)
        self.assertEqual(555, taskctx.get(), "守护线程的 unbind 不得污染调用方线程上下文")

    def test_no_context_agent_thread_unbound(self):
        seen = []
        self._install_fake_agent(seen)
        taskctx.clear()
        assistant._run_agent_maybe_bg("查一下", {"silent": True}, [], [])
        self.assertEqual([None], seen, "无任务上下文时守护线程不伪造归属")
        self.assertEqual([], self.bridge.calls, "无 logId 时不向 Kotlin 注册")


class TestEmitLogField(unittest.TestCase):
    """__PA__ 事件 log 归属字段：任务上下文中附带，无上下文不附（旧形状不变）。"""

    def tearDown(self):
        taskctx.clear()

    def test_assistant_emit_attaches_log_in_context(self):
        taskctx.set(42)
        ev = _emit_capture(assistant._emit, "say", content="答复")
        self.assertEqual(42, ev.get("log"))
        self.assertEqual("say", ev["type"])

    def test_assistant_emit_without_context_keeps_legacy_shape(self):
        taskctx.clear()
        ev = _emit_capture(assistant._emit, "say", content="答复")
        self.assertNotIn("log", ev)

    def test_agent_emit_ui_attaches_log_in_context(self):
        taskctx.set(43)
        ev = _emit_capture(agent._emit_ui, "step", kind="thought", text="想")
        self.assertEqual(43, ev.get("log"))
        self.assertEqual("thought", ev["kind"])

    def test_agent_emit_ui_without_context_keeps_legacy_shape(self):
        taskctx.clear()
        ev = _emit_capture(agent._emit_ui, "step", kind="thought", text="想")
        self.assertNotIn("log", ev)


class TestDelegatePropagation(unittest.TestCase):
    """agent._ti_delegate：子代理线程（agent-delegate）继承父任务归属 + delegate 标记。"""

    def tearDown(self):
        taskctx.clear()
        agent.run = self._real_run

    def setUp(self):
        self._real_run = agent.run

    def test_delegate_thread_inherits_parent_log_id(self):
        seen = []

        def fake_run(task, **kw):
            seen.append(taskctx.get())
            agent._emit_ui("step", kind="thought", text="子代理思考")  # 子代理线程内发事件
            return "结论"

        agent.run = fake_run
        taskctx.set(888)  # 父任务上下文（模拟 agent-task 线程已 bind）
        buf = io.StringIO()
        with redirect_stdout(buf):
            out = agent._ti_delegate({"task": "查一下", "mode": "readonly"})
        self.assertTrue(out.get("ok"), out)
        self.assertEqual([888], seen, "子代理线程必须继承父任务 logId")
        child_events = [json.loads(line[len("__PA__"):])
                        for line in buf.getvalue().splitlines() if line.startswith("__PA__")]
        thought = [e for e in child_events if e.get("kind") == "thought"]
        self.assertTrue(thought, "子代理事件应发出")
        for e in thought:
            self.assertEqual(888, e.get("log"), "子代理事件带父任务归属")
            self.assertTrue(e.get("delegate"), "子代理事件带 delegate 来源标记")


class TestKotlinSourceDriftGuard(unittest.TestCase):
    """Kotlin 侧源码对拍（host 跑不了 Android，按 test_line_protocol 先例断言源码）。"""

    @classmethod
    def setUpClass(cls):
        with open(EXECUTOR, encoding="utf-8") as f:
            cls.executor_src = f.read()
        with open(DISPATCHER, encoding="utf-8") as f:
            cls.dispatcher_src = f.read()

    def test_executor_single_slot_removed(self):
        self.assertNotIn("activeInternalLogId", self.executor_src,
                         "全局单槽必须移除（并发 internal: 互相击穿的根因）")
        self.assertIn("TaskAttribution", self.executor_src)
        self.assertIn('pyext.taskctx', self.executor_src)
        self.assertIn("taskAttribution.currentThreadLogId()", self.executor_src)

    def test_dispatcher_event_guard_wired(self):
        self.assertIn("eventMatchesLog", self.dispatcher_src,
                      "消费端必须接 __PA__ log 字段归属守卫（二道防线）")


class TestVectorWellFormed(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)

    def test_vector_shape(self):
        self.assertGreaterEqual(len(self.vec["resolve"]), 3)
        self.assertGreaterEqual(len(self.vec["event_guard"]), 4)
        self.assertGreaterEqual(len(self.vec["propagation_rules"]), 4)
        for c in self.vec["resolve"]:
            self.assertIn("name", c)
            self.assertIn("expect", c)
        for c in self.vec["event_guard"]:
            self.assertIn("event", c)
            self.assertIn("expect_accept", c)

    def test_no_log_sentinel_consistent(self):
        # 向量里 unattributed 的 expect=-1 与 Kotlin PythonExecutor.NO_LOG 语义一致（源码对拍）
        with open(EXECUTOR, encoding="utf-8") as f:
            src = f.read()
        self.assertIn("const val NO_LOG = -1L", src)
        dropped = [c for c in self.vec["resolve"] if c["expect"] == -1]
        self.assertTrue(dropped, "向量必须覆盖无归属丢弃用例")


if __name__ == "__main__":
    unittest.main()
