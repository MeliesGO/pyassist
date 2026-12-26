# test_agent_mcp.py —— MCP 消费侧 agent.py 半区用例（修复包 2/4/6/7 项）。
# 覆盖：mcp__ 确认降 mid（三态弹窗/任务内缓存/本次任务都允许）+ 无头短路（trigger≠voice 不等
#     120s 弹窗直接明确错误，readOnlyHint 仍免确认）+ assistant headless 推导（trigger 判别）；
# 死服务掐重试链（连续 infra 故障第 2 次 recoverable=False + 文案，成功/业务错清零）；
# mcp 专用熔断目标键（query/q/text/sql/uri/key/city 换皮同指纹，内置工具不受影响）；
# 跳过服务注入（agent_tools skipped 名单 → system 消息告知模型，别幻觉「未知工具」）；
# 结果塑形（content[0].text 合法 JSON 去二次转义按对象回填；超 8000 落盘 shared/mcp/*.json，
#     路径前置键序保证截断后可见，走 workspace.write_file 沙箱通道）。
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

from pyext import agent, assistant, popup  # noqa: E402


class _TlsReset(unittest.TestCase):
    """每个用例前清任务级 TLS（授权缓存/mid 全量放行/MCP infra 计数/运行配置）。"""

    def setUp(self):
        agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False
        agent._MCP_INFRA_TLS.streaks = {}
        agent._RUN_CFG_TLS.kwargs = {}

    tearDown = setUp


_EXT_WRITE = {"mcp__fs__write_file": ({"name": "fs", "url": "http://x"}, "write_file", False)}
_EXT_READ = {"mcp__fs__search_docs": ({"name": "fs", "url": "http://x"}, "search_docs", True)}


# ─── 项 2：mcp__ 确认降 mid + 无头短路 ───

