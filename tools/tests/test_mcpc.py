# test_mcpc.py —— pyext/mcpc.py（MCP 客户端，G1）主机用例。
# 覆盖：握手缓存 / 会话与协议版本头回带 / tools/list / tools/call（JSON 与 SSE 两种响应形态）/
# 未知服务与未知工具的错误归一 / 注册表解析（env 注入路径）/ agent_tools 合并与透传 /
# agent_tools 按服务缓存（P2：正 5min 命中不重拉 / 正缓存过期重拉 / 配置指纹失效 /
# 负 60s 不重复握手且留痕 / 负缓存过期重试 / 禁用服务不采不缓存）。
import io
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import mcpc  # noqa: E402


def _rpc_result(rid, result):
    return {"jsonrpc": "2.0", "id": rid, "result": result}


class MockMcpServer:
    """mock MCP 服务端：initialize/tools·list/tools·call；tool=sse_echo 时回 SSE 形态。"""

    def __init__(self):
        self.requests = []

        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                outer.requests.append({
                    "method": body.get("method"),
                    "auth": self.headers.get("Authorization"),
                    "proto": self.headers.get("MCP-Protocol-Version"),
                    "session": self.headers.get("Mcp-Session-Id"),
                })
                rid = body.get("id")
                method = body.get("method")
                if method == "initialize":
                    out = _rpc_result(rid, {"protocolVersion": "2025-06-18",
                                            "capabilities": {"tools": {}},
                                            "serverInfo": {"name": "mock", "version": "9"}})
                    data = json.dumps(out).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Mcp-Session-Id", "sess-1")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                if method == "notifications/initialized":
                    self.send_response(202)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if method == "tools/list":
                    out = _rpc_result(rid, {"tools": [
                        {"name": "echo", "description": "回声", "inputSchema": {
                            "type": "object", "properties": {"text": {"type": "string"}}}},
                        {"name": "sse_echo", "description": "SSE 回声", "inputSchema": {"type": "object"}},
                    ]})
                    self._json(out)
                    return
                if method == "tools/call":
                    name = (body.get("params") or {}).get("name")
                    args = (body.get("params") or {}).get("arguments") or {}
                    if name == "echo":
                        self._json(_rpc_result(rid, {
                            "content": [{"type": "text", "text": "echo:" + str(args.get("text", ""))}],
                            "isError": False}))
                        return
                    if name == "http_err":
                        # HTTP 层错误（非 200）：body 带 JSON-RPC error——客户端应提取 message
                        data = json.dumps({"jsonrpc": "2.0", "id": rid, "error": {
                            "code": -32602, "message": "参数非法：city 必填"}}).encode()
                        self.send_response(400)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(data)))
                        self.end_headers()
                        self.wfile.write(data)
                        return
                    if name == "sse_echo":
                        # SSE 形态：通知行 + 真响应，客户端应跳过通知取匹配 id
                        payload = "data: %s\n\ndata: %s\n\n" % (
                            json.dumps({"jsonrpc": "2.0", "method": "notifications/progress"}),
                            json.dumps(_rpc_result(rid, {
                                "content": [{"type": "text", "text": "sse-ok"}],
                                "structuredContent": {"v": 1}, "isError": False})))
                        data = payload.encode()
                        self.send_response(200)
                        self.send_header("Content-Type", "text/event-stream")
                        self.send_header("Content-Length", str(len(data)))
                        self.end_headers()
                        self.wfile.write(data)
                        return
                    self._json({"jsonrpc": "2.0", "id": rid,
                                "error": {"code": -32602, "message": "未知工具「%s」" % name}})
                    return
                self._json({"jsonrpc": "2.0", "id": rid, "error": {"code": -32601, "message": "?"}})

            def _json(self, obj):
                data = json.dumps(obj).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    @property
    def url(self):
        return "http://127.0.0.1:%d/mcp" % self.port

    def shutdown(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class TestMcpClient(unittest.TestCase):
    def setUp(self):
        mcpc.reset_sessions()
        mcpc.reset_agent_tools_cache()
        self.mock = MockMcpServer()
        self.addCleanup(self.mock.shutdown)
        self.srv = {"name": "mock", "url": self.mock.url, "token": "tk123"}

    def test_ping_and_session_cache(self):
        r = mcpc.ping(self.srv)
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["version"], "2025-06-18")  # 服务端版本回声被采用
        inits = [q for q in self.mock.requests if q["method"] == "initialize"]
        self.assertEqual(len(inits), 1)
        self.assertEqual(inits[0]["auth"], "Bearer tk123")  # token 走 Bearer
        # 第二次 ping：同 url 复用握手（不重复 initialize）
        mcpc.ping(self.srv)
        inits = [q for q in self.mock.requests if q["method"] == "initialize"]
        self.assertEqual(len(inits), 1)

    def test_tools_list_sends_session_headers(self):
        r = mcpc.tools(self.srv)
        self.assertTrue(r["ok"], r)
        self.assertEqual([t["name"] for t in r["tools"]], ["echo", "sse_echo"])
        listed = [q for q in self.mock.requests if q["method"] == "tools/list"]
        # 握手后的请求必须回带协议版本与会话 id（严格服务端硬性要求）
        self.assertEqual(listed[0]["proto"], "2025-06-18")
        self.assertEqual(listed[0]["session"], "sess-1")

    def test_call_json(self):
        r = mcpc.call(self.srv, "echo", {"text": "你好"})
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["text"], "echo:你好")

    def test_call_sse_response(self):
        r = mcpc.call(self.srv, "sse_echo")
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["text"], "sse-ok")
        self.assertEqual(r.get("structured"), {"v": 1})

    def test_call_unknown_tool_normalized(self):
        r = mcpc.call(self.srv, "nope")
        self.assertFalse(r["ok"])
        self.assertIn("未知工具", r["error"])

    def test_call_unknown_server_and_down(self):
        r = mcpc.call("不存在的服务", "echo")
        self.assertFalse(r["ok"])
        # 连接失败不抛异常（pyext 降级惯例）
        r2 = mcpc.call({"url": "http://127.0.0.1:1/mcp"}, "echo", timeout=2)
        self.assertFalse(r2["ok"])

    def test_registry_resolution(self):
        fd, path = tempfile.mkstemp(suffix=".json")
        os.close(fd)
        with open(path, "w", encoding="utf-8") as f:
            json.dump([{"name": "m1", "url": self.mock.url, "token": "tk123", "enabled": True},
                       {"name": "off", "url": "http://127.0.0.1:1/mcp", "enabled": False}], f)
        os.environ["PYASSIST_MCPC_SERVERS"] = path
        try:
            self.assertEqual(len(mcpc.servers()), 2)
            self.assertEqual(len(mcpc.servers(enabled_only=True)), 1)
            r = mcpc.call("m1", "echo", {"text": "x"})
            self.assertTrue(r["ok"], r)
            self.assertEqual(r["text"], "echo:x")
        finally:
            del os.environ["PYASSIST_MCPC_SERVERS"]

    def test_agent_tools_merge_and_dispatch(self):
        fd, path = tempfile.mkstemp(suffix=".json")
        os.close(fd)
        with open(path, "w", encoding="utf-8") as f:
            json.dump([{"name": "我的服务", "url": self.mock.url, "enabled": True}], f)
        os.environ["PYASSIST_MCPC_SERVERS"] = path
        try:
            tools, dispatch = mcpc.agent_tools()
            names = [t["function"]["name"] for t in tools]
            # 中文服务名清洗为合法字符；前缀 mcp__ 防撞
            self.assertTrue(all(n.startswith("mcp__") for n in names), names)
            self.assertEqual(len(names), 2)
            for t in tools:
                self.assertIn("[外部服务 我的服务]", t["function"]["description"])
            # 透传调用
            full = [n for n in dispatch if n.endswith("__echo")][0]
            r = mcpc.agent_call(dispatch, full, {"text": "ok"})
            self.assertTrue(r["ok"], r)
            self.assertEqual(r["text"], "echo:ok")
        finally:
            del os.environ["PYASSIST_MCPC_SERVERS"]


