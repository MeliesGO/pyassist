# test_agent_wave1.py —— agent 引擎改进第一波用例（G1 重试退避 / G5 计划收尾核验 / G7 错误契约 / G8 持久指令）。
# 打桩方式照 test_agent_truncation.py：mock.patch.object 桩 _chat_openai/_load_skills/memdb/apiinfo/mcpc，
# seen 列表捕获每轮 messages 断言注入内容；time.sleep 桩掉不走真实退避等待。
import io
import json
import os
import sys
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, workspace  # noqa: E402


def _http(code):
    return urllib.error.HTTPError("http://x/v1/chat/completions", code, "err %d" % code, {}, None)


def _run_with_chat(scripted):
    """跑 agent.run：scripted=[chat 返回值或异常...]，返回 (final, seen_messages_per_call, stdout)。"""
    seen = []
    calls = {"n": 0}

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append([dict(m) for m in messages])
        item = scripted[calls["n"]]
        calls["n"] += 1
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep") as sleep:
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务")
    return final, seen, buf.getvalue(), calls["n"], sleep


class TestG1ChatRetry(unittest.TestCase):
    """G1：429/5xx/URLError/超时退避重试（2s→8s→20s，最多 3 次）；4xx 不重试。"""

    def test_500_then_success_recovers(self):
        final, seen, out, n, sleep = _run_with_chat([_http(500), ("恢复了", [], None)])
        self.assertEqual("恢复了", final)
        self.assertEqual(2, n)
        sleep.assert_called_once_with(2)
        self.assertIn("重试（第 1/3 次）", out)

    def test_urlerror_then_success_recovers(self):
        final, seen, out, n, sleep = _run_with_chat(
            [urllib.error.URLError("timed out"), ("好了", [], None)])
        self.assertEqual("好了", final)
        self.assertEqual(2, n)

    def test_400_not_retried(self):
        final, seen, out, n, sleep = _run_with_chat([_http(400)])
        self.assertIn("HTTP 400", final)
        self.assertEqual(1, n, "4xx 不得重试")
        sleep.assert_not_called()

    def test_retry_exhausted_reports_error(self):
        final, seen, out, n, sleep = _run_with_chat([_http(500)] * 4)
        self.assertIn("HTTP 500", final)
        self.assertEqual(4, n, "1 次首发 + 3 次重试")
        self.assertEqual([mock.call(2), mock.call(8), mock.call(20)], sleep.call_args_list)

    def test_429_retried(self):
        final, seen, out, n, sleep = _run_with_chat([_http(429), ("限流过了", [], None)])
        self.assertEqual("限流过了", final)
        self.assertEqual(2, n)


def _plan_call(steps):
    return ("", [{"id": "c1", "name": "update_plan",
                  "args_str": json.dumps({"steps": steps}, ensure_ascii=False)}], None)