class TestMcpConfirmMid(_TlsReset):
    """非只读 mcp__ 从 high 降 mid：三态弹窗（confirm_allow_all）、任务内首次确认后缓存、
    「本次任务都允许」免连环弹（诊断：MCP 一律 high 每次弹 120s 窗）。"""

    def test_mcp_write_uses_threestate_mid_popup(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as p3, \
                mock.patch.object(popup, "confirm") as p2:
            r = agent._confirm_dangerous("mcp__fs__write_file", '{"path": "/a"}', _EXT_WRITE)
        self.assertIsNone(r)
        self.assertEqual(1, p3.call_count, "mid 走三态弹窗")
        self.assertEqual(0, p2.call_count, "不再走 high 两态弹窗")

    def test_mcp_mid_cached_within_task(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as p3:
            self.assertIsNone(agent._confirm_dangerous("mcp__fs__write_file", '{"path": "/a"}', _EXT_WRITE))
            self.assertIsNone(agent._confirm_dangerous("mcp__fs__write_file", '{"path": "/b"}', _EXT_WRITE))
        self.assertEqual(1, p3.call_count, "mid 任务内首次确认后缓存，同工具不再弹")

    def test_mcp_ok_all_frees_other_mcp_tools(self):
        ext = dict(_EXT_WRITE)
        ext["mcp__db__delete_row"] = ({"name": "db", "url": "http://y"}, "delete_row", False)
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok_all") as p3:
            self.assertIsNone(agent._confirm_dangerous("mcp__fs__write_file", '{"path": "/a"}', ext))
            self.assertIsNone(agent._confirm_dangerous("mcp__db__delete_row", '{"id": 1}', ext))
        self.assertEqual(1, p3.call_count, "「本次任务都允许」后其余 mid（含 mcp 写）免连环弹")

    def test_readonly_hint_still_free(self):
        with mock.patch.object(popup, "confirm_allow_all") as p3, \
                mock.patch.object(popup, "confirm") as p2:
            self.assertIsNone(agent._confirm_dangerous("mcp__fs__search_docs", '{"q": "x"}', _EXT_READ))
        p3.assert_not_called()
        p2.assert_not_called()


class TestHeadlessShortCircuit(_TlsReset):
    """无头/静默场景（run(headless=True)，assistant 按 extras trigger≠voice 推导）：
    需确认的工具不等 120s 弹窗，直接返回明确错误；readOnlyHint 与 low 工具不受影响。"""

    @classmethod
    def setUpClass(cls):
        # 剧本驱动：reflector 收尾的额外 chat 调用会吃剧本——本类关停（playbook 行为在 test_playbook 覆盖）
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()


    def _headless(self):
        agent._RUN_CFG_TLS.kwargs = {"headless": True}

    def test_mcp_write_short_circuits_without_popup(self):
        self._headless()
        with mock.patch.object(popup, "confirm_allow_all",
                               side_effect=AssertionError("无头不得弹三态窗")), \
                mock.patch.object(popup, "confirm",
                                  side_effect=AssertionError("无头不得弹两态窗")):
            r = agent._confirm_dangerous("mcp__fs__write_file", '{"path": "/a"}', _EXT_WRITE)
        self.assertFalse(r["ok"])
        self.assertIn("无头场景无法弹确认窗", r["error"])
        self.assertIn("请在聊天中让用户确认后使用", r["error"])

    def test_headless_error_is_unrecoverable(self):
        self._headless()
        r = agent._with_recoverable(agent._confirm_dangerous("mcp__fs__write_file", "{}", _EXT_WRITE))
        self.assertIs(r["recoverable"], False, "无头重试必败——recoverable=False 掐重试")

    def test_builtin_confirm_tools_also_short_circuit(self):
        # ⚠️ 文档外决策：无头短路覆盖全部需确认工具（不只 mcp__）——定时任务里 run_script 弹
        # 120s 死等窗与 mcp 同病同药；行为变化=「烧 120s 后确认超时」→「立即明确错误」
        self._headless()
        self.assertIn("无头场景无法弹确认窗",
                      agent._confirm_dangerous("run_script", "{}")["error"])
        self.assertIn("无头场景无法弹确认窗",
                      agent._confirm_dangerous("create_trigger", "{}")["error"])

    def test_headless_readonly_and_low_unaffected(self):
        self._headless()
        self.assertIsNone(agent._confirm_dangerous("mcp__fs__search_docs", '{"q": "x"}', _EXT_READ))
        self.assertIsNone(agent._confirm_dangerous("list_scripts", "{}"))  # low 本就不需要确认

    def test_auto_allow_mid_allows_mid_blocks_high(self):
        # 无头预授权（发起方显式委托，如录制泛化）：auto_allow="mid" 放行全部 mid 执行面，
        # high 级（删除/触发器）仍短路；全程不得弹窗
        agent._RUN_CFG_TLS.kwargs = {"headless": True, "auto_allow": "mid"}
        with mock.patch.object(popup, "confirm_allow_all",
                               side_effect=AssertionError("预授权不得弹三态窗")), \
                mock.patch.object(popup, "confirm",
                                  side_effect=AssertionError("预授权不得弹两态窗")):
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            self.assertIsNone(agent._confirm_dangerous("ws_run", "{}"))
            r = agent._confirm_dangerous("ws_delete", "{}")
        self.assertIn("无头场景无法弹确认窗", r["error"])

    def test_auto_allow_named_list_only_those(self):
        # 逗号工具名清单：点名的（任意级别）放行，未点名照拦——high 只能被逐一点名授权
        agent._RUN_CFG_TLS.kwargs = {"headless": True, "auto_allow": "ws_delete, run_script"}
        with mock.patch.object(popup, "confirm_allow_all",
                               side_effect=AssertionError("预授权不得弹三态窗")), \
                mock.patch.object(popup, "confirm",
                                  side_effect=AssertionError("预授权不得弹两态窗")):
            self.assertIsNone(agent._confirm_dangerous("ws_delete", "{}"))
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            r = agent._confirm_dangerous("run_workflow", "{}")
        self.assertIn("无头场景无法弹确认窗", r["error"])

    def test_headed_task_popups_normally(self):
        # kwargs 无 headless（聊天页/语音助手 trigger=voice → assistant 传 False）→ 弹窗照旧
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as p3:
            self.assertIsNone(agent._confirm_dangerous("mcp__fs__write_file", "{}", _EXT_WRITE))
        self.assertEqual(1, p3.call_count)

    def test_run_headless_end_to_end(self):
        """run(headless=True) 全链路：mcp 写调用直接回填无头错误，popup 一次不弹。"""
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append([dict(m) for m in messages])
            if len(seen) == 1:
                return "", [{"id": "c1", "name": "mcp__fs__write_file",
                             "args_str": '{"path": "/a"}'}], None
            return "服务需要确认，无法在无头任务里执行", [], None

        with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools", return_value=([], dict(_EXT_WRITE))), \
                mock.patch.object(agent.mcpc, "agent_call",
                                  side_effect=AssertionError("无头短路后不得真调外部服务")), \
                mock.patch.object(popup, "confirm_allow_all",
                                  side_effect=AssertionError("无头不得弹窗")), \
                mock.patch.object(popup, "confirm", side_effect=AssertionError("无头不得弹窗")), \
                mock.patch.object(agent.time, "sleep"):
            mdb.return_value.recall.return_value = []
            buf = io.StringIO()
            with redirect_stdout(buf):
                final = agent.run("无头任务", headless=True)
        self.assertTrue(final)
        tool_msgs = [m for m in seen[-1] if m.get("role") == "tool"]
        self.assertTrue(tool_msgs)
        self.assertIn("无头场景无法弹确认窗", tool_msgs[-1]["content"])
        self.assertIn("请在聊天中让用户确认后使用", tool_msgs[-1]["content"])


class TestAssistantHeadlessDerivation(unittest.TestCase):
    """assistant._headless_from_extras：trigger 判别（voice=交互；其余=无头；缺失=有头兜底）。"""

    def test_trigger_matrix(self):
        self.assertFalse(assistant._headless_from_extras({"trigger": "voice"}))   # 聊天页/语音助手
        self.assertTrue(assistant._headless_from_extras({"trigger": "schedule"}))  # 定时/反思/目标
        self.assertTrue(assistant._headless_from_extras({"trigger": "mcp"}))       # MCP run_task
        self.assertTrue(assistant._headless_from_extras({"trigger": "manual"}))    # 通知摘要
        self.assertTrue(assistant._headless_from_extras({"trigger": "notification"}))
        self.assertFalse(assistant._headless_from_extras({}), "trigger 缺失按有头（不收紧既有弹窗）")
        self.assertFalse(assistant._headless_from_extras(None))


# ─── 项 4：死服务掐重试链 + mcp 熔断目标键 ───

class TestMcpDeadGate(_TlsReset):
    """连续超时/5xx/连接拒绝（mcpc 标 infra=True）同服务第 2 次 → recoverable=False +
    文案「该服务当前不可用，停止重试，告知用户」；成功/业务错清零；多服务独立计数。"""

    def _infra_err(self, server="svc"):
        return {"ok": False, "error": "HTTP 503: Service Unavailable",
                "server": server, "tool": "search", "phase": "call", "infra": True}

    def test_first_infra_failure_stays_recoverable(self):
        ext = dict(_EXT_READ)
        with mock.patch.object(agent.mcpc, "agent_call", return_value=self._infra_err()):
            r = agent._exec_tool("mcp__fs__search_docs", '{"q": "x"}', ext=ext)
        self.assertFalse(r["ok"])
        self.assertIs(r["recoverable"], True, "首次 infra 故障仍给一次换参自愈机会")

    def test_second_consecutive_infra_trips_dead(self):
        ext = dict(_EXT_READ)
        with mock.patch.object(agent.mcpc, "agent_call", return_value=self._infra_err()):
            agent._exec_tool("mcp__fs__search_docs", '{"q": "x"}', ext=ext)
            r = agent._exec_tool("mcp__fs__search_docs", '{"q": "y"}', ext=ext)
        self.assertIs(r["recoverable"], False)
        self.assertIn("该服务当前不可用，停止重试，告知用户", r["error"])

    def test_success_resets_streak(self):
        ext = dict(_EXT_READ)
        with mock.patch.object(agent.mcpc, "agent_call",
                               side_effect=[self._infra_err(), {"ok": True, "text": "好"},
                                            self._infra_err()]):
            agent._exec_tool("mcp__fs__search_docs", '{"q": "x"}', ext=ext)
            agent._exec_tool("mcp__fs__search_docs", '{"q": "x"}', ext=ext)
            r = agent._exec_tool("mcp__fs__search_docs", '{"q": "x"}', ext=ext)
        self.assertIs(r["recoverable"], True, "成功=服务活着，计数清零重新起算")

    def test_business_error_does_not_trip(self):
        biz = {"ok": False, "error": "未知工具「nope」", "server": "svc", "tool": "nope", "phase": "call"}
        ext = dict(_EXT_READ)
        with mock.patch.object(agent.mcpc, "agent_call", return_value=biz):
            agent._exec_tool("mcp__fs__search_docs", "{}", ext=ext)
            r = agent._exec_tool("mcp__fs__search_docs", "{}", ext=ext)
        self.assertNotIn("该服务当前不可用", r["error"], "业务错（无 infra 标）不掐链")

    def test_explicit_recoverable_not_overwritten_by_g7(self):
        # G7 模式表含「HTTP 5」（recoverable=True）——显式 False 必须被尊重不被覆盖
        ext = dict(_EXT_READ)
        with mock.patch.object(agent.mcpc, "agent_call", return_value=self._infra_err()):
            agent._exec_tool("mcp__fs__search_docs", "{}", ext=ext)
            r = agent._exec_tool("mcp__fs__search_docs", "{}", ext=ext)
        self.assertIn("HTTP 503", r["error"])
        self.assertIs(r["recoverable"], False)


class TestMcpBreakerTargetKeys(_TlsReset):
    """mcp 专用熔断目标键：query/q/text/sql/uri/key/city 参与指纹（换皮重试同服务同工具
    同 query 也归一），内置工具不吃这套表（query 对内置不是目标键）。"""

    def test_query_target_unifies_reskin_retry(self):
        fp1 = agent._breaker_fingerprint("mcp__w__search", '{"query": "北京天气", "limit": 5}')
        fp2 = agent._breaker_fingerprint("mcp__w__search", '{"query": "北京天气", "limit": 50}')
        self.assertEqual(fp1, fp2, "改无关参数（limit）换皮重试必须同指纹")
        self.assertIn("query=北京天气", fp1)

    def test_different_query_different_fingerprint(self):
        fp1 = agent._breaker_fingerprint("mcp__w__search", '{"query": "北京"}')
        fp2 = agent._breaker_fingerprint("mcp__w__search", '{"query": "上海"}')
        self.assertNotEqual(fp1, fp2)

    def test_full_mcp_key_table(self):
        for k in ("query", "q", "text", "sql", "uri", "key", "city"):
            fp = agent._breaker_fingerprint("mcp__s__t", json.dumps({k: "值", "zz": 1}, ensure_ascii=False))
            self.assertIn("%s=值" % k, fp, "mcp 目标键 %s 必须参与指纹" % k)

    def test_builtin_tool_not_affected(self):
        fp = agent._breaker_fingerprint("ws_search", '{"query": "北京"}')
        self.assertNotIn("query=北京", fp, "内置工具不用 mcp 目标键表（query 非内置目标键）")
        self.assertIn("|~", fp, "无目标参数回落全参深度归一")

    def test_same_query_same_error_trips_breaker_on_third(self):
        recent = []
        args = '{"query": "北京"}'
        r1 = agent._gate_breaker("mcp__w__search", args, "0|deadbeef", False, recent)
        r2 = agent._gate_breaker("mcp__w__search", '{"query": "北京", "limit": 9}', "0|deadbeef",
                                 False, recent)
        r3 = agent._gate_breaker("mcp__w__search", args, "0|deadbeef", False, recent)
        self.assertIsNone(r1)
        self.assertIsNone(r2)
        self.assertIsNotNone(r3, "同（指纹,签名）第 3 次必须熔（换皮也算）")
        self.assertIn("熔断", r3["error"])


# ─── 项 6：跳过服务注入 ───

class TestSkippedServersInjected(_TlsReset):
    """agent_tools 被跳过服务名单 → run() 注入一条 system 消息（汇总一票），模型知道工具缺席原因。"""

    def _run(self, skipped_seed):
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append([dict(m) for m in messages])
            return "好的", [], None

        def fake_agent_tools(timeout=None, skipped=None):
            if skipped is not None:
                skipped.extend(skipped_seed)
            return [], {}

        with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools", side_effect=fake_agent_tools), \
                mock.patch.object(agent.time, "sleep"):
            mdb.return_value.recall.return_value = []
            buf = io.StringIO()
            with redirect_stdout(buf):
                agent.run("测试任务")
        return seen

    def test_skipped_servers_in_one_system_message(self):
        seen = self._run([{"name": "天气服务", "error": "initialize 握手失败：连不上"},
                          {"name": "数据库", "error": "HTTP 503: boom"}])
        systems = [str(m.get("content")) for m in seen[0] if m.get("role") == "system"]
        hits = [c for c in systems if "天气服务" in c and "数据库" in c]
        self.assertEqual(1, len(hits), "一票服务汇总一条 system 消息")
        self.assertIn("不可用", hits[0])
        self.assertIn("未知工具", hits[0], "必须给「别幻觉未知工具」的指引")

    def test_no_skip_no_injection(self):
        seen = self._run([])
        systems = [str(m.get("content")) for m in seen[0] if m.get("role") == "system"]
        self.assertFalse(any("MCP 服务" in c and "不可用" in c for c in systems))


# ─── 项 7：结果塑形（去二次转义 + 超限落盘路径前置） ───

class TestMcpResultShape(_TlsReset):
    def setUp(self):
        super().setUp()
        self._home = tempfile.mkdtemp(prefix="pyassist-test-mcp-")
        self._old_home = os.environ.get("HOME")
        os.environ["HOME"] = self._home  # workspace.ws_root 跟随 HOME/workspace

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home
        super().tearDown()

    def test_json_text_deescaped_to_object(self):
        r = agent._shape_mcp_result({"ok": True, "text": '{"a": 1, "b": [2, 3]}'},
                                    "mcp__svc__tool")
        self.assertEqual({"a": 1, "b": [2, 3]}, r["data"], "合法 JSON 按对象回填")
        self.assertNotIn("text", r, "原 text 删除——Gate 5 再 dumps 不再二次转义")
        self.assertNotIn("\\\"", json.dumps(r, ensure_ascii=False))

    def test_json_array_text_also_parsed(self):
        r = agent._shape_mcp_result({"ok": True, "text": '[1, 2, 3]'}, "mcp__svc__tool")
        self.assertEqual([1, 2, 3], r["data"])

    def test_plain_text_untouched(self):
        src = {"ok": True, "text": "就是一段普通结果"}
        r = agent._shape_mcp_result(src, "mcp__svc__tool")
        self.assertEqual(src, r)

    def test_json_scalar_text_untouched(self):
        src = {"ok": True, "text": "42"}
        self.assertEqual(src, agent._shape_mcp_result(src, "mcp__svc__tool"))

    def test_oversize_dumped_with_path_first(self):
        big = {"rows": [{"id": i, "v": "x" * 50} for i in range(200)]}
        src = {"ok": True, "text": json.dumps(big, ensure_ascii=False)}
        self.assertGreater(len(json.dumps(src, ensure_ascii=False)), agent._TOOL_RESULT_CHARS)
        out = agent._shape_mcp_result(src, "mcp__mysrv__bigtool")
        self.assertTrue(out["ok"])
        rel = out["full_result"]
        self.assertTrue(rel.startswith("shared/mcp/mysrv-bigtool-"), rel)
        self.assertTrue(rel.endswith(".json"), rel)
        keys = list(out.keys())
        self.assertLess(keys.index("full_result"), keys.index("preview"),
                        "路径键序必须在 preview 前（截断也保得住）")
        payload = json.dumps(out, ensure_ascii=False)
        self.assertIn(rel, payload[:1000], "路径必须在回填文本前部（截断后可见）")
        self.assertLessEqual(len(payload), agent._TOOL_RESULT_CHARS, "塑形后回填不得再超 Gate 5 上限")
        self.assertIn("ws_read", out["note"])
        fp = os.path.join(self._home, "workspace", rel)
        self.assertTrue(os.path.isfile(fp), "全文必须落盘工作区 shared/mcp/")
        with open(fp, encoding="utf-8") as f:
            dumped = json.load(f)
        self.assertEqual(big, dumped.get("data"), "落盘全文=去转义后的完整数据")

    def test_oversize_plain_text_also_dumped(self):
        src = {"ok": True, "text": "长文本" * 4000}
        out = agent._shape_mcp_result(src, "mcp__srv__plain")
        self.assertIn("full_result", out)
        self.assertIn("长文本", out["preview"])

    def test_write_failure_falls_back_to_original(self):
        big = {"ok": True, "text": "长文本" * 4000}
        with mock.patch("pyext.workspace.write_file", return_value={"ok": False, "error": "满"}):
            out = agent._shape_mcp_result(big, "mcp__srv__plain")
        self.assertEqual(big, out, "落盘失败回落原结果（Gate 5 截断兜底）")

    def test_oversize_preserves_explicit_recoverable(self):
        # 死服务掐链的显式 recoverable=False 必须穿透落盘塑形（否则 G7 按「HTTP 5」翻回 True）
        big = {"ok": False,
               "error": "HTTP 503: boom（该服务当前不可用，停止重试，告知用户）",
               "recoverable": False, "text": "长文本" * 4000}
        out = agent._shape_mcp_result(big, "mcp__srv__plain")
        self.assertFalse(out["ok"])
        self.assertIs(out["recoverable"], False)
        self.assertIn("full_result", out)


if __name__ == "__main__":
    unittest.main()
