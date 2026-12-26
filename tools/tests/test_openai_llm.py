# test_openai_llm.py —— 链路 C 请求层用例（docs/核心链路加固方案.md P0）。
# 覆盖：鉴权头契约（Bearer + api-key 双发 / 无 Key 不发）、端点解析、Key 解析、
# temperature-400 自动重试、错误原文透传、SSE 流式解析、意图缓存。
import os
import sys
import tempfile
import unittest
import urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

# 用量统计会写 $HOME/ai_usage.jsonl——测试期间指向临时目录，不污染真实 HOME
os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from mockchat import MockChatServer  # noqa: E402
from pyext import openai_llm, mimo_llm, ollama_llm  # noqa: E402

SCRIPTS = [{"id": 3, "name": "签到", "description": "每日签到"}]


class TestAuthContract(unittest.TestCase):
    """鉴权契约：401 事故的回归网（OpenAI 标准 Bearer + MiMo 风格 api-key 双发）。"""

    def setUp(self):
        openai_llm._INTENT_CACHE.clear()
        openai_llm._NO_TEMP_ENDPOINTS.clear()

    def tearDown(self):
        openai_llm._NO_TEMP_ENDPOINTS.clear()

    def test_custom_endpoint_sends_bearer_and_apikey(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                    model="m", api_key="sk-test")
            h = srv.requests[-1]
            self.assertEqual("Bearer sk-test", h["auth"])
            self.assertEqual("sk-test", h["apikey"])

    def test_custom_endpoint_url_and_model(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url + "/",
                                    model="dm", api_key="k")
            h = srv.requests[-1]
            self.assertTrue(h["path"].endswith("/v1/chat/completions"), h["path"])
            self.assertEqual("dm", h["body"]["model"])

    def test_keyless_custom_endpoint_sends_no_auth(self):
        """自定义端点空 Key：不得发任何鉴权头，也不得回落内置 MiMo Key（401 二号病灶）。"""
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url, model="m")
            h = srv.requests[-1]
            self.assertIsNone(h["auth"])
            self.assertIsNone(h["apikey"])

    def test_resolve_api_key_rules(self):
        self.assertEqual("k", openai_llm.resolve_api_key("k", None))          # 显式优先
        self.assertEqual("", openai_llm.resolve_api_key(None, "http://x/v1"))  # 自定义端点空 Key 不回落

    def test_chat_url_rules(self):
        self.assertTrue(openai_llm.chat_url(None).endswith("xiaomimimo.com/v1/chat/completions"))
        self.assertEqual("http://x/v1/chat/completions", openai_llm.chat_url("http://x/v1/"))
        self.assertEqual("http://x/v1/chat/completions", openai_llm.chat_url(" http://x/v1 "))