class TestAgentToolsSkipAndRetry(unittest.TestCase):
    """agent_tools：不可达服务留痕跳过（不静默）+ 首次失败重试一次（npx 冷启）+ 失败不缓存坏会话。"""

    def setUp(self):
        mcpc.reset_sessions()
        mcpc.reset_agent_tools_cache()
        self._delay = mcpc.RETRY_DELAY_S
        mcpc.RETRY_DELAY_S = 0  # 测试不等真实 2s 重试间隔

    def tearDown(self):
        mcpc.RETRY_DELAY_S = self._delay
        os.environ.pop("PYASSIST_MCPC_SERVERS", None)

    def _registry(self, items):
        fd, path = tempfile.mkstemp(suffix=".json")
        os.close(fd)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(items, f)
        os.environ["PYASSIST_MCPC_SERVERS"] = path
        return path

    def _run_agent_tools(self, timeout=1):
        buf = io.StringIO()
        with redirect_stdout(buf):
            tools, dispatch = mcpc.agent_tools(timeout=timeout)
        return tools, dispatch, buf.getvalue()

    def test_unreachable_server_logged_and_skipped(self):
        self._registry([{"name": "挂掉的服务", "url": "http://127.0.0.1:1/mcp", "enabled": True}])
        tools, dispatch, out = self._run_agent_tools()
        self.assertEqual([], tools)
        self.assertIn("[agent] MCP 服务「挂掉的服务」跳过：", out)
        # 失败不缓存坏会话：_sessions 不留该 url（否则后续调用会一直拿坏状态）
        self.assertNotIn("http://127.0.0.1:1/mcp", mcpc._sessions)

    def test_good_server_merged_dead_one_logged(self):
        mock = MockMcpServer()
        self.addCleanup(mock.shutdown)
        self._registry([{"name": "好的", "url": mock.url, "enabled": True},
                        {"name": "冷的", "url": "http://127.0.0.1:1/mcp", "enabled": True}])
        tools, dispatch, out = self._run_agent_tools()
        self.assertEqual(2, len(tools))  # 好的服务两个工具照常并入
        self.assertIn("MCP 服务「冷的」跳过：", out)
        self.assertNotIn("MCP 服务「好的」跳过", out)

    def test_first_failure_retried_once_then_success(self):
        """首次握手失败（冷启动超时）→ 重试一次成功：工具照常并入、无跳过日志。"""
        url = "http://127.0.0.1:9/mcp"
        self._registry([{"name": "冷启服务", "url": url, "enabled": True}])
        list_resp = {"jsonrpc": "2.0", "id": 1, "result": {"tools": [
            {"name": "echo", "description": "回声", "inputSchema": {"type": "object"}}]}}
        with mock.patch.object(mcpc, "_handshake") as hs, \
                mock.patch.object(mcpc, "_post", return_value=(list_resp, None)):
            hs.side_effect = [RuntimeError("initialize 握手失败：冷启动超时"), None]
            tools, dispatch, out = self._run_agent_tools()
        self.assertEqual(2, hs.call_count, "首次失败必须重试一次")
        self.assertEqual(1, len(tools))
        self.assertNotIn("跳过", out)

    def test_persistent_failure_retried_once_then_logged(self):
        """重试仍失败：恰好两次尝试，留痕跳过。"""
        self._registry([{"name": "一直挂", "url": "http://127.0.0.1:9/mcp", "enabled": True}])
        with mock.patch.object(mcpc, "_handshake",
                               side_effect=RuntimeError("initialize 握手失败：连不上")) as hs:
            tools, dispatch, out = self._run_agent_tools()
        self.assertEqual(2, hs.call_count)
        self.assertEqual([], tools)
        self.assertIn("MCP 服务「一直挂」跳过：initialize 握手失败：连不上", out)


