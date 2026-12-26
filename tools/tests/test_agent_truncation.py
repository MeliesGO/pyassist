# test_agent_truncation.py —— max_tokens 截断防护用例（agent/codegen 请求层）。
# 覆盖：max_tokens 进请求体（默认 16384 / 显式参数 / store 键 agent_max_tokens 覆盖）；
# finish_reason=length + 半截 tool args → TRUNCATED_LENGTH 纠偏信号（不执行半截写入）；
# length + 纯文本 → 尾部追加标注；args 恰好完整不误伤；run() 主循环把拆写纠偏指令回填给模型；
# codegen._chat 同样带 max_tokens 且 length 时给明确报错。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from mockchat import MockChatServer  # noqa: E402
from pyext import agent, codegen  # noqa: E402

MESSAGES = [{"role": "user", "content": "hi"}]


def _sse_tool_call(args_frags, finish="tool_calls", content_frags=None):
    """构造 SSE 帧序列：content 增量 + tool_calls 增量 + finish_reason 帧。"""
    chunks = []
    for frag in (content_frags or []):
        chunks.append({"choices": [{"delta": {"content": frag}}]})
    chunks.append({"choices": [{"delta": {"tool_calls": [
        {"index": 0, "id": "call_1", "function": {"name": "create_script", "arguments": args_frags[0]}}]}}]})
    for frag in args_frags[1:]:
        chunks.append({"choices": [{"delta": {"tool_calls": [
            {"index": 0, "function": {"arguments": frag}}]}}]})
    chunks.append({"choices": [{"delta": {}, "finish_reason": finish}]})
    return chunks


class TestMaxTokensInRequest(unittest.TestCase):
    """请求体必须显式带 max_tokens（不带会被服务端默认上限截断长代码）。"""

    def test_default_16384(self):
        with MockChatServer() as srv:
            agent._chat_openai(MESSAGES, "k", None, base_url=srv.base_url, model="m")
            self.assertEqual(16384, srv.requests[-1]["body"]["max_tokens"])

    def test_explicit_param_wins(self):
        with MockChatServer() as srv:
            agent._chat_openai(MESSAGES, "k", None, base_url=srv.base_url, model="m",
                               max_tokens=8192)
            self.assertEqual(8192, srv.requests[-1]["body"]["max_tokens"])

    def test_store_key_override(self):
        with MockChatServer() as srv:
            with mock.patch("pyext.store.get", return_value=32000):
                agent._chat_openai(MESSAGES, "k", None, base_url=srv.base_url, model="m")
            self.assertEqual(32000, srv.requests[-1]["body"]["max_tokens"])

    def test_codegen_chat_sends_max_tokens(self):
        with MockChatServer() as srv:
            codegen._chat(MESSAGES, "openai", "k", None, None,
                          openai_base_url=srv.base_url, openai_model="m")
            self.assertEqual(16384, srv.requests[-1]["body"]["max_tokens"])


class TestTruncatedStream(unittest.TestCase):
    """finish_reason=length 的三种形态：断 args 纠偏 / 纯文本标注 / 完整 args 放行。"""

    def test_broken_tool_args_returns_retry_signal(self):
        with MockChatServer() as srv:
            srv.sse_chunks = _sse_tool_call(
                ['{"name": "测试", "code": "print(1)\\nprint(2)', '  # 被拦腰截'], finish="length")
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(content)
            self.assertTrue(err.startswith(agent.TRUNC_ERR_PREFIX), err)
            self.assertIn("16384", err)
            # 半截调用原样带回（id/名可用于回填纠偏 tool 结果），绝不执行
            self.assertEqual(1, len(calls))
            self.assertEqual("create_script", calls[0]["name"])
            self.assertIn("被拦腰截", calls[0]["args_str"])

    def test_truncated_plain_content_annotated(self):
        with MockChatServer() as srv:
            srv.sse_chunks = [
                {"choices": [{"delta": {"content": "这是一段很长的回答"}}]},
                {"choices": [{"delta": {}, "finish_reason": "length"}]},
            ]
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(err)
            self.assertEqual([], calls)
            self.assertIn("这是一段很长的回答", content)
            self.assertIn("输出已达 max_tokens 上限", content)

    def test_complete_args_despite_length_passes(self):
        """截断帧但 args 恰好是完整 JSON（边界落在末尾）：不误伤，正常返回调用。"""
        with MockChatServer() as srv:
            srv.sse_chunks = _sse_tool_call(
                ['{"name": "x", "code": "print(1)"}'], finish="length")
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(err)
            self.assertEqual(1, len(calls))
            self.assertEqual({"name": "x", "code": "print(1)"}, json.loads(calls[0]["args_str"]))

    def test_normal_finish_no_side_effect(self):
        with MockChatServer() as srv:
            srv.sse_chunks = _sse_tool_call(['{"name": "x", "code": "print(1)"}'])
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(err)
            self.assertEqual(1, len(calls))


