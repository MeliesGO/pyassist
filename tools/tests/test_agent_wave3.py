# test_agent_wave3.py —— agent 功能逻辑评审「第一波」用例：
# 项1 读/写截断契约：ws_read 分页信号进注册面、get_script 大脚本截断指引、
#     主循环 tool 结果 3000→8000 + 读类续读指引/执行类截断标记、run_script 静默截尾补 truncated；
# 项2 ws_search 检索面 + patch_script 块级锚点替换（唯一性/G6 相似反馈/codecheck 联动）；
# 项3 max_tokens 截断纠偏文案只含真实可达路径（骨架+补丁填充，禁虚构操作）；
# 项4 SYSTEM_PROMPT/工具描述/内置技能模板的工具名对账守卫（read_logs 幽灵清除；
#     S0 批 read_logs 落成真工具，守卫反转为「注册在案」正向断言）。
# 打桩方式照 test_agent_wave2.py；patch_script 桥面走 mock _bridge_tool（照 test_agent_stop.py）。
import io
import json
import os
import re
import sys
import tempfile
import types
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


def _run_with_chat(scripted, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err) 或异常...]；返回 (final, 每轮 messages, stdout)。"""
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
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue()


def _tool_call(name, args):
    return ("", [{"id": "c1", "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


def _fake_bridge(calls, script_code):
    """patch_script/get_script 桥桩：getScript 回 script_code，updateScript 记录并回 ok。"""
    def fake(method, *args):
        calls.append((method,) + args)
        if method == "getScript":
            return {"ok": True, "id": 7, "name": "s", "description": "d",
                    "folder": "", "code": script_code}
        if method == "updateScript":
            return {"ok": True, "id": args[0]}
        return {"ok": False, "error": "unexpected " + method}
    return fake


# ─── 项 2：patch_script / ws_search 注册与行为 ───

class TestPatchScriptRegistration(unittest.TestCase):
    """注册形态：script_author 组、子代理可写面、行动留痕（spec 钉死）。"""

    def test_group_and_delegate_and_journal(self):
        self.assertIn("patch_script", agent._TOOL_GROUPS["script_author"][1])
        self.assertIn("patch_script", agent._DELEGATE_WRITE_EXTRA)
        self.assertIn("patch_script", agent._JOURNAL_TOOLS)
        self.assertNotIn("patch_script", agent._DANGER_LEVEL, "与 update_script 同级 low 免确认")

    def test_ws_search_core_and_delegate_readonly(self):
        self.assertIn("ws_search", agent._CORE_TOOLS)
        self.assertIn("ws_search", agent._DELEGATE_TOOLS, "只读检索面子代理底座可用")
        self.assertNotIn("ws_search", agent._JOURNAL_TOOLS, "只读工具不留痕")


class TestPatchScriptBehavior(unittest.TestCase):
    """块级锚点替换：唯一性校验 / G6 相似片段反馈 / codecheck 对补丁后全文校验。"""

    CODE = "def calc_total(items):\n    total = 0\n    for it in items:\n        total += it\n    return total\n"

    def _patch(self, args, code=CODE):
        calls = []
        with mock.patch.object(agent, "_bridge_tool", side_effect=_fake_bridge(calls, code)):
            r = agent._ti_patch_script(args)
        return r, calls

    def test_unique_anchor_replaces_and_persists_full_text(self):
        r, calls = self._patch({"id": 7, "old_string": "    return total",
                                "new_string": "    return round(total, 2)"})
        self.assertTrue(r["ok"], r)
        upd = [c for c in calls if c[0] == "updateScript"]
        self.assertEqual(1, len(upd))
        self.assertIn("return round(total, 2)", upd[0][2], "落盘的必须是补丁后全文")
        self.assertIn("def calc_total", upd[0][2])
        self.assertIn("hint", r)

    def test_ambiguous_anchor_rejected_with_occurrences(self):
        code = "x = 1\ny = 1\nz = 1\n"
        r, calls = self._patch({"id": 7, "old_string": "= 1", "new_string": "= 2"}, code)
        self.assertFalse(r["ok"])
        self.assertEqual(3, r["occurrences"])
        self.assertIn("不唯一", r["error"])
        self.assertEqual([1, 2, 3], r["lines"])
        self.assertFalse([c for c in calls if c[0] == "updateScript"], "歧义补丁不得落盘")

    def test_not_found_gives_similar_chunks(self):
        r, calls = self._patch({"id": 7, "old_string": "def compute_total(items):",
                                "new_string": "def compute_total(items, tax=0):"})
        self.assertFalse(r["ok"])
        self.assertIn("未找到", r["error"])
        self.assertTrue(r.get("similar"), "G6 相似片段反馈必须给出")
        self.assertEqual(1, r["similar"][0]["line"])
        self.assertIn("calc_total", r["similar"][0]["text"])
        self.assertFalse([c for c in calls if c[0] == "updateScript"])

    def test_codecheck_blocks_broken_patch(self):
        r, calls = self._patch({"id": 7, "old_string": "def calc_total(items):",
                                "new_string": "def calc_total(items:"})
        self.assertFalse(r["ok"])
        self.assertIn("静态校验未通过", r["error"])
        self.assertIn("脚本未动", r["error"])
        self.assertFalse([c for c in calls if c[0] == "updateScript"], "校验不过不得落盘")

    def test_script_not_found_and_bad_id(self):
        calls = []
        with mock.patch.object(agent, "_bridge_tool",
                               side_effect=lambda m, *a: {"ok": False, "error": "脚本不存在 id=9"}):
            r = agent._ti_patch_script({"id": 9, "old_string": "a", "new_string": "b"})
        self.assertFalse(r["ok"])
        self.assertIn("不存在", r["error"])
        r2, _ = self._patch({"id": None, "old_string": "a", "new_string": "b"})
        self.assertFalse(r2["ok"])


# ─── 项 1：截断契约 ───

class TestGetScriptTruncation(unittest.TestCase):
    """get_script 大脚本：截断 + total_chars + 指引（不让模型以为读到了全文）。"""

    def test_big_code_truncated_with_guidance(self):
        code = "# head\n" + "x = 1\n" * 2000   # 远超 6000
        calls = []
        with mock.patch.object(agent, "_bridge_tool", side_effect=_fake_bridge(calls, code)):
            r = agent._ti_get_script({"id": 7})
        self.assertTrue(r["ok"])
        self.assertTrue(r["truncated"])
        self.assertEqual(len(code), r["total_chars"])
        self.assertEqual(agent._GET_SCRIPT_CHARS, len(r["code"]))
        self.assertIn("patch_script", r["note"])
        self.assertTrue(r["code"].startswith("# head"))
        # 键序守卫：code 必须殿后——主循环再裁一刀时 total_chars/truncated/note 保得住
        self.assertEqual("code", list(r.keys())[-1])

    def test_small_code_passes_through(self):
        code = "print('hi')\n"
        calls = []
        with mock.patch.object(agent, "_bridge_tool", side_effect=_fake_bridge(calls, code)):
            r = agent._ti_get_script({"id": 7})
        self.assertNotIn("truncated", r)
        self.assertEqual(code, r["code"])


class TestMainloopResultCap(unittest.TestCase):
    """主循环 tool 结果回填：8000 上限 + 读类续读指引 / 执行类截断标记。"""

    def _run_big_result(self, tool_name, payload):
        scripted = [_tool_call(tool_name, {"path": "x"}), ("完", [], None)]
        fake = lambda a: payload
        # allowed_tools=技能白名单预授权通道：跳过宿主环境不可用的弹窗确认（mid 工具）
        with mock.patch.dict(agent._DISPATCH, {tool_name: fake}):
            final, seen, out = _run_with_chat(scripted, allowed_tools={tool_name})
        tool_msgs = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertEqual(1, len(tool_msgs))
        return tool_msgs[0]["content"]

    def test_read_tool_gets_paging_guidance(self):
        big = {"ok": True, "total_lines": 9999, "has_more": True,
               "next_offset": 401, "content": "行\n" * 20000}
        content = self._run_big_result("ws_read", big)
        self.assertLessEqual(len(content), agent._TOOL_RESULT_CHARS + 150)
        self.assertIn("已截断", content)
        self.assertIn("offset", content[-150:], "读类截断必须给 offset 续读指引")

    def test_exec_tool_gets_truncation_marker(self):
        big = {"ok": True, "output": "数据\n" * 20000}
        content = self._run_big_result("run_script", big)
        self.assertLessEqual(len(content), agent._TOOL_RESULT_CHARS + 150)
        self.assertIn("输出已截断", content[-120:])
        self.assertNotIn("续读", content[-120:], "执行类不给读类指引")

    def test_small_result_untouched(self):
        scripted = [_tool_call("get_time", {}), ("完", [], None)]
        final, seen, out = _run_with_chat(scripted)
        tool_msgs = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertNotIn("已截断", tool_msgs[0]["content"])

    def test_budget_constant(self):
        self.assertEqual(8000, agent._TOOL_RESULT_CHARS)
        self.assertIn("ws_read", agent._READ_PAGE_TOOLS)
        self.assertIn("get_script", agent._READ_PAGE_TOOLS)


class TestRunScriptTruncatedMarker(unittest.TestCase):
    """run_script 静默截尾契约：大输出带 truncated 标记与剩余提示（评审项 7 收口）。"""

    def test_big_output_marked(self):
        scripts = os.path.join(os.environ["HOME"], "scripts")
        os.makedirs(scripts, exist_ok=True)
        with open(os.path.join(scripts, "42.py"), "w", encoding="utf-8") as f:
            f.write("print('x' * 3000)")
        fake_runner = types.ModuleType("runner")

        def _run(path, params, log_id):
            print("x" * 3000)
            return True, ""
        fake_runner.run_script = _run
        with mock.patch.dict(sys.modules, {"runner": fake_runner}), \
                mock.patch.object(agent, "_ensure_imports",
                                  return_value={"ok": True, "installed": [], "failed": [], "skipped": []}):
            r = agent._run_script_tool({"id": 42})
        self.assertTrue(r["ok"])
        self.assertEqual(1500, len(r["output"]))
        self.assertTrue(r["truncated"])
        self.assertIn("输出已截断", r["note"])

    def test_small_output_unmarked(self):
        scripts = os.path.join(os.environ["HOME"], "scripts")
        os.makedirs(scripts, exist_ok=True)
        with open(os.path.join(scripts, "43.py"), "w", encoding="utf-8") as f:
            f.write("print('短')")
        fake_runner = types.ModuleType("runner")
        fake_runner.run_script = lambda path, params, log_id: (True, "")
        with mock.patch.dict(sys.modules, {"runner": fake_runner}), \
                mock.patch.object(agent, "_ensure_imports",
                                  return_value={"ok": True, "installed": [], "failed": [], "skipped": []}):
            r = agent._run_script_tool({"id": 43})
        self.assertNotIn("truncated", r)


class TestRunScriptWorkspacePath(unittest.TestCase):
    """2026-09 普查 #1 修复：run_script 经 scriptPath 桥解析工作区正文（旧 $HOME/scripts/{id}.py 只兜底）。"""

    def _fake_api(self, path, lang="python"):
        api = mock.Mock()
        api.scriptPath.return_value = json.dumps({"ok": True, "path": path, "language": lang})
        return api

    def _fake_runner(self, got):
        m = types.ModuleType("runner")

        def _run(path, params, log_id):
            got["path"] = path
            got["params"] = params
            return True, ""
        m.run_script = _run
        return m

    def test_bridge_path_wins_over_legacy(self):
        ws = tempfile.mkdtemp(prefix="ws-scripts-")
        ws_file = os.path.join(ws, "天气日报.py")
        with open(ws_file, "w", encoding="utf-8") as f:
            f.write("print('ws')")
        legacy = os.path.join(os.environ["HOME"], "scripts")
        os.makedirs(legacy, exist_ok=True)
        with open(os.path.join(legacy, "42.py"), "w", encoding="utf-8") as f:
            f.write("print('stale')")   # 迁移残留的陈旧快照——绝不能跑它
        got = {}
        with mock.patch.object(agent, "_agent_api", return_value=self._fake_api(ws_file)), \
                mock.patch.dict(sys.modules, {"runner": self._fake_runner(got)}), \
                mock.patch.object(agent, "_ensure_imports",
                                  return_value={"ok": True, "installed": [], "failed": [], "skipped": []}):
            r = agent._run_script_tool({"id": 42})
        self.assertTrue(r["ok"])
        self.assertEqual(ws_file, got["path"], "必须跑工作区正文而不是迁移残留快照")
        self.assertEqual("42", json.loads(got["params"])["__script_id"], "__script_id 注入（dstore 契约）")

    def test_legacy_fallback_when_bridge_dead(self):
        legacy = os.path.join(os.environ["HOME"], "scripts")
        os.makedirs(legacy, exist_ok=True)
        with open(os.path.join(legacy, "44.py"), "w", encoding="utf-8") as f:
            f.write("print('ok')")
        got = {}
        api = mock.Mock()
        api.scriptPath.side_effect = RuntimeError("binder 死亡")
        with mock.patch.object(agent, "_agent_api", return_value=api), \
                mock.patch.dict(sys.modules, {"runner": self._fake_runner(got)}), \
                mock.patch.object(agent, "_ensure_imports",
                                  return_value={"ok": True, "installed": [], "failed": [], "skipped": []}):
            r = agent._run_script_tool({"id": 44})
        self.assertTrue(r["ok"])
        self.assertTrue(got["path"].endswith(os.path.join("scripts", "44.py")))

    def test_js_script_clear_error(self):
        ws_file = os.path.join(tempfile.mkdtemp(prefix="ws-js-"), "x.js")
        with open(ws_file, "w", encoding="utf-8") as f:
            f.write("// js")
        with mock.patch.object(agent, "_agent_api", return_value=self._fake_api(ws_file, "javascript")):
            r = agent._run_script_tool({"id": 45})
        self.assertFalse(r["ok"])
        self.assertIn("JS 脚本", r["error"])


