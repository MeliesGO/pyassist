# test_task_context_isolation.py —— Phase 1.1 任务上下文隔离（并发任务 outbox/extras/输出捕获不串台）。
import io
import json
import os
import sys
import tempfile
import threading
import types
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
sys.path.insert(0, os.path.abspath(os.path.join(ROOT, "app", "src", "main", "python")))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import bootstrap  # noqa: E402
import runner  # noqa: E402
from pyassist import _bridge  # noqa: E402
from pyext import taskctx  # noqa: E402


class _FakeCb:
    def __init__(self):
        self.chunks = []

    def onOutput(self, tag, text):
        self.chunks.append((tag, text))


class TestTaskContextIsolation(unittest.TestCase):
    def setUp(self):
        self._cwd = os.getcwd()
        self.tmp = tempfile.mkdtemp(prefix="pyassist-ctx-")
        os.chdir(self.tmp)
        self._env_outbox = os.environ.pop("PYASSIST_OUTBOX", None)
        self._mods = []

    def tearDown(self):
        os.chdir(self._cwd)
        if self._env_outbox is not None:
            os.environ["PYASSIST_OUTBOX"] = self._env_outbox
        for name in self._mods:
            sys.modules.pop(name, None)
        taskctx.clear()
        _bridge.set_extras({})
        _bridge.set_outbox(None)

    def _install(self, name, fn):
        full = "pyext." + name
        mod = types.ModuleType(full)
        mod.main = fn
        sys.modules[full] = mod
        self._mods.append(full)

    def test_parallel_tasks_have_isolated_context_outbox_and_extras(self):
        observed = {}
        ready = threading.Barrier(2)

        def make_main(key, log_id):
            def main():
                ready.wait(3)
                ctx = taskctx.current()
                observed[key] = {
                    "log_id": taskctx.get(),
                    "outbox": ctx.outbox if ctx else None,
                    "extras": dict(ctx.extras) if ctx else None,
                    "bridge_outbox": _bridge.get_outbox(),
                    "bridge_extras": dict(_bridge.extras()),
                }
            return main

        self._install("ctxprobe_a", make_main("a", 101))
        self._install("ctxprobe_b", make_main("b", 202))
        results = {}

        def run(key, log_id, extras):
            results[key] = runner.run_internal(
                "ctxprobe_" + key, json.dumps(extras), log_id
            )

        t1 = threading.Thread(target=run, args=("a", 101, {"k": "a"}))
        t2 = threading.Thread(target=run, args=("b", 202, {"k": "b"}))
        t1.start(); t2.start(); t1.join(5); t2.join(5)
        self.assertEqual((True, ""), results["a"])
        self.assertEqual((True, ""), results["b"])
        self.assertEqual(101, observed["a"]["log_id"])
        self.assertEqual(202, observed["b"]["log_id"])
        self.assertTrue(observed["a"]["outbox"].endswith(os.path.join("artifacts", "outbox", "101")))
        self.assertTrue(observed["b"]["outbox"].endswith(os.path.join("artifacts", "outbox", "202")))
        self.assertEqual(observed["a"]["outbox"], observed["a"]["bridge_outbox"])
        self.assertEqual(observed["b"]["outbox"], observed["b"]["bridge_outbox"])
        self.assertEqual({"k": "a"}, observed["a"]["extras"])
        self.assertEqual({"k": "b"}, observed["b"]["extras"])
        self.assertEqual({"k": "a"}, observed["a"]["bridge_extras"])
        self.assertEqual({"k": "b"}, observed["b"]["bridge_extras"])
        self.assertTrue(os.path.isdir(observed["a"]["outbox"]))
        self.assertTrue(os.path.isdir(observed["b"]["outbox"]))
        self.assertIsNone(os.environ.get("PYASSIST_OUTBOX"), "runner 不得再写进程级 PYASSIST_OUTBOX")

    def test_runner_does_not_mutate_existing_outbox_env(self):
        os.environ["PYASSIST_OUTBOX"] = "/legacy/value"
        self._install("ctxprobe_env", lambda: None)
        ok, err = runner.run_internal("ctxprobe_env", "{}", 303)
        self.assertEqual((True, ""), (ok, err))
        self.assertEqual("/legacy/value", os.environ.get("PYASSIST_OUTBOX"))

    def test_run_script_establishes_context_and_clears(self):
        seen = {}
        script = os.path.join(self.tmp, "probe.py")
        with open(script, "w", encoding="utf-8") as f:
            f.write(
                "from pyext import taskctx\n"
                "from pyassist import _bridge\n"
                "ctx = taskctx.current()\n"
                "assert taskctx.get() == 404, taskctx.get()\n"
                "assert ctx.extras.get('x') == 'y', ctx.extras\n"
                "assert _bridge.get_outbox() == ctx.outbox\n"
            )
        ok, err = runner.run_script(script, json.dumps({"x": "y"}), 404)
        self.assertEqual((True, ""), (ok, err))
        self.assertIsNone(taskctx.get())
        self.assertTrue(os.path.isdir(os.path.join(self.tmp, "artifacts", "outbox", "404")))

    def test_bind_thread_shares_context_and_registry_untouched_by_unbind(self):
        taskctx.set(505, extras={"a": "1"})
        parent = taskctx.current()
        seen = {}

        def worker():
            taskctx.bind_thread(505)
            child = taskctx.current()
            seen["same"] = child is parent
            seen["extras"] = dict(child.extras)
            taskctx.unbind_thread()
            seen["after"] = taskctx.get()

        t = threading.Thread(target=worker)
        t.start(); t.join(5)
        self.assertTrue(seen["same"])
        self.assertEqual({"a": "1"}, seen["extras"])
        self.assertIsNone(seen["after"])
        self.assertEqual(505, taskctx.get(), "unbind 不得清父任务上下文")
        self.assertIs(taskctx.current(), parent)
        self.assertIsNotNone(taskctx._tasks.get(505))


