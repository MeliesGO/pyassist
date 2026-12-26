# test_llm_judge.py —— llm_judge.py（AI 触发条件判定，P2/G3）主机用例。
# 覆盖：是/否/歧义回复解析、fail-closed（HTTP 错误/超时/空问题/非法配置）、openai 与 ollama 双分支、
# config 两种形态（dict / JSON 字符串）、消息构造契约（system 判定纪律 + user 上下文）。
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import llm_judge  # noqa: E402


class MockJudgeServer:
    """mock OpenAI 兼容端点：按请求内容回固定 answer；记录请求供断言。"""

    def __init__(self, answer="是"):
        self.answer = answer
        self.requests = []

        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                outer.requests.append(body)
                if self.path.startswith("/ollama"):
                    out = {"message": {"content": outer.answer}}
                else:
                    out = {"choices": [{"message": {"content": outer.answer}}]}
                data = json.dumps(out).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    @property
    def openai_url(self):
        return "http://127.0.0.1:%d/v1" % self.port

    @property
    def ollama_url(self):
        return "http://127.0.0.1:%d/ollama" % self.port

    def shutdown(self):
        self.httpd.shutdown()
        self.httpd.server_close()


def _cfg(mock, provider="openai"):
    if provider == "ollama":
        return {"llm_provider": "ollama", "ollama_url": mock.ollama_url, "ollama_model": "m", "llm_timeout_sec": 5}
    return {"llm_provider": "openai", "openai_base_url": mock.openai_url,
            "openai_model": "m", "openai_api_key": "k", "llm_timeout_sec": 5}


class TestLlmJudge(unittest.TestCase):
    def test_yes_no_parsing(self):
        for yes in ("是", "是的。", "YES", "yes!", "是，因为……"):
            self.assertTrue(llm_judge._parse(yes), yes)
        for no in ("否", "不是", "no", "NO。", "否，这不重要"):
            self.assertFalse(llm_judge._parse(no), no)

    def test_ambiguous_is_fail_closed(self):
        for bad in ("", "也许是", "我觉得……", None, "答案是：可能"):
            self.assertFalse(llm_judge._parse(bad), repr(bad))

    def test_judge_openai_end_to_end(self):
        mock = MockJudgeServer(answer="是")
        self.addCleanup(mock.shutdown)
        self.assertTrue(llm_judge.judge("这是重要通知吗", "title: 工资到账", _cfg(mock)))
        # 消息契约：system 判定纪律 + user 携带触发上下文与问题；不带 temperature（K 系端点 quirks 规避）
        req = mock.requests[0]
        msgs = req["messages"]
        self.assertEqual(msgs[0]["role"], "system")
        self.assertIn("只允许回答", msgs[0]["content"])
        self.assertIn("title: 工资到账", msgs[1]["content"])
        self.assertIn("这是重要通知吗", msgs[1]["content"])
        self.assertNotIn("temperature", req)

    def test_judge_openai_no_means_block(self):
        mock = MockJudgeServer(answer="否")
        self.addCleanup(mock.shutdown)
        self.assertFalse(llm_judge.judge("这是重要通知吗", "title: 广告推送", _cfg(mock)))

    def test_judge_ollama_branch(self):
        mock = MockJudgeServer(answer="是")
        self.addCleanup(mock.shutdown)
        self.assertTrue(llm_judge.judge("现在电量低吗", "battery: 15", _cfg(mock, "ollama")))
        self.assertEqual(mock.requests[0]["model"], "m")
        self.assertFalse(mock.requests[0].get("stream", True))

    def test_config_as_json_string(self):
        mock = MockJudgeServer(answer="是")
        self.addCleanup(mock.shutdown)
        self.assertTrue(llm_judge.judge("q", "ctx", json.dumps(_cfg(mock))))

    def test_fail_closed_paths(self):
        # 空问题
        self.assertFalse(llm_judge.judge("", "ctx", {}))
        # 端点不可达
        self.assertFalse(llm_judge.judge("q", "ctx", {
            "llm_provider": "openai", "openai_base_url": "http://127.0.0.1:1/v1", "llm_timeout_sec": 2}))
        # 非法配置 JSON
        self.assertFalse(llm_judge.judge("q", "ctx", "{不是json"))


if __name__ == "__main__":
    unittest.main()
