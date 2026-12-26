# test_upy.py —— pyext/upy 客户端协议用例 + worker 本体（assets/upy/upy_worker.py）真进程协议用例。
# 客户端：桩 _bridge.ubuntu（ensureWorker）+ 本地 http 桩 server 回放 /call 协议；
# worker：UPY_PORT 环境变量覆盖端口，host python3 直起真实 worker 子进程（stub onnx：
# host 无 onnxruntime/模型——embed 只测协议面与批量上限护栏，不跑真模型）。
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import upy  # noqa: E402

WORKER_SCRIPT = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "assets", "upy", "upy_worker.py")


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class _StubHandler(BaseHTTPRequestHandler):
    """模拟 worker /call：code=表达式回显 eval、func=echo 回放 params、func=bad 报错、health 200。"""

    def log_message(self, *a):
        pass

    def _send(self, obj, code=200):
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/health":
            self._send({"ok": True, "version": "stub", "modules": []})
        else:
            self._send({"ok": False}, 404)

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(n).decode())
        rid = body.get("id")
        if "code" in body:
            self._send({"id": rid, "ok": True, "result": eval(body["code"], {"__builtins__": {}})})
        elif body.get("func") == "echo":
            self._send({"id": rid, "ok": True, "result": body.get("params")})
        else:
            self._send({"id": rid, "ok": False, "error": "KeyError: 未知函数"})


class TestUpyClient(unittest.TestCase):
    """pyext.upy.call/call_func/worker_status 契约：桩 _bridge.ubuntu + 本地 http 桩。"""

    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), _StubHandler)
        cls.port = cls.server.server_address[1]
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()

    def setUp(self):
        from pyassist import _bridge
        self._b = _bridge
        self._old = _bridge._bridge
        outer = self
        outer.ensure_calls = 0

        class FakeUbuntu:
            ok = True

            def ensureWorker(self):
                outer.ensure_calls += 1
                return json.dumps({"ok": self.ok, "error": None if self.ok else "环境未装"})

            def workerStatus(self):
                return json.dumps({"env_ready": True, "healthy": True})

        self.fake = FakeUbuntu()
        _bridge.set_bridge(types.SimpleNamespace(ubuntu=self.fake))

    def tearDown(self):
        self._b.set_bridge(self._old)

    def test_call_eval_returns_result_body(self):
        r = upy.call("1 + 2", base=self.base)
        self.assertEqual({"id": r["id"], "ok": True, "result": 3}, r)
        self.assertEqual(1, self.ensure_calls)   # 每次调用先 ensureWorker

    def test_call_func_passes_params(self):
        r = upy.call_func("echo", base=self.base, texts=["甲", "乙"], n=2)
        self.assertTrue(r["ok"])
        self.assertEqual({"texts": ["甲", "乙"], "n": 2}, r["result"])

    def test_worker_error_propagates_not_raises(self):
        r = upy.call_func("nope", base=self.base)
        self.assertFalse(r["ok"])
        self.assertIn("未知函数", r["error"])

    def test_ids_increase(self):
        a = upy.call("1", base=self.base)
        b = upy.call("2", base=self.base)
        self.assertGreater(b["id"], a["id"])

    def test_ensure_failure_short_circuits(self):
        self.fake.ok = False
        r = upy.call("1+1", base=self.base)
        self.assertEqual({"ok": False, "error": "环境未装"}, r)

    def test_network_error_not_raises(self):
        r = upy.call("1+1", base="http://127.0.0.1:1")   # 连接拒绝
        self.assertFalse(r["ok"])
        self.assertTrue(r["error"])

    def test_worker_status_parses(self):
        self.assertEqual({"env_ready": True, "healthy": True}, upy.worker_status())
        self.fake.workerStatus = lambda: None
        self.assertIsNone(upy.worker_status())
        self.fake.workerStatus = lambda: "not-json"
        self.assertIsNone(upy.worker_status())


class TestUpyWorkerProtocol(unittest.TestCase):
    """真 worker 子进程协议（host python3 直起 assets 脚本；onnx 缺位只测协议与护栏）。"""

    @classmethod
    def setUpClass(cls):
        cls.port = _free_port()
        env = dict(os.environ, UPY_PORT=str(cls.port), UPY_MODEL_DIR=tempfile.mkdtemp(prefix="upy-model-"))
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

    def _call(self, payload):
        req = urllib.request.Request(self.base + "/call", data=json.dumps(payload).encode(), method="POST")
        with urllib.request.urlopen(req, timeout=10) as r:
            return json.loads(r.read().decode())

    def test_health_fields(self):
        with urllib.request.urlopen(self.base + "/health", timeout=5) as r:
            h = json.loads(r.read().decode())
        self.assertTrue(h["ok"])
        self.assertEqual("1.1", h["version"])   # v1.1：新增 svc_* 常驻服务管理面
        self.assertIn("modules", h)
        self.assertIn("__main__", h["modules"])
        self.assertFalse(h["embed_ready"])     # 空模型目录
        self.assertFalse(h["embed_loaded"])    # onnxruntime 未懒载

    def test_code_eval_and_exec_result(self):
        self.assertEqual(3, self._call({"id": 1, "code": "1+2"})["result"])
        r = self._call({"id": 2, "code": "x = 40 + 2\nresult = x"})
        self.assertEqual(42, r["result"])

    def test_code_defines_func_then_call_func(self):
        self._call({"id": 3, "code": "def double(x):\n    return x * 2"})
        r = self._call({"id": 4, "func": "double", "params": {"x": 21}})
        self.assertEqual(42, r["result"])

    def test_unknown_func_error(self):
        r = self._call({"id": 5, "func": "nope"})
        self.assertFalse(r["ok"])
        self.assertIn("embed", r["error"])   # 错误里列可用函数（含预置 embed）

    def test_unserializable_result(self):
        r = self._call({"id": 6, "code": "object()"})
        self.assertFalse(r["ok"])
        self.assertIn("不可 JSON 序列化", r["error"])
        self.assertLessEqual(len(r["error"]), 500)

    def test_embed_batch_limit_guard_without_onnx(self):
        """批量上限护栏在懒载 onnx 之前触发（stub onnx 也可测）。"""
        r = self._call({"id": 7, "func": "embed", "params": {"texts": ["t"] * 65}})
        self.assertFalse(r["ok"])
        self.assertIn("批量上限 64", r["error"])

    def test_embed_without_onnxruntime_reports_install_hint(self):
        r = self._call({"id": 8, "func": "embed", "params": {"texts": ["你好"]}})
        self.assertFalse(r["ok"])
        self.assertIn("onnxruntime", r["error"])

    def test_embed_empty_list_ok(self):
        """空批量是合法快路径（不触懒载）。"""
        r = self._call({"id": 9, "func": "embed", "params": {"texts": []}})
        self.assertEqual([], r["result"])

    def test_tokenizer_pure_python(self):
        """worker 自带纯 Python WordPiece：经 code 模式直调 BertTokenizer 验证 bge 模板形态。"""
        code = (
            "t = BertTokenizer({'[PAD]':0,'[CLS]':101,'[SEP]':102,'[UNK]':100,"
            "'你':1,'好':2,'##world':3,'hello':4,',':5})\n"
            "result = t.encode('你好,hello')"
        )
        r = self._call({"id": 10, "code": code})
        # CJK 独立成 token + 标点独立 + 英文整词；[CLS]…[SEP] 包裹
        self.assertEqual([101, 1, 2, 5, 4, 102], r["result"])


if __name__ == "__main__":
    unittest.main()
