# test_agent_cot.py —— agent 思维链路 P5 修复专项：预算/压缩纳入 tool_calls arguments、
# think 落盘 dspace.thoughts、D3 熔断提示去重堆积、同指纹熔断对 think/update_plan 豁免。
# 打桩方式照 test_agent_wave2.py：mock _chat_openai/_load_skills/memdb/apiinfo/mcpc/_exec_tool。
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

from pyext import agent  # noqa: E402
from pyext import dspace  # noqa: E402


def _run_with_chat(scripted, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err)...]；返回 (final, seen, stdout, ctx)。
    seen=[{"messages": [...], "tool_names": [...]}] 逐轮捕获。_exec_tool 桩返回值可控。"""
    seen = []
    exec_results = run_kwargs.pop("_exec_results", None)
    exec_calls = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append({
            "messages": [dict(m) for m in messages],
            "tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])],
        })
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    def fake_exec(name, args_str, allowed, ext):
        exec_calls.append(name)
        if exec_results is not None:
            return exec_results
        return {"ok": True}

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent, "_exec_tool", side_effect=fake_exec), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue(), exec_calls


def _tool_call(name, args):
    return ("", [{"id": "c1", "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


class TestBudgetCountsArguments(unittest.TestCase):
    """P5 修复：估算与压缩此前对 tool_calls.arguments 全盲（create_script 代码块/think
    思考原文只活在 arguments 里），长任务真实 token 无限膨胀而估算不动。"""

    def test_estimate_tokens_counts_arguments(self):
        msgs = [{"role": "assistant", "content": "短",
                 "tool_calls": [{"id": "t", "type": "function",
                                 "function": {"name": "create_script", "arguments": "x" * 1000}}]}]
        self.assertEqual(int((1 + 1000) * 0.8), agent._estimate_tokens(msgs))

    def test_compression_replaces_old_arguments(self):
        big_args = json.dumps({"code": "x" * 1000}, ensure_ascii=False)
        msgs = [
            {"role": "system", "content": "s"},
            {"role": "assistant", "content": "", "tool_calls": [
                {"id": "t1", "type": "function",
                 "function": {"name": "create_script", "arguments": big_args}}]},
            {"role": "tool", "tool_call_id": "t1", "content": json.dumps({"ok": True, "output": "done"})},
        ] + [{"role": "user", "content": "近 %d" % i} for i in range(12)]
        agent._compress_context(msgs, keep_last=12)
        tc = msgs[1]["tool_calls"][0]
        self.assertEqual(agent._ARGS_COMPRESSED, tc["function"]["arguments"])
        # id/name 保留——tool_call_id 配对不破坏，不会引发 API 400
        self.assertEqual("t1", tc["id"])
        self.assertEqual("create_script", tc["function"]["name"])
        # 短 tool 结果不压
        self.assertEqual(json.dumps({"ok": True, "output": "done"}), msgs[2]["content"])
        # 幂等：重压不变
        agent._compress_context(msgs, keep_last=12)
        self.assertEqual(agent._ARGS_COMPRESSED, tc["function"]["arguments"])

    def test_compression_keeps_recent_arguments(self):
        big_args = "y" * 1000
        msgs = [{"role": "user", "content": "u"}] + [
            {"role": "user", "content": "近 %d" % i} for i in range(10)]
        msgs.append({"role": "assistant", "content": "", "tool_calls": [
            {"id": "t9", "type": "function", "function": {"name": "ws_write", "arguments": big_args}}]})
        agent._compress_context(msgs, keep_last=12)
        self.assertEqual(big_args, msgs[-1]["tool_calls"][0]["function"]["arguments"],
                         "保留区内（最近 12 条）的参数原文不得压")


class TestThinkPersists(unittest.TestCase):
    """P5 修复：think 此前是 no-op（自称「已记录」实则哪里都不存）。现在落 dspace.thoughts。"""

    def test_think_appends_to_dspace_thoughts(self):
        with mock.patch.object(dspace, "append") as ap:
            _run_with_chat([
                _tool_call("think", {"thought": "第一步先抓页面，再提取正文"}),
                ("完成", [], None),
            ])
        ap.assert_called_once()
        space, data = ap.call_args[0][0], ap.call_args[0][1]
        self.assertEqual("thoughts", space)
        self.assertEqual("第一步先抓页面，再提取正文", data["text"])
        self.assertIn("task", data)
        self.assertFalse(data["delegate"])

    def test_think_without_thought_does_not_persist(self):
        with mock.patch.object(dspace, "append") as ap:
            _run_with_chat([_tool_call("think", {}), ("完成", [], None)])
        ap.assert_not_called()


class TestD3MessageDedup(unittest.TestCase):
    """P5 修复：D3「连续失败」system 提示注入前不移除旧条，反复失败时同文消息无限堆积。"""

    @classmethod
    def setUpClass(cls):
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def test_only_one_d3_message_after_repeat_failures(self):
        final, seen, stdout, _ = _run_with_chat(
            [_tool_call("list_scripts", {})] * 4 + [("完成", [], None)],
            _exec_results={"ok": False, "error": "故意失败"})
        last_msgs = seen[-1]["messages"]
        d3 = [m for m in last_msgs
              if str(m.get("content", "")).startswith("提示：工具已连续多轮失败")]
        self.assertEqual(1, len(d3), "反复失败后上下文里只应保留一条 D3 提示，实际 %d 条" % len(d3))


class TestBreakerExempt(unittest.TestCase):
    """P5 修复：同指纹熔断此前会误伤 think/update_plan 的合法重复调用。"""

    def test_think_repeated_calls_not_breaked(self):
        think = _tool_call("think", {"thought": "重复梳理思路"})
        final, seen, stdout, exec_calls = _run_with_chat(
            [think] * 3 + [("完成", [], None)])
        self.assertEqual(3, len(exec_calls), "think 同参重复 3 次都应执行（不熔断）")
        self.assertNotIn("重复调用熔断", stdout)

    def test_update_plan_repeated_calls_not_breaked(self):
        plan = _tool_call("update_plan", {"steps": [{"text": "步骤", "status": "pending"}]})
        final, seen, stdout, exec_calls = _run_with_chat(
            [plan] * 3 + [("完成", [], None)])
        self.assertEqual(3, len(exec_calls))
        self.assertNotIn("重复调用熔断", stdout)

    def test_plain_tool_repeated_calls_still_breaked(self):
        call = _tool_call("list_scripts", {})
        final, seen, stdout, exec_calls = _run_with_chat(
            [call] * 3 + [("完成", [], None)])
        # v2 结果感知：第 3 次仍执行（拿到结果才知无进展），回填结果被替换为熔断错误
        self.assertEqual(3, len(exec_calls), "普通工具第 3 次同结果调用回填熔断（执行后拦截）")
        self.assertIn("重复调用熔断", stdout)


if __name__ == "__main__":
    unittest.main()