# ─── 项 3：截断纠偏文案走真实路径 ───

class TestTruncationCorrectionText(unittest.TestCase):
    """max_tokens 纠偏回填：只含真实可达操作（骨架+补丁填充），禁虚构工具/死路指引。"""

    def _correction_text(self):
        scripted = [
            (None, [{"id": "c1", "name": "create_script",
                     "args_str": '{"name": "x", "code": "prin'}], "TRUNCATED_LENGTH:16384"),
            ("已拆成骨架+补丁填充，脚本创建完成", [], None),
        ]
        final, seen, out = _run_with_chat(scripted)
        tool_msgs = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertEqual(1, len(tool_msgs))
        return json.loads(tool_msgs[0]["content"])["error"]

    def test_correction_mentions_only_real_paths(self):
        err = self._correction_text()
        # 新路径：骨架 + patch 填充三族齐全
        self.assertIn("语法完整", err)
        self.assertIn("patch_script", err)
        self.assertIn("ws_write", err)
        self.assertIn("ws_edit", err)
        self.assertIn("patch_webapp_file", err)
        # 旧死路文案清除：半截落库必被 codecheck 打回，锚点续写工具不存在
        self.assertNotIn("先落前半段", err)
        self.assertNotIn("局部锚点续写", err)
        # 文案里出现的每个蛇形工具名都必须真实注册（禁虚构操作兜底断言）
        toks = set(re.findall(r"\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b", err))
        ghosts = toks - set(agent._DISPATCH) - {"max_tokens"}
        self.assertFalse(ghosts, "纠偏文案引用了不存在的工具名: %s" % ghosts)


