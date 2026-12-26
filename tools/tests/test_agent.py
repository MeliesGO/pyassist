# test_agent.py —— 链路 C Agent 请求层用例（docs/核心链路加固方案.md P0 补）。
# 覆盖：_chat_openai/_chat_ollama 的设置页「请求超时」秒数透传（缺省回内置 180s）。
import os
import sys
import tempfile
import unittest
import urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from mockchat import MockChatServer  # noqa: E402
from pyext import agent  # noqa: E402

MESSAGES = [{"role": "user", "content": "hi"}]


class TestAgentChatTimeout(unittest.TestCase):
    def setUp(self):
        self._real = urllib.request.urlopen
        self.timeouts = []

        def spy(req, *a, **kw):
            self.timeouts.append(kw.get("timeout"))
            return self._real(req, *a, **kw)
        urllib.request.urlopen = spy

    def tearDown(self):
        urllib.request.urlopen = self._real

    def test_openai_branch_custom_timeout(self):
        with MockChatServer() as srv:
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m",
                                                     timeout_sec=77)
            self.assertIsNone(err)
            self.assertTrue(content)
            self.assertEqual([], calls)
            self.assertEqual([77], self.timeouts)

    def test_openai_branch_default_timeout(self):
        with MockChatServer() as srv:
            agent._chat_openai(MESSAGES, "k", None, base_url=srv.base_url, model="m")
            self.assertEqual([agent._TIMEOUT], self.timeouts)

    def test_ollama_branch_custom_timeout(self):
        with MockChatServer() as srv:
            content, calls, err = agent._chat_ollama(
                MESSAGES, "http://127.0.0.1:%d" % srv._httpd.server_port, "m", None,
                timeout_sec=45)
            self.assertIsNone(err)
            self.assertEqual([45], self.timeouts)


if __name__ == "__main__":
    unittest.main()
