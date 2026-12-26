# test_intent_contract.py —— 链路 C 意图归一化契约用例（docs/核心链路加固方案.md P0）。
# 覆盖：build_result 白名单/降级/multi 归一化（向量表驱动）、_extract_json 修复阶梯、
# extract_partial_response_text 流式前缀、build_messages prompt 结构。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import openai_llm  # noqa: E402

VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "intent_results.json")


class TestIntentVectors(unittest.TestCase):
    """向量表驱动：模型原始输出 → _extract_json → build_result → 期望归一化结果。
    改 prompt/契约时同步 vectors/intent_results.json。"""

    def test_vectors(self):
        with open(VECTORS, encoding="utf-8") as f:
            cases = json.load(f)
        self.assertGreaterEqual(len(cases), 10, "向量表至少 10 条，删用例要先想清楚")
        for case in cases:
            with self.subTest(case=case["name"]):
                parsed = openai_llm._extract_json(case["raw"])
                result = openai_llm.build_result(parsed, case["raw"])
                for key, want in case["expect"].items():
                    if key == "actions_intents":
                        got = [a.get("intent") for a in result["parameters"].get("actions", [])]
                        self.assertEqual(want, got)
                    elif key == "actions_count":
                        self.assertEqual(want, len(result["parameters"].get("actions", [])))
                    else:
                        self.assertEqual(want, result.get(key), "字段 %s" % key)


class TestBuildResult(unittest.TestCase):
    def test_fallback_echoes_raw_when_not_json(self):
        r = openai_llm.build_result(None, "今天天气不错，适合出门")
        self.assertEqual("unknown", r["intent"])
        self.assertEqual("今天天气不错，适合出门", r["response_text"])

    def test_fallback_empty_raw(self):
        r = openai_llm.build_result(None, "")
        self.assertEqual("没听懂，请再说一次", r["response_text"])

    def test_fallback_truncates_to_200(self):
        r = openai_llm.build_result(None, "x" * 500)
        self.assertEqual(200, len(r["response_text"]))

    def test_fallback_error_flag(self):
        r = openai_llm._fallback("大模型接口错误 HTTP 401", error=True)
        self.assertTrue(r["error"])
        r2 = openai_llm._fallback("闲聊")
        self.assertFalse(r2["error"])

    def test_script_id_none_passthrough(self):
        r = openai_llm.build_result({"intent": "run_script", "script_id": None, "response_text": "好"}, "")
        self.assertIsNone(r["script_id"])


class TestExtractJson(unittest.TestCase):
    def test_plain(self):
        self.assertEqual({"a": 1}, openai_llm._extract_json('{"a": 1}'))

    def test_no_braces(self):
        self.assertIsNone(openai_llm._extract_json("没有任何 JSON"))
        self.assertIsNone(openai_llm._extract_json(""))

    def test_tab_in_string_repaired(self):
        r = openai_llm._extract_json('{"a": "x\ty"}')
        self.assertEqual({"a": "x\ty"}, r)

    def test_carriage_return_dropped(self):
        r = openai_llm._extract_json('{"a": "x\r\ny"}')
        self.assertEqual({"a": "x\ny"}, r)

    def test_unrepairable_returns_none(self):
        self.assertIsNone(openai_llm._extract_json('{"a": 这是个鬼}'))


class TestPartialResponseText(unittest.TestCase):
    def test_no_key(self):
        self.assertIsNone(openai_llm.extract_partial_response_text('{"intent":"run'))

    def test_key_without_opening_quote(self):
        self.assertIsNone(openai_llm.extract_partial_response_text('{"response_text"'))

    def test_partial_value(self):
        self.assertEqual("好的，正", openai_llm.extract_partial_response_text('{"response_text":"好的，正'))

    def test_escapes_decoded(self):
        self.assertEqual("a\nb\\c", openai_llm.extract_partial_response_text('{"response_text":"a\\nb\\\\c"'))

    def test_trailing_half_escape_dropped(self):
        self.assertEqual("abc", openai_llm.extract_partial_response_text('{"response_text":"abc\\'))

    def test_closed_value(self):
        self.assertEqual("完成", openai_llm.extract_partial_response_text('{"response_text":"完成"}'))


class TestBuildMessages(unittest.TestCase):
    def test_script_line_with_param_marks(self):
        msgs = openai_llm.build_messages("跑", [
            {"id": 1, "name": "打卡", "params": [{"key": "place", "required": True}, {"key": "note"}]},
        ])
        self.assertIn("打卡(1)[参数:place*,note]", msgs[0]["content"])

    def test_empty_lists_show_wu(self):
        msgs = openai_llm.build_messages("跑", [])
        self.assertIn("脚本：无", msgs[0]["content"])
        self.assertIn("工作流：无", msgs[0]["content"])

    def test_roles_order_and_command_last(self):
        msgs = openai_llm.build_messages("现在几点", [], history=[{"user": "你好", "assistant": "你好呀"}])
        self.assertEqual("system", msgs[0]["role"])
        self.assertEqual("现在几点", msgs[-1]["content"])
        self.assertEqual("你好", msgs[1]["content"])

    def test_history_capped_at_5_turns(self):
        history = [{"user": "u%d" % i, "assistant": "a%d" % i} for i in range(8)]
        msgs = openai_llm.build_messages("跑", [], history=history)
        users = [m["content"] for m in msgs if m["role"] == "user"]
        self.assertNotIn("u0", users)
        self.assertNotIn("u2", users)
        self.assertIn("u3", users)

    def test_memory_and_screen_injected(self):
        msgs = openai_llm.build_messages("跑", [], memory=["用户喜欢跑步"], screen="设置页面")
        self.assertIn("用户喜欢跑步", msgs[0]["content"])
        self.assertIn("设置页面", msgs[0]["content"])

    def test_no_memory_no_extra_section(self):
        msgs = openai_llm.build_messages("跑", [])
        self.assertNotIn("长期记忆", msgs[0]["content"])
        self.assertNotIn("屏幕内容", msgs[0]["content"])

    def test_webapp_routes_to_agent_in_prompt(self):
        """webapp 请求必须路由 agent（create_webapp 工具在 agent 环路里），不得落 create_script。"""
        prompt = openai_llm.build_messages("做个 web app", [])[0]["content"]
        self.assertIn("WebApp", prompt)
        self.assertIn("→ agent", prompt)


if __name__ == "__main__":
    unittest.main()