class TestRunLoopCorrectionFeedback(unittest.TestCase):
    """run() 主循环：TRUNCATED_LENGTH 不终结任务、不执行半截调用，拆写纠偏指令作为 tool 结果回填。"""

    def test_truncation_fed_back_and_recovered(self):
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append([dict(m) for m in messages])
            if len(seen) == 1:
                return None, [{"id": "c1", "name": "create_script",
                               "args_str": '{"name": "x", "code": "prin'}], "TRUNCATED_LENGTH:16384"
            return "已拆成两次写入，脚本创建完成", [], None

        with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})):
            mdb.return_value.recall.return_value = []
            buf = io.StringIO()
            with redirect_stdout(buf):
                final = agent.run("写个长脚本")
        self.assertEqual("已拆成两次写入，脚本创建完成", final)
        self.assertEqual(2, len(seen), "纠偏后应再调一次 LLM")
        second = seen[1]
        # assistant 回填了未执行的 tool_calls，随后 tool 结果带截断纠偏指令
        assistant_msgs = [m for m in second if m.get("role") == "assistant" and m.get("tool_calls")]
        self.assertTrue(assistant_msgs)
        tool_msgs = [m for m in second if m.get("role") == "tool"]
        self.assertEqual(1, len(tool_msgs))
        payload = json.loads(tool_msgs[0]["content"])
        self.assertFalse(payload["ok"])
        self.assertIn("max_tokens", payload["error"])
        self.assertIn("拆成多次工具调用", payload["error"])
        self.assertEqual("c1", tool_msgs[0]["tool_call_id"])
        # 半截调用绝未进入执行面
        self.assertNotIn("工具调用 create_script", buf.getvalue())


