# test_critic.py —— 主动开口审稿员（心智层 S3）契约测试。
# mock LLM 三态（改写通过/审掉/异常 fail-open）+ 超时桩 + 非 JSON 输出容错 + 路由。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestCritic(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="critic_")
        os.environ["HOME"] = self.tmp
        import sys as _s
        for m in list(_s.modules):
            if any(m.endswith(x) for x in ("critic", "openai_llm", "ollama_llm", "mimo_tts", "store")):
                del _s.modules[m]
        from pyext import critic
        self.critic = critic
        self._orig_chat = critic._chat
        self.calls = []

    def tearDown(self):
        self.critic._chat = self._orig_chat

    def _mock_chat(self, reply=None, error=None):
        def fake(messages, cfg, timeout):
            self.calls.append({"messages": messages, "cfg": cfg, "timeout": timeout})
            if error is not None:
                raise error
            return reply
        self.critic._chat = fake

    # ─── 三态 ───

    def test_rewrite_pass(self):
        self._mock_chat(reply='{"speak": true, "text": "改写后的口吻"}')
        r = self.critic.review("report", "模板原文", situation_line="在家", spoken_today=["morning"])
        self.assertTrue(r["speak"])
        self.assertEqual("改写后的口吻", r["text"])

    def test_rejected(self):
        self._mock_chat(reply='{"speak": false, "text": ""}')
        r = self.critic.review("report", "模板原文")
        self.assertFalse(r["speak"])

    def test_exception_fail_open(self):
        self._mock_chat(error=RuntimeError("connection reset"))
        r = self.critic.review("report", "模板原文")
        self.assertTrue(r["speak"], "异常必须 fail-open")
        self.assertEqual("模板原文", r["text"], "fail-open 回落模板原文")

    def test_timeout_fail_open(self):
        import socket
        self._mock_chat(error=socket.timeout("timed out"))
        r = self.critic.review("report", "模板原文", timeout=8)
        self.assertTrue(r["speak"])
        self.assertEqual("模板原文", r["text"])
        self.assertEqual(8, self.calls[0]["timeout"], "8s 超时必须透传到调用层")

    # ─── 输出容错 ───

    def test_non_json_fail_open(self):
        self._mock_chat(reply="我觉得这条消息挺好的，发吧")
        r = self.critic.review("report", "模板原文")
        self.assertTrue(r["speak"], "非 JSON 输出必须 fail-open")
        self.assertEqual("模板原文", r["text"])

    def test_json_fence_ok(self):
        self._mock_chat(reply='```json\n{"speak": true, "text": "围栏内改写"}\n```')
        r = self.critic.review("report", "模板原文")
        self.assertTrue(r["speak"])
        self.assertEqual("围栏内改写", r["text"])

    def test_speak_true_empty_text_falls_back_to_body(self):
        self._mock_chat(reply='{"speak": true}')
        r = self.critic.review("report", "模板原文")
        self.assertTrue(r["speak"])
        self.assertEqual("模板原文", r["text"])

    def test_empty_body_pass_through(self):
        r = self.critic.review("report", "")
        self.assertTrue(r["speak"])
        self.assertEqual("", r["text"])
        self.assertEqual([], self.calls, "空文案不应发起 LLM 调用")

    # ─── prompt 与路由 ───

    def test_prompt_within_10_lines(self):
        self._mock_chat(reply='{"speak": true, "text": "ok"}')
        self.critic.review("report", "正文", situation_line="在家；充电中",
                           spoken_today=["morning", "evening"], rapport_stage="认识")
        user = self.calls[0]["messages"][-1]["content"]
        self.assertLessEqual(len(user.splitlines()), 10, "输入 prompt 须 ≤10 行")
        self.assertIn("report", user)
        self.assertIn("正文", user)
        self.assertIn("在家", user)
        self.assertIn("morning", user)
        self.assertIn("认识", user)

    def test_provider_routing(self):
        routed = []

        def fake_openai(messages, cfg, timeout):
            routed.append("openai")
            return '{"speak": true, "text": "x"}'

        def fake_ollama(messages, cfg, timeout):
            routed.append("ollama")
            return '{"speak": true, "text": "y"}'

        orig_o, orig_l = self.critic._chat_openai, self.critic._chat_ollama
        self.critic._chat_openai, self.critic._chat_ollama = fake_openai, fake_ollama
        try:
            self.critic._chat([], {"llm_provider": "ollama"}, 8)
            self.critic._chat([], {}, 8)
            self.critic._chat([], {"llm_provider": "mimo"}, 8)  # 旧值归一 openai
        finally:
            self.critic._chat_openai, self.critic._chat_ollama = orig_o, orig_l
        self.assertEqual(["ollama", "openai", "openai"], routed)


if __name__ == "__main__":
    unittest.main()