# ─── 项 4：工具名对账守卫（read_logs 幽灵清除） ───

class TestToolNameReconciliation(unittest.TestCase):
    """SYSTEM_PROMPT/工具描述/内置技能模板里的蛇形名词必须 = 注册工具或明确白名单
    （参数名/状态词/字段名）——杜绝 read_logs 类幽灵引用再犯。"""

    # 非工具的蛇形词（逐一甄别过：参数名/字段名/状态枚举/路径片段）
    ALLOWED = {
        "agent_profile",  # 画像文件名（agent_profile.md），S2b update_profile 工具描述引用
        "backoff_sec", "delay_sec", "idem_key",  # B3 job_enqueue 描述引用的参数名（schema 键不入语料）
        "next_action", "clear_blocker", "step_index", "step_status", "task_index", "add_tasks",  # 目标自治 2.0/2.1 goal_update/goal_list 字段名
        "def_error", "dur_s", "has_more", "intent_extra", "keep_on_failure", "log_id",
        "max_chars",
        "net_allow", "net_hosts", "next_offset", "not_authorized", "not_installed",
        "semantic_query",  # watch_create config 的 JSON 键（语义判定字段）
        "not_running", "old_string", "pyassist_termux", "schedule_cron", "total_lines",
    }

    def _corpus(self):
        text = agent.SYSTEM_PROMPT
        text += "\n" + "\n".join(d for (_n, d, _p, _r, _l, _f) in agent._REGISTRY)
        text += "\n" + "\n".join(s.get("promptTemplate") or "" for s in agent._BUILTIN_SKILLS)
        return text

    def test_no_ghost_tool_names(self):
        toks = set(re.findall(r"\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b", self._corpus()))
        ghosts = toks - set(agent._DISPATCH) - self.ALLOWED
        self.assertFalse(ghosts, "提示词/描述引用了不存在的工具名: %s" % sorted(ghosts))

    def test_read_logs_eliminated(self):
        # S0 批反转：read_logs 已从幽灵引用变成真工具（AgentApi.readLogs 桥接通）——
        # 本用例钉死它注册在案（防再退化成「提示词提了但没注册」的幽灵）。
        # S1b prompt 瘦身后正文不再点名工具——它的常驻面是核心工具集（每轮都发），在此钉死。
        self.assertIn("read_logs", agent._DISPATCH)
        self.assertIn("read_logs", agent._CORE_TOOLS)


if __name__ == "__main__":
    unittest.main()