def _run_scripted(scripted):
    """跑 agent.run：scripted=[(content, calls, err) 或 Exception...]；返回 (final, 每轮 messages, stdout)。
    打桩方式照 test_agent_wave2.py：桩 _chat_openai/_load_skills/memdb/apiinfo/mcpc + time.sleep。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append([dict(m) for m in messages])
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务")
    return final, seen, buf.getvalue()


_TRUNC_CALL = {"id": "c1", "name": "create_script", "args_str": '{"name": "x", "code": "prin'}


class TestEmptyCompletion(unittest.TestCase):
    """P0-1 请求层：空 completion 三分支——length+空回纠偏信号 / 纯空抛可重试异常 /
    空文本+工具调用正常放行（模型显式选择干活，不是异常）。"""

    def test_length_with_empty_output_returns_retry_signal(self):
        with MockChatServer() as srv:
            srv.sse_chunks = [{"choices": [{"delta": {}, "finish_reason": "length"}]}]
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(content)
            self.assertEqual([], calls)
            self.assertTrue(err.startswith(agent.TRUNC_ERR_PREFIX), err)
            self.assertIn("16384", err)

    def test_plain_empty_completion_raises_retryable(self):
        # finish_reason=stop / content_filter / 无 finish 帧：200 但零输出一律抛 EmptyCompletionError
        variants = [
            [{"choices": [{"delta": {}, "finish_reason": "stop"}]}],
            [{"choices": [{"delta": {}, "finish_reason": "content_filter"}]}],
            [{"choices": [{"delta": {}}]}],
        ]
        for chunks in variants:
            with MockChatServer() as srv:
                srv.sse_chunks = chunks
                with self.assertRaises(agent.EmptyCompletionError) as cm:
                    agent._chat_openai(MESSAGES, "k", None, base_url=srv.base_url, model="m")
                self.assertIn("空响应", str(cm.exception))

    def test_empty_text_with_tool_calls_passes(self):
        """正常空文本：无正文但有工具调用 = 模型显式选择调工具，不是空 completion 异常。"""
        with MockChatServer() as srv:
            srv.sse_chunks = _sse_tool_call(['{"name": "x", "code": "print(1)"}'])
            content, calls, err = agent._chat_openai(MESSAGES, "k", None,
                                                     base_url=srv.base_url, model="m")
            self.assertIsNone(err)
            self.assertEqual("", content)
            self.assertEqual(1, len(calls))

    def test_empty_completion_retryable_in_g1(self):
        self.assertTrue(agent._llm_retryable(agent.EmptyCompletionError("x")))
        attempts = [0]

        def boom():
            attempts[0] += 1
            raise agent.EmptyCompletionError("空")

        with mock.patch.object(agent.time, "sleep"):
            with self.assertRaises(agent.EmptyCompletionError):
                agent._chat_with_retry(boom)
        self.assertEqual(1 + len(agent._RETRY_DELAYS), attempts[0], "G1 必须按退避节奏重试 3 次")

    def test_empty_completion_recovers_on_retry(self):
        attempts = [0]

        def flaky():
            attempts[0] += 1
            if attempts[0] < 3:
                raise agent.EmptyCompletionError("空")
            return "正常回答", [], None

        with mock.patch.object(agent.time, "sleep"):
            content, calls, err = agent._chat_with_retry(flaky)
        self.assertEqual("正常回答", content)
        self.assertEqual(3, attempts[0])


class TestRunLoopEmptyCompletion(unittest.TestCase):
    """P0-1 主循环：空 completion 重试耗尽 → 如实报错收尾（绝无「完成了」幻觉成功）。"""

    def test_exhausted_retry_reports_honestly(self):
        scripted = [agent.EmptyCompletionError(
            "模型返回空响应（200 但无内容无工具调用，finish_reason=stop）")] * 10
        final, seen, out = _run_scripted(scripted)
        self.assertIn("大模型请求失败", final)
        self.assertIn("空响应", final)
        self.assertNotIn("完成了", final)
        self.assertEqual(4, len(seen), "1 次首发 + 3 次 G1 重试后必须如实收尾")

    def test_empty_text_final_round_no_fake_success(self):
        """极端残留路径：后端返回空文本收尾 → 如实说明状态不明（完成了 兜底文案已禁）。"""
        final, seen, out = _run_scripted([("", [], None)])
        self.assertNotEqual("完成了", final)
        self.assertIn("状态不明", final)


class TestRunLoopTruncStreak(unittest.TestCase):
    """P0-4 截断纠偏上限：连续 2 次纠偏未恢复，第 3 次如实收尾；正常一轮后计数清零。"""

    def test_third_consecutive_truncation_finalizes(self):
        scripted = [(None, [dict(_TRUNC_CALL)], "TRUNCATED_LENGTH:16384")] * 3
        scripted.append(AssertionError("不得发起第 4 次 LLM 调用"))
        final, seen, out = _run_scripted(scripted)
        self.assertEqual(3, len(seen), "第 3 次连续截断必须收尾，不再续跑")
        self.assertIn("截断", final)
        self.assertIn("拆分", final)
        self.assertNotIn("完成了", final)

    def test_streak_resets_after_normal_round(self):
        think_round = ("", [{"id": "t1", "name": "think", "args_str": '{"thought": "梳理"}'}], None)
        scripted = [
            (None, [dict(_TRUNC_CALL)], "TRUNCATED_LENGTH:16384"),   # streak 1
            think_round,                                             # 正常工具回合 → 清零
            (None, [dict(_TRUNC_CALL)], "TRUNCATED_LENGTH:16384"),   # streak 1（重计）
            (None, [dict(_TRUNC_CALL)], "TRUNCATED_LENGTH:16384"),   # streak 2：仍纠偏
            ("分段写入完成", [], None),
        ]
        final, seen, out = _run_scripted(scripted)
        self.assertEqual("分段写入完成", final)
        self.assertEqual(5, len(seen), "清零后重新计满 2 次仍应继续纠偏而非收尾")

    def test_length_empty_completion_corrected_without_tool_backfill(self):
        """length+空（无半截调用）：注系统提示要求压缩输出，不得伪造 assistant tool_calls/tool 结果。"""
        final, seen, out = _run_scripted([
            (None, [], "TRUNCATED_LENGTH:16384"),
            ("已压缩思考，直接给结论", [], None),
        ])
        self.assertEqual("已压缩思考，直接给结论", final)
        self.assertEqual(2, len(seen))
        second = seen[1]
        hits = [m for m in second
                if m.get("role") == "system" and "没有产生任何可见内容" in str(m.get("content"))]
        self.assertTrue(hits, "零输出截断必须注入压缩输出系统提示")
        self.assertFalse([m for m in second if m.get("role") == "assistant" and m.get("tool_calls")],
                         "无调用可回填时不得伪造 assistant tool_calls")
        self.assertFalse([m for m in second if m.get("role") == "tool"],
                         "无调用可回填时不得伪造 tool 结果")

    def test_single_truncation_correction_unaffected(self):
        """单次截断正常纠偏不收紧：纠偏一轮后恢复，计数不触发收尾。"""
        final, seen, out = _run_scripted([
            (None, [dict(_TRUNC_CALL)], "TRUNCATED_LENGTH:16384"),
            ("已拆成两次写入，脚本创建完成", [], None),
        ])
        self.assertEqual("已拆成两次写入，脚本创建完成", final)
        self.assertEqual(2, len(seen))


class _FakeResp:
    """post_chat 的 context manager 替身（非流式一次性响应）。"""

    def __init__(self, obj):
        self._obj = obj

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def read(self):
        return json.dumps(self._obj).encode("utf-8")


class TestCodegenTruncation(unittest.TestCase):
    def test_finish_length_gives_clear_error(self):
        payload = {"choices": [{"message": {"content": '{"name": "x", "code": "prin'},
                                "finish_reason": "length"}]}
        with mock.patch.object(codegen.openai_llm, "post_chat", return_value=_FakeResp(payload)):
            content, err = codegen._chat(MESSAGES, "openai", "k", None, None,
                                         openai_base_url="http://x/v1", openai_model="m")
        self.assertIsNone(content)
        self.assertIn("截断", err)
        self.assertIn("agent_max_tokens", err)


class _StreamResp:
    """_chat_openai 流式 post_chat 替身：产出一条 stop delta + [DONE]。"""

    LINES = [
        b'data: {"choices":[{"delta":{"content":"ok"},"index":0}]}\n',
        b'data: {"choices":[{"delta":{},"finish_reason":"stop","index":0}]}\n',
        b'data: [DONE]\n',
    ]

    def __enter__(self):
        return iter(self.LINES)

    def __exit__(self, *a):
        return False


class TestToolsPayloadContract(unittest.TestCase):
    """2026-09 普查 #4 修复：tools=None → 全局 TOOLS；tools=[] → 显式无工具面（连键都不发）。
    falsy 缺省链曾让「不传工具」变「传全部」（reflector 每失败任务白烧全量 schema）。"""

    def test_openai_empty_tools_omits_key_none_gives_global(self):
        seen = []

        def cap(url, payload, headers, timeout):
            seen.append(payload)
            return _StreamResp()
        with mock.patch.object(agent.openai_llm, "post_chat", side_effect=cap):
            agent._chat_openai([{"role": "user", "content": "hi"}], "k", None, tools=[])
            agent._chat_openai([{"role": "user", "content": "hi"}], "k", None)
        self.assertNotIn("tools", seen[0], "空表 = 无工具面（键都不发）")
        self.assertIs(seen[1]["tools"], agent.TOOLS, "None = 全局 TOOLS")

    def test_ollama_empty_tools_omits_key_none_gives_global(self):
        seen = []

        class _OResp:
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def read(self):
                return json.dumps({"message": {"content": "ok"}}).encode("utf-8")

        def cap(req, timeout):
            seen.append(json.loads(req.data.decode("utf-8")))
            return _OResp()
        with mock.patch.object(agent.urllib.request, "urlopen", side_effect=cap):
            agent._chat_ollama([{"role": "user", "content": "hi"}], None, "m", None, tools=[])
            agent._chat_ollama([{"role": "user", "content": "hi"}], None, "m", None)
        self.assertNotIn("tools", seen[0])
        self.assertEqual(seen[1]["tools"], agent.TOOLS)   # 经 JSON 往返，按等值不按身份


if __name__ == "__main__":
    unittest.main()