class TestParseIntent(unittest.TestCase):
    def setUp(self):
        openai_llm._INTENT_CACHE.clear()
        openai_llm._NO_TEMP_ENDPOINTS.clear()

    def tearDown(self):
        openai_llm._NO_TEMP_ENDPOINTS.clear()

    def test_one_shot_parse(self):
        with MockChatServer() as srv:
            r = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                        model="m", api_key="sk-t")
            self.assertEqual("run_script", r["intent"])
            self.assertEqual(3, r["script_id"])
            self.assertEqual("签到", r["script_name"])
            self.assertFalse(r.get("error", False))

    def test_stream_parse_with_partial_deltas(self):
        """流式：on_delta 收到 response_text 前缀，最终结果与一次性一致。"""
        partials = []
        with MockChatServer() as srv:
            r = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                        model="m", api_key="sk-t", on_delta=partials.append)
            self.assertEqual("run_script", r["intent"])
            self.assertTrue(srv.requests[-1]["body"]["stream"])
            self.assertTrue(partials, "流式回调应至少收到一次前缀")
            self.assertEqual("好的，正在运行签到脚本", partials[-1])
            # 前缀单调递增（后一次包含前一次）
            for a, b in zip(partials, partials[1:]):
                self.assertTrue(b.startswith(a) or a.startswith(b))

    def test_temperature_400_auto_retry(self):
        """Kimi K 系列只允许 temperature=1：400 且报错指向 temperature 时去字段重试。"""
        with MockChatServer() as srv:
            r = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.url("/picky"),
                                        model="k3", api_key="sk-x")
            self.assertEqual("run_script", r["intent"], r.get("response_text"))
            self.assertEqual(2, len(srv.requests))
            self.assertIn("temperature", srv.requests[0]["body"])
            self.assertNotIn("temperature", srv.requests[1]["body"])

    def test_permanent_400_carries_server_message(self):
        with MockChatServer() as srv:
            r = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.url("/always400"),
                                        model="m", api_key="sk-x")
            self.assertEqual("unknown", r["intent"])
            self.assertIn("HTTP 400", r["response_text"])
            self.assertIn("some other param problem", r["response_text"])
            self.assertTrue(r.get("error"))

    def test_401_message(self):
        with MockChatServer() as srv:
            r = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.url("/unauthorized"),
                                        model="m", api_key="bad")
            self.assertIn("HTTP 401", r["response_text"])
            self.assertIn("Invalid Authentication", r["response_text"])

    def test_empty_command_short_circuits(self):
        r = openai_llm.parse_intent("   ", SCRIPTS, api_key="k", base_url="http://127.0.0.1:1/v1")
        self.assertEqual("unknown", r["intent"])
        self.assertTrue(r.get("error"))

    def test_no_temp_endpoint_remembered(self):
        """temperature 拒绝端点进程内记忆：第二次调用首请求即不带 temperature，省一次失败往返。"""
        with MockChatServer() as srv:
            url = srv.url("/picky")
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=url, model="k3", api_key="sk-x")
            self.assertEqual(2, len(srv.requests))
            openai_llm.parse_intent("现在几点了", SCRIPTS, base_url=url, model="k3", api_key="sk-x")
            self.assertEqual(3, len(srv.requests), "已知拒 temperature 的端点应一次请求搞定")
            self.assertNotIn("temperature", srv.requests[-1]["body"])

    def test_intent_cache_hits_within_window(self):
        with MockChatServer() as srv:
            r1 = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                         model="m", api_key="k")
            r2 = openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                         model="m", api_key="k")
            self.assertEqual(r1, r2)
            self.assertEqual(1, len(srv.requests), "10s 窗口内同指令应命中缓存")

    def test_cache_dodged_by_different_command(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url, model="m", api_key="k")
            openai_llm.parse_intent("现在几点了", SCRIPTS, base_url=srv.base_url, model="m", api_key="k")
            self.assertEqual(2, len(srv.requests))


class TestTimeoutPassthrough(unittest.TestCase):
    """设置页「请求超时」秒数透传（P1）：patch urlopen 捕获 timeout 实参验证。"""

    def setUp(self):
        openai_llm._INTENT_CACHE.clear()
        openai_llm._NO_TEMP_ENDPOINTS.clear()
        self._real = urllib.request.urlopen
        self.timeouts = []

        def spy(req, *a, **kw):
            self.timeouts.append(kw.get("timeout"))
            return self._real(req, *a, **kw)
        urllib.request.urlopen = spy

    def tearDown(self):
        urllib.request.urlopen = self._real
        openai_llm._NO_TEMP_ENDPOINTS.clear()

    def test_parse_intent_custom_timeout(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                    model="m", api_key="k", timeout_sec=99)
            self.assertEqual([99], self.timeouts)

    def test_parse_intent_default_timeout(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                    model="m", api_key="k")
            self.assertEqual([openai_llm._TIMEOUT], self.timeouts)

    def test_parse_intent_stream_custom_timeout(self):
        with MockChatServer() as srv:
            openai_llm.parse_intent("运行签到脚本", SCRIPTS, base_url=srv.base_url,
                                    model="m", api_key="k", on_delta=lambda _: None,
                                    timeout_sec=77)
            self.assertEqual([77], self.timeouts)

    def test_ollama_parse_intent_custom_timeout(self):
        with MockChatServer() as srv:
            ollama_llm.parse_intent("运行签到脚本", SCRIPTS,
                                    base_url="http://127.0.0.1:%d" % srv._httpd.server_port,
                                    model="m", timeout_sec=55)
            self.assertEqual([55], self.timeouts)


class TestCompatShell(unittest.TestCase):
    """mimo_llm 兼容壳：旧脚本 import 不炸，全部转发到 openai_llm。"""

    def test_shim_forwards(self):
        self.assertIs(openai_llm.parse_intent, mimo_llm.parse_intent)
        self.assertIs(openai_llm.build_messages, mimo_llm.build_messages)
        self.assertIs(openai_llm.build_result, mimo_llm.build_result)
        self.assertTrue(mimo_llm.MIMO_API_URL.endswith("/chat/completions"))

    def test_ollama_shares_contract(self):
        self.assertIs(openai_llm.build_messages, ollama_llm.build_messages)
        self.assertIs(openai_llm.build_result, ollama_llm.build_result)


if __name__ == "__main__":
    unittest.main()