def _ws_file(rel, content="x"):
    """测试工作区落真实文件（S3 证据机检：路径形态 evidence 查沙箱内存在性）。
    HOME 是全套件进程共享的（各模块 import 时覆盖）——登记 _WS_CREATED 由 tearDown 清理，
    别把状态漏给后排测试（test_capability 等工作区指纹用例对目录出现敏感；勿用 scripts/ 路径）。"""
    p = os.path.join(os.environ["HOME"], "workspace", rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        f.write(content)
    _WS_CREATED.append(p)


_WS_CREATED = []


def _ws_cleanup():
    for p in _WS_CREATED:
        try:
            os.remove(p)
        except OSError:
            pass
    del _WS_CREATED[:]


class TestG5PlanWrapCheck(unittest.TestCase):
    """G5：计划有未完成步骤时模型停手 → 注入提示继续；拦满 2 次放行收尾。"""

    def tearDown(self):
        agent._set_plan(None)
        _ws_cleanup()

    def test_pending_plan_blocks_wrapup(self):
        _ws_file("out/100.py", "print(1)")   # 证据机检：路径形态 evidence 需真实存在
        final, seen, out, n, sleep = _run_with_chat([
            _plan_call([{"text": "写代码", "status": "done", "evidence": "out/100.py"},
                        {"text": "试跑验证", "status": "pending"}]),
            ("做完了", [], None),          # 停手 → 应被拦下
            _plan_call([{"text": "写代码", "status": "done", "evidence": "out/100.py"},
                        {"text": "试跑验证", "status": "done", "evidence": "logId=100 试跑输出 ok"}]),
            ("全部完成", [], None),
        ])
        self.assertEqual("全部完成", final)
        self.assertEqual(4, n)
        # 第 3 次调 LLM 的上下文里必须带着收尾拦截提示
        third = seen[2]
        hints = [m["content"] for m in third if m.get("role") == "system" and "未完成" in str(m.get("content"))]
        self.assertTrue(hints, "应注入计划未完成提示")
        self.assertIn("试跑验证", hints[0])
        self.assertIn("拦下收尾（第 1/2 次）", out)

    def test_wrapup_allowed_after_two_blocks(self):
        final, seen, out, n, sleep = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "pending"}]),
            ("收尾一", [], None),          # 拦第 1 次
            ("收尾二", [], None),          # 拦第 2 次
            ("收尾三", [], None),          # 拦满 → 注最后通牒，再让模型答一轮
            ("真的收尾", [], None),         # 放行
        ])
        self.assertEqual("真的收尾", final)
        self.assertEqual(5, n)
        self.assertIn("第 2/2 次", out)
        self.assertIn("最后通牒", out)
        # 放行轮（第 5 次调 LLM）的上下文里必须带着最后通牒
        fifth = seen[4]
        self.assertTrue(any(m.get("role") == "system" and "最后通牒" in str(m.get("content"))
                            for m in fifth), "放行前必须已注入最后通牒")

    def test_done_plan_wraps_normally(self):
        _ws_file("out/result.json", "{}")   # 证据机检放行：文件真实存在
        final, seen, out, n, sleep = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "done", "evidence": "out/result.json"}]),
            ("收工", [], None),
        ])
        self.assertEqual("收工", final)
        self.assertEqual(2, n, "计划全 done 且有证据不得拦截")


class TestG7RecoverableContract(unittest.TestCase):
    """G7：_exec_tool 出口统一 recoverable；规则表分类正确。"""

    def test_rule_table_classification(self):
        cases = [
            ("工具参数不是合法 JSON", True),
            ("缺脚本 id", True),
            ("脚本文件不存在（id=9）", True),
            ("静态校验未通过：xx", True),
            ("连不上本地大模型：refused", True),
            ("请求超时", True),
            ("用户拒绝了本次操作（运行脚本）", False),
            ("用户此前已拒绝「运行脚本」，本任务内不再重复请求", False),
            ("确认通道不可用（无权限），操作未执行", False),
            ("重复调用熔断：同一工具+同一参数近期已调用 2 次", False),
            ("当前技能不允许使用工具「run_script」", False),
            ("某种没见过的错误", True),   # 未知缺省可自愈
        ]
        for err, want in cases:
            r = agent._with_recoverable({"ok": False, "error": err})
            self.assertEqual(want, r["recoverable"], err)

    def test_success_result_untouched(self):
        r = agent._with_recoverable({"ok": True, "count": 3})
        self.assertNotIn("recoverable", r)

    def test_exec_tool_exits_annotated(self):
        # 白名单拦截 → False
        r = agent._exec_tool("run_script", "{}", allowed={"think"})
        self.assertFalse(r["ok"])
        self.assertFalse(r["recoverable"])
        # 参数 JSON 坏 → True
        r = agent._exec_tool("think", "{broken")
        self.assertFalse(r["ok"])
        self.assertTrue(r["recoverable"])
        # 未知工具 → True
        r = agent._exec_tool("not_a_tool", "{}")
        self.assertFalse(r["ok"])
        self.assertTrue(r["recoverable"])
        # 目标不存在（纯 Python 工具，不碰 bridge）→ True
        r = agent._exec_tool("read_skill", json.dumps({"name": "不存在的技能"}))
        self.assertFalse(r["ok"])
        self.assertTrue(r["recoverable"])
        # 用户拒绝 → False（桩掉确认闸，不碰 popup）
        with mock.patch.object(agent, "_confirm_dangerous",
                               return_value={"ok": False, "error": "用户拒绝了本次操作（运行脚本）"}):
            r = agent._exec_tool("run_script", '{"id": 1}')
        self.assertFalse(r["ok"])
        self.assertFalse(r["recoverable"])


