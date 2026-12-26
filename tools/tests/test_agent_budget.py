# test_agent_budget.py —— run() 轮次/token 软预算兜底用例（防失控空转烧 token）。
# 背景：默认不限轮次，模型每轮换不同工具就能以「在推进」表象空转到 30 分钟强杀；
# _estimate_tokens 此前只用于 G4 压缩不用于止损。修复（软预算，不硬砍）：
#   - max_rounds 语义整合：None/0=不限（默认，行为不变）；>0 时维持既有「做到这里」拦截语义
#   - token_budget（None/0=不限；解析链 显式参数 > store 键 agent_token_budget > 0）：
#     主循环每轮调 LLM 前按 _estimate_tokens 记账估算累计，下轮循环顶检查超预算 → 不再调
#     LLM，走既有收尾路径（_capture_experience 沉淀 + 最终回复如实告知「已达到 token 预算」）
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


def _tool_call(name, args):
    return ("", [{"id": "c1", "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


def _run(scripted, task="测试任务", **run_kwargs):
    """跑 agent.run（mock-LLM 剧本），返回 (final, llm_calls, stdout)。"""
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
            final = agent.run(task, **run_kwargs)
    return final, len(seen), buf.getvalue()


class TestTokenBudgetResolve(unittest.TestCase):
    """解析链：显式参数 > store 键 agent_token_budget > 内置默认 0（不限）。"""

    def test_default_unlimited(self):
        self.assertEqual(0, agent._token_budget())
        self.assertEqual(0, agent._token_budget(None))
        self.assertEqual(0, agent._token_budget(0))

    def test_explicit_wins(self):
        self.assertEqual(1234, agent._token_budget(1234))
        with mock.patch("pyext.store.get", return_value=9999):
            self.assertEqual(1234, agent._token_budget(1234), "显式参数必须压 store 键")

    def test_store_key(self):
        with mock.patch("pyext.store.get", return_value=45000):
            self.assertEqual(45000, agent._token_budget())
        with mock.patch("pyext.store.get", return_value=0):
            self.assertEqual(0, agent._token_budget())

    def test_bad_values_fall_back(self):
        with mock.patch("pyext.store.get", return_value="垃圾"):
            self.assertEqual(0, agent._token_budget())
        self.assertEqual(0, agent._token_budget("垃圾"))


class TestMaxRoundsCap(unittest.TestCase):
    """显式 max_rounds：维持既有拦截语义（「处理步骤有点多」收尾），0 视为不限。"""

    def test_rounds_cap_stops_llm_and_wraps(self):
        scripted = [_tool_call("think", {"thought": "h"})] * 10
        final, calls, out = _run(scripted, max_rounds=2)
        self.assertEqual(2, calls, "max_rounds=2 → 恰好 2 次 LLM 调用后停")
        self.assertIn("处理步骤有点多", final)

    def test_zero_means_unlimited(self):
        scripted = [_tool_call("think", {"thought": "h"}), ("完", [], None)]
        final, calls, out = _run(scripted, max_rounds=0)
        self.assertEqual("完", final)
        self.assertEqual(2, calls, "max_rounds=0 必须等同默认不限（防回归）")

    def test_default_unlimited(self):
        scripted = [_tool_call("think", {"thought": "h"}), ("完", [], None)]
        final, calls, out = _run(scripted)
        self.assertEqual("完", final)
        self.assertEqual(2, calls)


class TestTokenBudgetStop(unittest.TestCase):
    """token 软预算：超预算不再调 LLM，走既有收尾路径且回复含预算告知。"""

    def test_budget_hit_stops_and_notifies(self):
        # SYSTEM_PROMPT+注入 ≈ 800+ 估算 token：budget=1 → 第 1 轮记账后第 2 轮循环顶拦截
        scripted = [_tool_call("think", {"thought": "h"})] * 10
        final, calls, out = _run(scripted, token_budget=1)
        self.assertEqual(1, calls, "预算命中后不得再调 LLM")
        self.assertIn("已达到 token 预算", final, "收尾回复必须如实告知预算")
        self.assertIn("做到这里", final)

    def test_budget_via_store_key(self):
        scripted = [_tool_call("think", {"thought": "h"})] * 10
        with mock.patch("pyext.store.get", return_value=1):
            final, calls, out = _run(scripted)
        self.assertEqual(1, calls)
        self.assertIn("已达到 token 预算", final)

    def test_no_budget_by_default(self):
        # 默认无预算：多轮工具循环照常跑完（防回归——软预算默认不得改变任何行为）
        scripted = [_tool_call("think", {"thought": "h"})] * 3 + [("完", [], None)]
        final, calls, out = _run(scripted)
        self.assertEqual("完", final)
        self.assertEqual(4, calls)

    def test_budget_records_experience(self):
        scripted = [_tool_call("think", {"thought": "h"})] * 10
        with mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
                mock.patch.object(agent.time, "sleep"):
            mdb.return_value.recall.return_value = []
            with redirect_stdout(io.StringIO()):
                agent.run("测试任务", token_budget=1)
            mdb.return_value.remember.assert_called_once()
            meta = mdb.return_value.remember.call_args[0][2]
            self.assertFalse(meta["completed"], "预算触发收尾=未完成形态沉淀（与既有拦截语义一致）")


if __name__ == "__main__":
    unittest.main()
