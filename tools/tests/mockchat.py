# mockchat.py —— host 测试用 mock OpenAI 兼容 chat 服务（unittest discover 不会收集本模块）。
# 行为按 path 前缀分叉：/picky 带 temperature 即 400（模拟 Kimi K 系列）；/always400 永久 400；
# 其余路径按 payload.stream 分流：true 回 SSE 流式，false 回一次性 JSON。
import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

INTENT_JSON = json.dumps({
    "intent": "run_script", "script_id": 3, "script_name": "签到",
    "parameters": {}, "response_text": "好的，正在运行签到脚本"}, ensure_ascii=False)


def make_handler(server):
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
            payload = json.loads(body.decode("utf-8"))
            server.requests.append({
                "path": self.path,
                "auth": self.headers.get("Authorization"),
                "apikey": self.headers.get("api-key"),
                "body": payload,
            })
            if self.path.startswith("/picky") and "temperature" in payload:
                return self._reply(400, {"error": {"message": "invalid temperature: only 1 is allowed for this model"}})
            if self.path.startswith("/always400"):
                return self._reply(400, {"error": {"message": "some other param problem"}})
            if self.path.startswith("/unauthorized"):
                return self._reply(401, {"error": {"message": "Invalid Authentication"}})
            if self.path.startswith("/nf404"):
                # Ollama /api/chat 404 = 模型没 pull（连接类，回落准入）
                return self._reply(404, {"error": "model 'qwen2.5-coder:3b' not found"})
            if self.path.startswith("/boom500"):
                # Ollama 推理类错误（模型在但生成失败）：不回落，如实报错
                return self._reply(500, {"error": "inference exploded"})
            if payload.get("stream"):
                return self._reply_sse()
            if self.path.endswith("/api/chat"):
                # Ollama 形状：{"message":{"content":...}}（记录 payload 供断言 format:"json" 等）
                return self._reply(200, {"message": {"content": INTENT_JSON}})
            self._reply(200, {"choices": [{"message": {"content": INTENT_JSON}}],
                              "usage": {"prompt_tokens": 11, "completion_tokens": 7}})

        def _reply(self, code, obj):
            data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _reply_sse(self):
            # 两段内容（中间截在 response_text 值内）+ 空 choices 用量帧 + [DONE]
            # server.sse_chunks 非空时优先用它（测试自定义流，如 finish_reason=length 截断场景）
            chunks = server.sse_chunks or [
                {"choices": [{"delta": {"content": INTENT_JSON[:30]}}]},
                {"choices": [{"delta": {"content": INTENT_JSON[30:]}}]},
                {"choices": [], "usage": {"prompt_tokens": 5, "completion_tokens": 3}},
            ]
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            for c in chunks:
                self.wfile.write(("data: " + json.dumps(c, ensure_ascii=False) + "\n\n").encode("utf-8"))
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()

        def log_message(self, *a):
            pass

    return Handler


class MockChatServer:
    """上下文管理器：with MockChatServer() as srv: ... srv.base_url / srv.requests"""

    def __init__(self):
        self.requests = []
        self.sse_chunks = None  # 测试自定义 SSE 帧（list[dict]）；None=默认意图 JSON 两段流
        self._httpd = HTTPServer(("127.0.0.1", 0), make_handler(self))
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, *a):
        self._httpd.shutdown()
        self._httpd.server_close()

    @property
    def base_url(self):
        return "http://127.0.0.1:%d/v1" % self._httpd.server_port

    def url(self, prefix):
        """同端口下的特殊行为端点，如 url('/picky')。"""
        return "http://127.0.0.1:%d%s/v1" % (self._httpd.server_port, prefix)
