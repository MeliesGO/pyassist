# test_upy_supervisor.py —— upy supervisor（assets/upy/upy_supervisor.py）host 直测：
# 定义解析/指数退避/日志轮转纯逻辑 + Supervisor 真进程生命周期（host bash 直跑服务命令，
# UPY_SVC_DIR 落临时目录）+ worker 真进程集成（svc_* 经 /call 协议面端到端）。
import importlib.util
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.request

ASSETS_UPY = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "assets", "upy")
SUPERVISOR_SCRIPT = os.path.join(ASSETS_UPY, "upy_supervisor.py")
WORKER_SCRIPT = os.path.join(ASSETS_UPY, "upy_worker.py")

_spec = importlib.util.spec_from_file_location("upy_supervisor", SUPERVISOR_SCRIPT)
sup = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(sup)


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def _wait_state(supervisor, name, states, timeout=10.0):
    """轮询 svc_status 直到 state 命中集合（测试同步用）。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        st = supervisor.svc_status(name)
        if st["state"] in states:
            return st
        time.sleep(0.05)
    return supervisor.svc_status(name)


class TestParseServiceDef(unittest.TestCase):
    """parse_service_def：缺省归一化 + 各非法字段报错。"""

    def test_minimal_defaults(self):
        d = sup.parse_service_def({"name": "demo", "cmd": "sleep 1"})
        self.assertEqual("demo", d["name"])
        self.assertEqual("/root/shared", d["workdir"])
        self.assertEqual({}, d["env"])
        self.assertFalse(d["autostart"])
        self.assertEqual("on-failure", d["restart"])
        self.assertEqual("127.0.0.1", d["host"])   # 安全默认：回环

    def test_full_fields(self):
        d = sup.parse_service_def({
            "name": "web_1", "cmd": "python3 -m http.server", "workdir": "/root",
            "env": {"A": "b"}, "autostart": True, "restart": "always", "host": "0.0.0.0"})
        self.assertEqual("0.0.0.0", d["host"])     # 显式对外放行
        self.assertEqual("always", d["restart"])
        self.assertTrue(d["autostart"])
        self.assertEqual({"A": "b"}, d["env"])

    def test_rejects(self):
        cases = [
            ({"cmd": "x"}, "name"),
            ({"name": "带中文", "cmd": "x"}, "name"),
            ({"name": "a" * 33, "cmd": "x"}, "name"),
            ({"name": "ok", "cmd": "  "}, "cmd"),
            ({"name": "ok", "cmd": "x", "workdir": "relative/dir"}, "workdir"),
            ({"name": "ok", "cmd": "x", "env": {"A": 1}}, "env"),
            ({"name": "ok", "cmd": "x", "restart": "sometimes"}, "restart"),
            ({"name": "ok", "cmd": "x", "host": "192.168.1.1"}, "host"),
        ]
        for obj, key in cases:
            with self.assertRaises(ValueError, msg=obj) as cm:
                sup.parse_service_def(obj)
            self.assertIn(key, str(cm.exception))
        with self.assertRaises(ValueError):
            sup.parse_service_def(["not", "a", "dict"])

    def test_backoff_contract(self):
        """指数退避序列（双端契约：Kotlin ServiceSupervisorCore.backoffDelayMs 同形）。"""
        self.assertEqual([1, 2, 4, 8, 16, 32, 60, 60],
                         [sup.backoff_delay(n) for n in range(1, 9)])
        self.assertFalse(sup.should_give_up(5))    # 第 5 次仍重起
        self.assertTrue(sup.should_give_up(6))     # 第 6 次（>5）进 failed


class TestLogRotation(unittest.TestCase):
    """LogWriter：1MB 轮转（只留一档 .1）+ tail_lines 尾行截取。"""

    def test_rotation_keeps_one_old_file(self):
        d = tempfile.mkdtemp(prefix="sup-log-")
        path = os.path.join(d, "svc.log")
        w = sup.LogWriter(path, max_bytes=100)
        w.write(b"a" * 60)
        w.write(b"b" * 60)          # 60+60>100 → 轮转
        w.write(b"c" * 10)
        w.close()
        self.assertTrue(os.path.isfile(path + ".1"))
        self.assertEqual(60, os.path.getsize(path + ".1"))   # 旧档 = 第一段
        self.assertEqual(70, os.path.getsize(path))          # 新档 = 后两段
        # 再次超限时旧档被覆盖（只留一档）；轮转发生在写前，旧档 = 前两段
        w = sup.LogWriter(path, max_bytes=100)
        w.write(b"d" * 40)          # 70+40>100 → 再轮转
        w.close()
        self.assertEqual(b"b" * 60 + b"c" * 10, open(path + ".1", "rb").read())
        self.assertEqual(b"d" * 40, open(path, "rb").read())

    def test_tail_lines(self):
        d = tempfile.mkdtemp(prefix="sup-tail-")
        path = os.path.join(d, "t.log")
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join("L%d" % i for i in range(500)))
        self.assertEqual(["L498", "L499"], sup.tail_lines(path, 2))
        self.assertEqual([], sup.tail_lines(os.path.join(d, "missing.log"), 5))


class TestSupervisorLifecycle(unittest.TestCase):
    """Supervisor 真进程生命周期：save/start/tail/stop/restart/remove + 崩溃退避 + failed + autostart。"""

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="sup-svc-")
        # 加速：退避毫秒级、稳定阈值拉大（不清连击）
        self._orig = (sup.BACKOFF_BASE_S, sup.BACKOFF_MAX_S, sup.STABLE_S)
        sup.BACKOFF_BASE_S, sup.BACKOFF_MAX_S, sup.STABLE_S = 0.05, 0.2, 3600.0
        self.sv = sup.Supervisor(self.dir, monitor_interval=0.05)

    def tearDown(self):
        self.sv.shutdown()
        sup.BACKOFF_BASE_S, sup.BACKOFF_MAX_S, sup.STABLE_S = self._orig

    def _save(self, name="demo", cmd="echo hello-svc; sleep 30", **kw):
        defn = {"name": name, "cmd": cmd, "workdir": "/"}
        defn.update(kw)
        return self.sv.svc_save(defn)

    def test_save_start_tail_stop_restart_remove(self):
        r = self._save()
        self.assertEqual({"saved": "demo", "autostart": False}, r)
        self.assertTrue(os.path.isfile(os.path.join(self.dir, "demo.json")))

        st = self.sv.svc_start("demo")
        self.assertEqual("running", st["state"])
        self.assertGreater(st["pid"], 0)

        st = _wait_state(self.sv, "demo", {"running"})
        deadline = time.time() + 5
        lines = []
        while time.time() < deadline:
            lines = self.sv.svc_tail_log("demo", 200)["lines"]
            if any("hello-svc" in l for l in lines):
                break
            time.sleep(0.1)
        self.assertTrue(any("hello-svc" in l for l in lines), lines)

        st = self.sv.svc_stop("demo")
        self.assertEqual("stopped", st["state"])

        st = self.sv.svc_restart("demo")
        self.assertEqual("running", st["state"])
        self.sv.svc_stop("demo")

        r = self.sv.svc_remove("demo")
        self.assertEqual({"removed": "demo"}, r)
        self.assertFalse(os.path.isfile(os.path.join(self.dir, "demo.json")))
        with self.assertRaises(KeyError):
            self.sv.svc_remove("demo")

    def test_start_unknown_and_bad_def(self):
        with self.assertRaises(KeyError):
            self.sv.svc_start("ghost")
        with self.assertRaises(ValueError):
            self._save(name="bad name")

    def test_crash_backoff_to_failed(self):
        """连崩：1..5 次退避重起，第 6 次进 failed；手动 start 复活。"""
        self._save(cmd="exit 1")
        self.sv.svc_start("demo")
        st = _wait_state(self.sv, "demo", {"failed"}, timeout=15)
        self.assertEqual("failed", st["state"])
        self.assertEqual(6, st["consecutive_restarts"])   # 第 6 次崩溃超限
        self.assertEqual(5, st["total_restarts"])         # 实际重拉 5 次
        self.assertEqual(1, st["last_exit_code"])
        # failed 态手动复活
        st = self.sv.svc_start("demo")
        self.assertEqual("running", st["state"])
        self.assertEqual(0, st["consecutive_restarts"])
        self.sv.svc_stop("demo")

    def test_stop_during_backoff_cancels_restart(self):
        """waiting（退避待重拉）态显式停止 → 取消定时重起，越过退避点也不复活。"""
        sup.BACKOFF_BASE_S = 2.0    # 拉长退避窗，确定性捕获 waiting 态
        self._save(cmd="exit 1")
        self.sv.svc_start("demo")
        st = _wait_state(self.sv, "demo", {"waiting", "failed"})
        self.assertEqual("waiting", st["state"])
        st = self.sv.svc_stop("demo")
        self.assertEqual("stopped", st["state"])
        time.sleep(0.3)
        self.assertEqual("stopped", self.sv.svc_status("demo")["state"])

    def test_restart_policy_no_and_clean_exit(self):
        """restart=no：崩了也不重起；on-failure + 退出码 0：正常退出不重起。"""
        self._save(name="p1", cmd="exit 1", restart="no")
        self.sv.svc_start("p1")
        self.assertEqual("stopped", _wait_state(self.sv, "p1", {"stopped"})["state"])

        self._save(name="p2", cmd="exit 0")   # 默认 on-failure
        self.sv.svc_start("p2")
        st = _wait_state(self.sv, "p2", {"stopped"})
        self.assertEqual("stopped", st["state"])
        self.assertEqual(0, st["last_exit_code"])
        self.assertEqual(0, st["total_restarts"])

    def test_restart_always_restarts_on_clean_exit(self):
        self._save(name="p3", cmd="exit 0", restart="always")
        self.sv.svc_start("p3")
        deadline = time.time() + 10
        while time.time() < deadline:
            st = self.sv.svc_status("p3")
            if st["total_restarts"] >= 1:
                break
            time.sleep(0.05)
        self.assertGreaterEqual(self.sv.svc_status("p3")["total_restarts"], 1)
        self.sv.svc_stop("p3")

    def test_autostart_and_def_error_visibility(self):
        """autostart=True 的服务随 start_autostart 拉起；坏 JSON 定义以 def_error 上浮。"""
        self._save(name="auto", autostart=True)
        with open(os.path.join(self.dir, "broken.json"), "w") as f:
            f.write("{not json")
        self.sv.start_autostart()
        st = _wait_state(self.sv, "auto", {"running"})
        self.assertEqual("running", st["state"])
        listing = self.sv.svc_list()["services"]
        by_name = {s["name"]: s for s in listing}
        self.assertIn("auto", by_name)
        self.assertEqual("def_error", by_name["broken"]["state"])
        self.assertTrue(by_name["broken"]["def_error"])
        self.sv.svc_stop("auto")

    def test_list_reflects_external_file_edits(self):
        """定义目录是真相源：外部手写 JSON 文件直接出现在 list（工作区可见=用户可改）。"""
        with open(os.path.join(self.dir, "ext.json"), "w", encoding="utf-8") as f:
            json.dump({"name": "ext", "cmd": "sleep 1", "host": "0.0.0.0"}, f)
        listing = {s["name"]: s for s in self.sv.svc_list()["services"]}
        self.assertEqual("stopped", listing["ext"]["state"])
        self.assertEqual("0.0.0.0", listing["ext"]["host"])


class TestBinsStaging(unittest.TestCase):
    """bins 登台：工作区(noexec)文件启动时拷进 rootfs 登台区，PATH 注入后可直接命令位调用；
    源缺失启动即报错（不进崩溃重拉循环）。模块级 SHARED_MOUNT/STAGE_ROOT 打补丁到临时目录（host 无 /root/shared）。"""

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="sup-bins-")
        self.shared = os.path.join(self.dir, "shared")
        self.stage = os.path.join(self.dir, "stage")
        os.makedirs(self.shared)
        self._orig = (sup.SHARED_MOUNT, sup.STAGE_ROOT)
        sup.SHARED_MOUNT, sup.STAGE_ROOT = self.shared, self.stage
        self.sv = sup.Supervisor(self.dir, monitor_interval=0.05)

    def tearDown(self):
        self.sv.shutdown()
        sup.SHARED_MOUNT, sup.STAGE_ROOT = self._orig

    def _write_bin(self, name="hello.sh", body="#!/bin/sh\necho staged-ok\n"):
        src = os.path.join(self.shared, name)
        with open(src, "w", encoding="utf-8") as f:
            f.write(body)
        return src

    def test_stage_run_and_content_hash_recopy(self):
        src = self._write_bin()
        self.sv.svc_save({"name": "demo", "cmd": "hello.sh", "workdir": "/", "bins": [src]})
        self.sv.svc_start("demo")
        st = _wait_state(self.sv, "demo", {sup.STATE_STOPPED, sup.STATE_RUNNING}, 5)
        staged = os.path.join(self.stage, "demo", "hello.sh")
        self.assertTrue(os.path.isfile(staged), "登台文件应存在")
        self.assertTrue(os.access(staged, os.X_OK), "登台文件应可执行")
        deadline = time.time() + 5
        lines = []
        while time.time() < deadline:
            lines = self.sv.svc_tail_log("demo", 50)["lines"]
            if any("staged-ok" in l for l in lines):
                break
            time.sleep(0.1)
        self.assertTrue(any("staged-ok" in l for l in lines), lines)
        # 内容变更 → 重启重拷（hash 对拍触发）：改成不同内容再重启
        self.sv.svc_stop("demo")
        src2 = self._write_bin(body="#!/bin/sh\necho staged-v2\n")
        self.sv.svc_restart("demo")
        deadline = time.time() + 5
        lines = []
        while time.time() < deadline:
            lines = self.sv.svc_tail_log("demo", 50)["lines"]
            if any("staged-v2" in l for l in lines):
                break
            time.sleep(0.1)
        self.assertTrue(any("staged-v2" in l for l in lines), lines)
        self.sv.svc_stop("demo")

    def test_missing_bin_source_fails_start_fast(self):
        src = os.path.join(self.shared, "ghost.sh")   # 不落盘
        self.sv.svc_save({"name": "ghost", "cmd": "ghost.sh", "workdir": "/",
                          "bins": [src]})
        with self.assertRaises(ValueError) as ctx:
            self.sv.svc_start("ghost")
        self.assertIn("登台失败", str(ctx.exception))
        # 不进重拉循环：状态不是 waiting/running
        st = self.sv.svc_status("ghost")
        self.assertNotIn(st["state"], ("waiting", "running"))


class TestWorkerSupervisorIntegration(unittest.TestCase):
    """worker 真进程集成：/call func=svc_* 端到端（UPY_SVC_DIR 落临时目录）。"""

    @classmethod
    def setUpClass(cls):
        cls.port = _free_port()
        cls.svc_dir = tempfile.mkdtemp(prefix="upy-svc-")
        env = dict(os.environ,
                   UPY_PORT=str(cls.port),
                   UPY_MODEL_DIR=tempfile.mkdtemp(prefix="upy-model-"),
                   UPY_SVC_DIR=cls.svc_dir)
        cls.proc = subprocess.Popen(
            [sys.executable, WORKER_SCRIPT],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
        cls.base = "http://127.0.0.1:%d" % cls.port
        deadline = time.time() + 10
        while time.time() < deadline:
            try:
                urllib.request.urlopen(cls.base + "/health", timeout=1)
                break
            except Exception:
                time.sleep(0.2)
        else:
            raise RuntimeError("worker 未就绪")

    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate()
        cls.proc.wait(timeout=5)

    def _call(self, func, **params):
        body = json.dumps({"id": 1, "func": func, "params": params}).encode()
        req = urllib.request.Request(self.base + "/call", data=body, method="POST")
        with urllib.request.urlopen(req, timeout=10) as r:
            return json.loads(r.read().decode())

    def test_health_reports_supervisor(self):
        with urllib.request.urlopen(self.base + "/health", timeout=5) as r:
            h = json.loads(r.read().decode())
        self.assertTrue(h["supervisor"])
        self.assertEqual("1.1", h["version"])

    def test_svc_roundtrip_over_wire(self):
        r = self._call("svc_list")
        self.assertTrue(r["ok"])
        self.assertEqual([], r["result"]["services"])

        r = self._call("svc_save", definition={"name": "wire", "cmd": "echo wire-ok; sleep 20",
                                               "workdir": "/"})
        self.assertTrue(r["ok"], r)
        r = self._call("svc_start", name="wire")
        self.assertTrue(r["ok"], r)
        self.assertEqual("running", r["result"]["state"])

        r = self._call("svc_tail_log", name="wire", lines=50)
        self.assertTrue(r["ok"])
        deadline = time.time() + 5    # 日志泵异步落盘，轮询等 echo 出现
        while time.time() < deadline:
            if any("wire-ok" in l for l in r["result"]["lines"]):
                break
            time.sleep(0.1)
            r = self._call("svc_tail_log", name="wire", lines=50)
        self.assertTrue(any("wire-ok" in l for l in r["result"]["lines"]), r["result"]["lines"])

        r = self._call("svc_stop", name="wire")
        self.assertEqual("stopped", r["result"]["state"])
        r = self._call("svc_remove", name="wire")
        self.assertTrue(r["ok"])
        r = self._call("svc_status", name="wire")
        self.assertFalse(r["ok"])
        self.assertIn("未知服务", r["error"])

    def test_svc_save_invalid_over_wire(self):
        r = self._call("svc_save", definition={"name": "坏", "cmd": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("name", r["error"])


if __name__ == "__main__":
    unittest.main()