class TestG6EditSelfHeal(unittest.TestCase):
    """G6：edit_file 锚点失败附 difflib 相似片段+行号；不唯一附各次行号。"""

    def setUp(self):
        ws = os.path.join(os.environ["HOME"], "workspace")
        os.makedirs(ws, exist_ok=True)
        with open(os.path.join(ws, "demo.py"), "w", encoding="utf-8") as f:
            f.write("import time\n\ndef main():\n    print('hello world')\n    time.sleep(1)\n\n"
                    "def helper():\n    return 42\n")

    def test_missing_anchor_suggests_similar_with_lineno(self):
        r = workspace.edit_file("demo.py", "def main():\n    print('hello wurld')", "x")
        self.assertFalse(r["ok"])
        self.assertIn("最相似的片段", r["error"])
        self.assertIn("第 3 行", r["error"])
        self.assertEqual(3, r["similar"][0]["line"])
        self.assertIn("hello world", r["similar"][0]["text"])
        self.assertLessEqual(len(r["similar"]), 3)

    def test_duplicate_anchor_reports_line_numbers(self):
        with open(os.path.join(os.environ["HOME"], "workspace", "dup.py"), "w", encoding="utf-8") as f:
            f.write("x = 1\ny = 2\nx = 1\n")
        r = workspace.edit_file("dup.py", "x = 1", "x = 9")
        self.assertFalse(r["ok"])
        self.assertEqual(2, r["occurrences"])
        self.assertEqual([1, 3], r["lines"])
        self.assertIn("第 1、3 行", r["error"])


class TestG8PersistentInstructions(unittest.TestCase):
    """G8：<工作区根>/AGENT.md 存在注入 system（截 2000）；缺失不注入。"""

    def setUp(self):
        self.ws = os.path.join(os.environ["HOME"], "workspace")
        os.makedirs(self.ws, exist_ok=True)
        self.md = os.path.join(self.ws, "AGENT.md")

    def tearDown(self):
        if os.path.exists(self.md):
            os.remove(self.md)

    def _injected_texts(self, seen):
        return [str(m.get("content")) for m in seen[0] if m.get("role") == "system"]

    def test_injected_when_present(self):
        with open(self.md, "w", encoding="utf-8") as f:
            f.write("回复一律用文言文；禁止装 pip 包。")
        final, seen, out, n, sleep = _run_with_chat([("好", [], None)])
        texts = self._injected_texts(seen)
        hits = [t for t in texts if "用户持久指令" in t]
        self.assertTrue(hits, "AGENT.md 应注入 system")
        self.assertIn("回复一律用文言文", hits[0])
        self.assertIn("持久指令注入", out)

    def test_not_injected_when_missing(self):
        final, seen, out, n, sleep = _run_with_chat([("好", [], None)])
        self.assertFalse(any("用户持久指令" in t for t in self._injected_texts(seen)))

    def test_truncated_at_2000(self):
        with open(self.md, "w", encoding="utf-8") as f:
            f.write("规则" * 2000)
        final, seen, out, n, sleep = _run_with_chat([("好", [], None)])
        hit = [t for t in self._injected_texts(seen) if "用户持久指令" in t][0]
        body = hit.split("\n", 1)[1]
        self.assertEqual(2000, len(body))


if __name__ == "__main__":
    unittest.main()