class TestAgentToolsCache(unittest.TestCase):
    """agent_tools 按服务 tools/list 缓存：正 5min / 负 60s / 配置指纹失效（P2 效率修复）。"""

    def setUp(self):
        mcpc.reset_sessions()
        mcpc.reset_agent_tools_cache()
        self._delay = mcpc.RETRY_DELAY_S
        mcpc.RETRY_DELAY_S = 0
        self.mock = MockMcpServer()
        self.addCleanup(self.mock.shutdown)

    def tearDown(self):
        mcpc.RETRY_DELAY_S = self._delay
        mcpc.reset_agent_tools_cache()
        os.environ.pop("PYASSIST_MCPC_SERVERS", None)

    def _registry(self, items):
        fd, path = tempfile.mkstemp(suffix=".json")
        os.close(fd)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(items, f)
        os.environ["PYASSIST_MCPC_SERVERS"] = path
        return path

    def _lists(self):
        return [q for q in self.mock.requests if q["method"] == "tools/list"]

    def test_positive_cache_hit_no_refetch(self):
        """TTL 内第二次 agent_tools：命中缓存，不再 tools/list（每任务启动不再重新握手）。"""
        self._registry([{"name": "m1", "url": self.mock.url, "enabled": True}])
        t1, _ = mcpc.agent_tools()
        t2, _ = mcpc.agent_tools()
        self.assertEqual(2, len(t1))
        self.assertEqual(t1, t2)
        self.assertEqual(1, len(self._lists()), "缓存命中不得重复 tools/list")

    def test_positive_ttl_expiry_refetches(self):
        self._registry([{"name": "m1", "url": self.mock.url, "enabled": True}])
        mcpc.agent_tools()
        ent = mcpc._AGENT_TOOLS_CACHE[self.mock.url]
        ent["ts"] -= mcpc.AGENT_TOOLS_TTL_S + 1   # 手工过期
        mcpc.agent_tools()
        self.assertEqual(2, len(self._lists()), "正缓存过期必须重拉")

    def test_config_fingerprint_change_invalidates(self):
        """注册表编辑（换 token）→ 指纹变 → TTL 内也重拉。"""
        path = self._registry([{"name": "m1", "url": self.mock.url, "token": "t1", "enabled": True}])
        mcpc.agent_tools()
        with open(path, "w", encoding="utf-8") as f:
            json.dump([{"name": "m1", "url": self.mock.url, "token": "t2", "enabled": True}], f)
        mcpc.agent_tools()
        self.assertEqual(2, len(self._lists()), "配置指纹变化必须失效重拉")

    def test_negative_cache_avoids_rehandshake(self):
        """不可达服务：首次 2 次尝试（含重试）后负缓存；60s 内第二任务启动 0 次新尝试，仍留痕跳过。"""
        self._registry([{"name": "挂的", "url": "http://127.0.0.1:1/mcp", "enabled": True}])
        with mock.patch.object(mcpc, "_handshake",
                               side_effect=RuntimeError("initialize 握手失败：连不上")) as hs:
            mcpc.agent_tools(timeout=1)
            self.assertEqual(2, hs.call_count, "冷缓存首采必须尝试+重试")
            buf = io.StringIO()
            with redirect_stdout(buf):
                tools, _ = mcpc.agent_tools(timeout=1)
            self.assertEqual(2, hs.call_count, "负缓存 TTL 内不得重复握手")
        self.assertEqual([], tools)
        self.assertIn("MCP 服务「挂的」跳过", buf.getvalue(), "负缓存命中也要留痕（口径不回归）")

    def test_negative_ttl_expiry_retries(self):
        self._registry([{"name": "挂的", "url": "http://127.0.0.1:1/mcp", "enabled": True}])
        with mock.patch.object(mcpc, "_handshake",
                               side_effect=RuntimeError("initialize 握手失败：连不上")) as hs:
            mcpc.agent_tools(timeout=1)
            ent = mcpc._AGENT_TOOLS_CACHE["http://127.0.0.1:1/mcp"]
            ent["ts"] -= mcpc.AGENT_TOOLS_NEG_TTL_S + 1   # 负缓存过期
            mcpc.agent_tools(timeout=1)
            self.assertEqual(4, hs.call_count, "负缓存过期必须重新尝试（含重试一次）")

    def test_disabled_server_not_cached(self):
        """禁用服务不进缓存也不发请求；启用后（指纹变化面含 enabled）正常拉取。"""
        self._registry([{"name": "m1", "url": self.mock.url, "enabled": False}])
        tools, _ = mcpc.agent_tools()
        self.assertEqual([], tools)
        self.assertEqual(0, len(self._lists()))
        self.assertEqual({}, dict(mcpc._AGENT_TOOLS_CACHE))


