# test_ollama_fallback.py —— Ollama→OpenAI 回落用例（2026-09-29 评估报告配置面 #4）。
# 覆盖：连接类错误（拒绝连接 / HTTP 404 模型未 pull）回落一次到 OpenAI 通道且回复前缀
# FALLBACK_NOTICE 如实告知；推理类错误（HTTP 500）不回落如实报错；agent.run 回落每任务
# 一次（防乒乓：回落后锁定 openai 通道、G1 重试名额全给云端）；回落后云端也失败如实报错。
import io
import os
import socket
import sys
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from mockchat import MockChatServer  # noqa: E402
from pyext import agent, ollama_llm  # noqa: E402

SCRIPTS = [{"id": 3, "name": "签到", "description": "每日签到"}]
NOTICE = ollama_llm.FALLBACK_NOTICE


def _free_port():
    """拿一个确认无监听的端口（bind 后立即释放），模拟 Ollama 服务没起。"""
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class TestIsConnError(unittest.TestCase):
    """回落判定语义（agent.py 与 ollama_llm 共用这一份判定）。"""

    def test_conn_class_errors(self):
        self.assertTrue(ollama_llm.is_conn_error(urllib.error.URLError("refused")))
        self.assertTrue(ollama_llm.is_conn_error(
            urllib.error.HTTPError("http://x/api/chat", 404, "not found", {}, None)))
        self.assertTrue(ollama_llm.is_conn_error(TimeoutError("timed out")))

    def test_inference_errors_not_conn(self):
        self.assertFalse(ollama_llm.is_conn_error(
            urllib.error.HTTPError("http://x/api/chat", 500, "err", {}, None)))
        self.assertFalse(ollama_llm.is_conn_error(
            urllib.error.HTTPError("http://x/api/chat", 400, "err", {}, None)))
        self.assertFalse(ollama_llm.is_conn_error(ValueError("bad json")))


class TestParseIntentFallback(unittest.TestCase):
    """意图解析层：ollama_llm.parse_intent 连接类错误回落 openai_llm.parse_intent。"""

    def setUp(self):
        from pyext import openai_llm
        openai_llm._INTENT_CACHE.clear()

    def test_conn_refused_falls_back_with_notice(self):
        with MockChatServer() as srv:
            r = ollama_llm.parse_intent(
                "运行签到脚本", SCRIPTS,
                base_url="http://127.0.0.1:%d" % _free_port(),   # Ollama 没起：拒绝连接
                openai_base_url=srv.base_url, openai_model="m", api_key="sk-t")
            self.assertEqual("run_script", r["intent"], r.get("response_text"))
            self.assertTrue(r["response_text"].startswith(NOTICE),
                            "回落后回复必须前缀如实告知：%s" % r["response_text"])
            self.assertFalse(r.get("error", False))
            self.assertEqual(1, len(srv.requests), "应只打了 openai 通道一次")
            self.assertTrue(srv.requests[0]["path"].endswith("/chat/completions"))

    def test_model_not_pulled_404_falls_back(self):
        """模型没 pull（/api/chat 404）同属连接类，同样回落。"""
        with MockChatServer() as srv:
            r = ollama_llm.parse_intent(
                "运行签到脚本", SCRIPTS,
                base_url=srv.url("/nf404"),
                openai_base_url=srv.base_url, openai_model="m", api_key="sk-t")
            self.assertEqual("run_script", r["intent"], r.get("response_text"))
            self.assertTrue(r["response_text"].startswith(NOTICE))
            self.assertEqual(2, len(srv.requests))
            self.assertTrue(srv.requests[0]["path"].endswith("/api/chat"))
            self.assertTrue(srv.requests[1]["path"].endswith("/chat/completions"))

    def test_inference_error_no_fallback(self):
        """HTTP 500 = 模型在但生成失败（推理类）：不回落，如实报错。"""
        with MockChatServer() as srv:
            r = ollama_llm.parse_intent(
                "运行签到脚本", SCRIPTS,
                base_url=srv.url("/boom500"),
                openai_base_url=srv.base_url, openai_model="m", api_key="sk-t")
            self.assertEqual("unknown", r["intent"])
            self.assertIn("HTTP 500", r["response_text"])
            self.assertFalse(r["response_text"].startswith(NOTICE), "推理类错误不得回落")
            self.assertEqual(1, len(srv.requests), "openai 通道不应被调用")
            self.assertTrue(srv.requests[0]["path"].endswith("/api/chat"))