class TestStdoutCaptureIsolation(unittest.TestCase):
    def test_kotlin_stream_capture_is_thread_local(self):
        cb = _FakeCb()
        stream = bootstrap._KotlinStream(cb, "OUT")
        bufs = {}
        ready = threading.Barrier(2)

        def worker(key):
            buf = io.StringIO()
            with stream.capture(buf):
                stream.write("start-" + key)
                ready.wait(3)
                stream.write("-end-" + key)
            bufs[key] = buf.getvalue()

        t1 = threading.Thread(target=worker, args=("a",))
        t2 = threading.Thread(target=worker, args=("b",))
        t1.start(); t2.start(); t1.join(5); t2.join(5)
        self.assertEqual("start-a-end-a", bufs["a"])
        self.assertEqual("start-b-end-b", bufs["b"])
        self.assertEqual([], cb.chunks, "capture 期间不得回写 Kotlin 回调")

    def test_capture_output_routes_both_streams_without_global_swap(self):
        cb_out, cb_err = _FakeCb(), _FakeCb()
        old_out, old_err = sys.stdout, sys.stderr
        sys.stdout = bootstrap._KotlinStream(cb_out, "OUT")
        sys.stderr = bootstrap._KotlinStream(cb_err, "ERR")
        try:
            buf = io.StringIO()
            orig_stdout = sys.stdout
            with bootstrap.capture_output(buf):
                print("hello")
                sys.stderr.write("oops")
                self.assertIs(orig_stdout, sys.stdout, "不得替换全局 sys.stdout")
            self.assertIn("hello", buf.getvalue())
            self.assertIn("oops", buf.getvalue())
            self.assertEqual([], cb_out.chunks)
            self.assertEqual([], cb_err.chunks)
        finally:
            sys.stdout, sys.stderr = old_out, old_err

    def test_pip_manager_uses_capture_output_not_global_swap(self):
        path = os.path.join(ROOT, "app", "src", "main", "python", "pip_manager.py")
        with open(path, encoding="utf-8") as f:
            src = f.read()
        self.assertIn("capture_output", src)
        self.assertNotIn("old_stdout", src)
        self.assertNotIn("sys.stdout = buf", src)


if __name__ == "__main__":
    unittest.main()