class TestCallErrorContract(unittest.TestCase):
    """call() 错误契约：HTTPError 读 body 提取 JSON-RPC message；结构化字段 {server,tool,phase}；
    infra 分级（连接拒绝/超时/5xx=True，业务错不带）。"""

    def setUp(self):
        mcpc.reset_sessions()
        mcpc.reset_agent_tools_cache()
        self.mock = MockMcpServer()
        self.addCleanup(self.mock.shutdown)
        self.srv = {"name": "mock", "url": self.mock.url, "token": "tk123"}

    def test_http_error_body_message_extracted(self):
        r = mcpc.call(self.srv, "http_err")
        self.assertFalse(r["ok"])
        self.assertIn("HTTP 400", r["error"])
        self.assertIn("参数非法：city 必填", r["error"], "body 里的 JSON-RPC message 必须提取出来给模型")
        self.assertNotIn("infra", r, "4xx 业务错不算基础设施故障")

    def test_structured_fields_on_business_error(self):
        r = mcpc.call(self.srv, "nope")
        self.assertFalse(r["ok"])
        self.assertEqual("mock", r["server"])
        self.assertEqual("nope", r["tool"])
        self.assertEqual("call", r["phase"])
        self.assertNotIn("infra", r)

    def test_structured_fields_and_infra_on_dead_server(self):
        r = mcpc.call({"name": "挂掉", "url": "http://127.0.0.1:1/mcp"}, "echo", timeout=1)
        self.assertFalse(r["ok"])
        self.assertEqual("挂掉", r["server"])
        self.assertEqual("echo", r["tool"])
        self.assertEqual("handshake", r["phase"], "死在握手段必须可定位")
        self.assertIs(r.get("infra"), True, "连接拒绝=基础设施故障（agent 掐重试链用）")

    def test_resolve_phase_fields(self):
        r = mcpc.call("不存在的服务", "echo")
        self.assertFalse(r["ok"])
        self.assertEqual("resolve", r["phase"])