def _tool_call(name, args):
    return ("", [{"id": "c1", "name": name, "args_str": __import__("json").dumps(args, ensure_ascii=False)}], None)


def _run_ollama_task(scripted_openai, ollama_exc, task="测试任务", **run_kwargs):
    """跑 agent.run(provider="ollama")：_chat_ollama 固定抛 ollama_exc，_chat_openai 按剧本返回。
    返回 (final, calls, stdout)。打桩套路照 test_agent_wave2.py。"""
    calls = {"ollama": 0, "openai": 0}

    def fake_ollama(messages, base_url, model, on_delta, **kw):
        calls["ollama"] += 1
        raise ollama_exc

    def fake_openai(messages, api_key, on_delta, **kw):
        calls["openai"] += 1
        item = scripted_openai[min(calls["openai"] - 1, len(scripted_openai) - 1)]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_ollama", side_effect=fake_ollama), \
            mock.patch.object(agent, "_chat_openai", side_effect=fake_openai), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.apiinfo, "index_brief", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run(task, provider="ollama", **run_kwargs)
    return final, calls, buf.getvalue()


class TestAgentFallback(unittest.TestCase):
    """agent.run 主循环回落：每任务一次、防乒乓、推理类不回落。"""

    def test_conn_refused_falls_back_once_with_notice(self):
        final, calls, out = _run_ollama_task(
            [("完成了", [], None)], urllib.error.URLError(ConnectionRefusedError()))
        self.assertEqual(NOTICE + "完成了", final)
        self.assertEqual({"ollama": 1, "openai": 1}, calls)
        self.assertIn("回落 OpenAI 通道", out)

    def test_fallback_locks_openai_for_later_rounds(self):
        """回落后整任务锁定 openai 通道：第 2 轮不再回头试 ollama（防乒乓）。"""
        final, calls, out = _run_ollama_task([
            _tool_call("enable_tools", {"groups": ["memory"]}),
            ("查完了", [], None),
        ], urllib.error.URLError("refused"))
        self.assertEqual(NOTICE + "查完了", final)
        self.assertEqual(1, calls["ollama"], "回落后不得再试本地")
        self.assertEqual(2, calls["openai"])

    def test_inference_error_no_fallback(self):
        """HTTP 500（推理类）：不回落；5xx 可重试 → G1 重试全压在 ollama 上，openai 零调用。"""
        exc = urllib.error.HTTPError("http://127.0.0.1:11434/api/chat", 500, "err", {}, None)
        final, calls, out = _run_ollama_task([("完成了", [], None)], exc)
        self.assertEqual("大模型接口错误 HTTP 500", final)
        self.assertFalse(final.startswith(NOTICE), "推理类错误不得回落")
        self.assertEqual(0, calls["openai"])
        self.assertEqual(4, calls["ollama"], "1 次首发 + 3 次 G1 退避重试")

    def test_openai_also_failing_no_second_level_fallback(self):
        """回落一次后云端也连不上：G1 重试名额全给云端（不再回头试 ollama），如实报错。"""
        final, calls, out = _run_ollama_task(
            [urllib.error.URLError("cloud down")], urllib.error.URLError("refused"))
        self.assertTrue(final.startswith(NOTICE), "回落发生过，报错也应带告知前缀：%s" % final)
        self.assertIn("大模型请求失败", final)
        self.assertEqual(1, calls["ollama"], "回落锁定后不得再试本地（防乒乓）")
        self.assertEqual(4, calls["openai"], "1 次回落首发 + 3 次 G1 退避重试")


if __name__ == "__main__":
    unittest.main()
