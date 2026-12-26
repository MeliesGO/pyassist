# test_codegen.py —— 链路 C 代码生成请求层用例（docs/核心链路加固方案.md P0）。
# 覆盖：_chat 双引擎分流、云端鉴权契约（401 病灶回归）、temperature-400 重试、Ollama 强制 JSON。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from mockchat import MockChatServer  # noqa: E402
from pyext import codegen  # noqa: E402

MESSAGES = [{"role": "user", "content": "写个脚本"}]


class TestCodegenChat(unittest.TestCase):
    def test_openai_branch_sends_bearer(self):
        """provider 旧值 mimo 也走 openai 分支，鉴权头契约与意图解析一致。"""
        with MockChatServer() as srv:
            content, err = codegen._chat(MESSAGES, "mimo", "sk-abc", None, None, srv.base_url, "dm")
            self.assertIsNone(err)
            self.assertTrue(content)
            h = srv.requests[-1]
            self.assertEqual("Bearer sk-abc", h["auth"])
            self.assertEqual("dm", h["body"]["model"])

    def test_openai_branch_temperature_retry(self):
        with MockChatServer() as srv:
            content, err = codegen._chat(MESSAGES, "openai", "sk-x", None, None, srv.url("/picky"), "k3")
            self.assertIsNone(err)
            self.assertTrue(content)
            self.assertEqual(2, len(srv.requests))
            self.assertNotIn("temperature", srv.requests[1]["body"])

    def test_openai_branch_error_detail(self):
        with MockChatServer() as srv:
            content, err = codegen._chat(MESSAGES, "openai", "sk-x", None, None, srv.url("/always400"), "m")
            self.assertIsNone(content)
            self.assertIn("HTTP 400", err)
            self.assertIn("some other param problem", err)

    def test_ollama_branch_forces_json(self):
        with MockChatServer() as srv:
            base = srv._httpd.server_port
            content, err = codegen._chat(MESSAGES, "ollama", None,
                                         "http://127.0.0.1:%d" % base, "qwen2.5-coder:3b")
            self.assertIsNone(err)
            self.assertTrue(content)
            h = srv.requests[-1]
            self.assertTrue(h["path"].endswith("/api/chat"))
            self.assertEqual("json", h["body"]["format"])
            self.assertEqual("qwen2.5-coder:3b", h["body"]["model"])

    def test_ollama_branch_unreachable(self):
        content, err = codegen._chat(MESSAGES, "ollama", None, "http://127.0.0.1:1", "m")
        self.assertIsNone(content)
        self.assertIn("连不上本地大模型", err)

    def test_timeout_passthrough(self):
        """设置页「请求超时」透传：openai/ollama 分支 urlopen 实参为所设秒数，缺省回内置值。"""
        import urllib.request
        real = urllib.request.urlopen
        seen = []

        def spy(req, *a, **kw):
            seen.append(kw.get("timeout"))
            return real(req, *a, **kw)

        urllib.request.urlopen = spy
        try:
            with MockChatServer() as srv:
                codegen._chat(MESSAGES, "openai", "k", None, None, srv.base_url, "m", timeout_sec=300)
                codegen._chat(MESSAGES, "ollama", None, srv.base_url, "m", timeout_sec=45)
                codegen._chat(MESSAGES, "openai", "k", None, None, srv.base_url, "m")
        finally:
            urllib.request.urlopen = real
        self.assertEqual([300, 45, codegen._TIMEOUT_MIMO], seen)


if __name__ == "__main__":
    unittest.main()