class StaleSessionServer:
    """会话失效 mock：首个 tools/call 按 mode 报失效（HTTP 404 / 带内 -32002），
    重新 initialize 后正常；mode="always" 永远失效（验证只重放一次，不循环）。"""

    def __init__(self, mode="http404"):
        self.mode = mode
        self.counts = {"initialize": 0, "call": 0}
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                rid, method = body.get("id"), body.get("method")
                if method == "initialize":
                    outer.counts["initialize"] += 1
                    self._json(_rpc_result(rid, {"protocolVersion": "2025-06-18",
                                                 "capabilities": {}, "serverInfo": {"name": "stale"}}),
                               session="sess-%d" % outer.counts["initialize"])
                    return
                if outer.mode == "404_all":
                    # 全方法 404（notification 重放守卫测试用）
                    data = json.dumps({"jsonrpc": "2.0", "id": rid, "error": {
                        "code": -32002, "message": "Session not found"}}).encode()
                    self.send_response(404)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                if method == "notifications/initialized":
                    self.send_response(202)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if method == "tools/call":
                    outer.counts["call"] += 1
                    stale = outer.mode == "always" or outer.counts["call"] == 1
                    if stale and outer.mode == "rpc32002":
                        self._json({"jsonrpc": "2.0", "id": rid,
                                    "error": {"code": -32002, "message": "Session not initialized"}})
                        return
                    if stale:  # http404 / always：服务端会话丢了，按规范回 404
                        data = json.dumps({"jsonrpc": "2.0", "id": rid, "error": {
                            "code": -32002, "message": "Session not found"}}).encode()
                        self.send_response(404)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(data)))
                        self.end_headers()
                        self.wfile.write(data)
                        return
                    self._json(_rpc_result(rid, {
                        "content": [{"type": "text", "text": "echo: revived"}], "isError": False}))
                    return
                self._json({"jsonrpc": "2.0", "id": rid, "error": {"code": -32601, "message": "?"}})

            def _json(self, obj, session=None):
                data = json.dumps(obj).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                if session:
                    self.send_header("Mcp-Session-Id", session)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    @property
    def url(self):
        return "http://127.0.0.1:%d/mcp" % self.port

    def shutdown(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class TestSessionSelfHeal(unittest.TestCase):
    """会话失效自愈：404 / -32002 / session 类错误 → _sessions 作废重新握手 → 重放一次（仅一次）。"""

    def setUp(self):
        mcpc.reset_sessions()

    def _server(self, mode):
        srv = StaleSessionServer(mode)
        self.addCleanup(srv.shutdown)
        return srv, {"name": "stale", "url": srv.url}

    def test_404_rehandshake_then_replay_success(self):
        mock, srv = self._server("http404")
        r = mcpc.call(srv, "echo")
        self.assertTrue(r["ok"], r)
        self.assertEqual("echo: revived", r["text"])
        self.assertEqual(2, mock.counts["initialize"], "失效后必须重新握手一次")
        self.assertEqual(2, mock.counts["call"], "原调用必须原样重放一次")

    def test_rpc32002_inband_rehandshake_then_replay(self):
        mock, srv = self._server("rpc32002")
        r = mcpc.call(srv, "echo")
        self.assertTrue(r["ok"], r)
        self.assertEqual(2, mock.counts["initialize"])
        self.assertEqual(2, mock.counts["call"])

    def test_replay_only_once_no_loop(self):
        mock, srv = self._server("always")
        r = mcpc.call(srv, "echo", timeout=2)
        self.assertFalse(r["ok"])
        self.assertEqual(2, mock.counts["initialize"], "重放仍失效不得再握第三次（防循环）")
        self.assertEqual(2, mock.counts["call"], "重放仅一次")

    def test_notification_never_replayed(self):
        # notification 无 id：重放无意义；且 initialized 通知在握手锁内发出，重放会同锁死锁
        mock, srv = self._server("404_all")
        with self.assertRaises(RuntimeError):
            mcpc._post(srv, {"jsonrpc": "2.0", "method": "notifications/initialized"}, 2,
                       want_response=False)
        self.assertEqual(0, mock.counts["initialize"], "notification 不得触发重握手重放")


class KeepaliveServer:
    """SSE 只发 keepalive 注释行、永不返回响应的 mock（SSE 读循环总 deadline 测试）。"""

    def __init__(self):
        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                rid, method = body.get("id"), body.get("method")
                if method == "initialize":
                    data = json.dumps(_rpc_result(rid, {
                        "protocolVersion": "2025-06-18", "capabilities": {},
                        "serverInfo": {"name": "ka"}})).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                if method == "notifications/initialized":
                    self.send_response(202)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                # tools/call：keepalive 洪流（旧实现每行刷新等待，永不超时）
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                for _ in range(200):
                    try:
                        self.wfile.write(b": keepalive\n\n")
                        self.wfile.flush()
                        time.sleep(0.05)
                    except Exception:
                        break  # 客户端到点断开（BrokenPipe）

        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    @property
    def url(self):
        return "http://127.0.0.1:%d/mcp" % self.port

    def shutdown(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class TestSseTotalDeadline(unittest.TestCase):
    """SSE 读循环总 deadline：keepalive 行不续命，调用超时值内必须报错返回。"""

    def setUp(self):
        mcpc.reset_sessions()

    def test_keepalive_stream_hits_total_deadline(self):
        ka = KeepaliveServer()
        self.addCleanup(ka.shutdown)
        t0 = time.time()
        r = mcpc.call({"name": "ka", "url": ka.url}, "anything", timeout=1)
        elapsed = time.time() - t0
        self.assertFalse(r["ok"])
        self.assertIn("超时", r["error"])
        self.assertLess(elapsed, 5, "总 deadline 必须掐住 keepalive 洪流（旧行为=无限挂读）")
        self.assertIs(r.get("infra"), True, "SSE 超时=基础设施故障")


class TestAgentToolsConcurrent(unittest.TestCase):
    """agent_tools 并发采集：耗时 <串行 / pool.map 保序（=注册表序）/ 单服务异常不拖垮整批 /
    skipped 收集被跳过服务名单（agent 注入告知模型用）。"""

    def setUp(self):
        mcpc.reset_sessions()
        mcpc.reset_agent_tools_cache()
        self._delay = mcpc.RETRY_DELAY_S
        mcpc.RETRY_DELAY_S = 0

    def tearDown(self):
        mcpc.RETRY_DELAY_S = self._delay
        mcpc.reset_agent_tools_cache()
        os.environ.pop("PYASSIST_MCPC_SERVERS", None)

    def _registry(self, items):
        fd, path = tempfile.mkstemp(suffix=".json")
        os.close(fd)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(items, f)
        os.environ["PYASSIST_MCPC_SERVERS"] = path

    def _fake_tools(self, delays, bad=()):
        def fake(srv, timeout=None):
            time.sleep(delays.get(srv.get("name"), 0))
            if srv.get("name") in bad:
                return {"ok": False, "error": "initialize 握手失败：连不上"}
            return {"ok": True, "tools": [{"name": "t_%s" % srv.get("name"), "description": "",
                                           "inputSchema": {"type": "object"}}]}
        return fake

    def test_concurrent_faster_than_serial(self):
        self._registry([{"name": n, "url": "http://x/%s" % n, "enabled": True} for n in "ABC"])
        with mock.patch.object(mcpc, "tools", side_effect=self._fake_tools({"A": .3, "B": .3, "C": .3})):
            t0 = time.time()
            tools, _ = mcpc.agent_tools(timeout=1)
            elapsed = time.time() - t0
        self.assertEqual(3, len(tools))
        self.assertLess(elapsed, 0.75, "3×0.3s 串行 ≥0.9s——并发采集必须显著更快")

    def test_order_preserved_registry_not_completion(self):
        # 完成序（D 最快）与注册表序（A..D）相反：pool.map 保序 = 注册表配置顺序
        self._registry([{"name": n, "url": "http://x/%s" % n, "enabled": True} for n in "ABCD"])
        delays = {"A": .30, "B": .20, "C": .10, "D": .01}
        with mock.patch.object(mcpc, "tools", side_effect=self._fake_tools(delays)):
            tools, _ = mcpc.agent_tools(timeout=1)
        names = [t["function"]["name"] for t in tools]
        self.assertEqual(["mcp__A__t_A", "mcp__B__t_B", "mcp__C__t_C", "mcp__D__t_D"], names)

    def test_one_bad_server_neither_drags_nor_kills_batch(self):
        self._registry([{"name": n, "url": "http://x/%s" % n, "enabled": True} for n in "ABC"])
        skipped = []
        buf = io.StringIO()
        with mock.patch.object(mcpc, "tools",
                               side_effect=self._fake_tools({"A": .3, "B": .3, "C": .3}, bad={"B"})):
            t0 = time.time()
            with redirect_stdout(buf):
                tools, dispatch = mcpc.agent_tools(timeout=1, skipped=skipped)
            elapsed = time.time() - t0
        self.assertEqual(2, len(tools), "单服务失败不得拖垮整批")
        self.assertLess(elapsed, 0.75, "失败+重试也在各自 worker 内，不串行拖整批")
        self.assertEqual(1, len(skipped))
        self.assertEqual("B", skipped[0]["name"])
        self.assertIn("连不上", skipped[0]["error"])
        self.assertIn("MCP 服务「B」跳过", buf.getvalue(), "print 留痕口径不回归")

    def test_worker_exception_contained(self):
        # _tools_cached 契约不抛；万一抛了也必须兜成单服务跳过，不炸 pool.map 整批
        self._registry([{"name": n, "url": "http://x/%s" % n, "enabled": True} for n in "AB"])
        def fake(srv, timeout=None):
            if srv.get("name") == "A":
                raise RuntimeError("炸了")
            return {"ok": True, "tools": [{"name": "t_B", "inputSchema": {"type": "object"}}]}
        with mock.patch.object(mcpc, "_tools_cached", side_effect=fake):
            tools, _ = mcpc.agent_tools(timeout=1)
        self.assertEqual(["mcp__B__t_B"], [t["function"]["name"] for t in tools])


if __name__ == "__main__":
    unittest.main()
