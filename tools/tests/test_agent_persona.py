# test_agent_persona.py —— 人格卡注入链（agent.run 的 persona_name/persona_prompt）：
# 人格块插在系统提示最前（messages[0]，SYSTEM_PROMPT 退居 [1] 且本体不动）、纪律句在场、
# 空 persona 消息链与旧版完全一致。打桩形态照 test_agent_cot.py（fake_chat 捕获 messages）。
import io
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


def _run_with_persona(**run_kwargs):
    """跑 agent.run 并捕获首轮 messages（fake_chat 一轮直接回最终文本，无工具调用）。
    返回 (final, seen, stdout)；seen=[首轮 messages 快照]。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append([dict(m) for m in messages])
        return "好的", [], None

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue()


class TestPersonaInjection(unittest.TestCase):
    """人格块形态：最前 + 角色行 + 纪律声明 + SYSTEM_PROMPT 本体不动。"""

    def test_persona_block_before_system_prompt(self):
        final, seen, out = _run_with_persona(persona_name="伊迪丝", persona_prompt="活泼开朗的邻家女孩助手")
        self.assertEqual("好的", final)
        msgs = seen[0]
        # 人格块在系统提示最前
        self.assertEqual("system", msgs[0]["role"])
        self.assertTrue(msgs[0]["content"].startswith("你扮演的角色是 伊迪丝：活泼开朗的邻家女孩助手"))
        # 纪律句在场（工具使用纪律/输出协议优先级更高）
        self.assertIn("人格只影响语气与风格，工具使用纪律/输出协议优先级始终更高", msgs[0]["content"])
        # SYSTEM_PROMPT 退居其后且本体不动
        self.assertEqual("system", msgs[1]["role"])
        self.assertEqual(agent.SYSTEM_PROMPT, msgs[1]["content"])
        self.assertIn("人格注入", out)

    def test_persona_block_without_name(self):
        # name 空串（assistant 空串不传的兜底）：块仍在场，不拼出悬空名字
        _, seen, _ = _run_with_persona(persona_name="", persona_prompt="冷静精确少废话")
        block = seen[0][0]["content"]
        self.assertTrue(block.startswith("你扮演的角色设定：冷静精确少废话"))
        self.assertIn("人格只影响语气与风格", block)

    def test_empty_persona_keeps_legacy_shape(self):
        # 缺省（旧调用方不带 persona 参数）→ 消息链与旧版完全一致
        _, seen, _ = _run_with_persona()
        self.assertEqual(agent.SYSTEM_PROMPT, seen[0][0]["content"])
        # 显式空串同效（dispatcher 读到空 personality 的极端形态）
        _, seen2, out2 = _run_with_persona(persona_name="", persona_prompt="")
        self.assertEqual(agent.SYSTEM_PROMPT, seen2[0][0]["content"])
        self.assertNotIn("人格注入", out2)
        # 只有 name 没有 prompt 同样不注入
        _, seen3, _ = _run_with_persona(persona_name="伊迪丝", persona_prompt="")
        self.assertEqual(agent.SYSTEM_PROMPT, seen3[0][0]["content"])


if __name__ == "__main__":
    unittest.main()
