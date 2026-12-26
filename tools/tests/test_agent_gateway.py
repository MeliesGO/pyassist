# test_agent_gateway.py —— S2a ToolGateway 五道闸用例。
# Gate 1 SchemaGate：非 dict 合法 JSON 明确拒绝（内置/MCP 通道同构），G7 recoverable=True；
# Gate 2 CircuitBreaker：语义指纹归一化（换皮同指纹/目标不同不熔断/键序空白引号数值归一/命令首词/
#     翻页保护/豁免不记窗）+ 近 6 次窗口第 3 次熔断语义不变 + 主循环 1a/1b 行为钉死；
# Gate 3 RiskGate：长参数全文进弹窗（>200 不截、>_CONFIRM_ARGS_CHARS 截尾标注），短参数单行形态不变；
# Gate 4 Journal：mcp__ 只读启发（只读词不留痕/写类留痕/source 标服务名）+ 固定集合不回归；
# Gate 5 ResultShaper：8000 截断 + 读类指引/执行类标记（主循环路径由 test_agent_wave3 钉死，此钉出口本体）；
# PopupApi.kt 确认弹窗源码契约：正文 ScrollView 封顶可滚动 + 三态协议字符串在册。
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

from pyext import agent, popup  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
POPUP_API = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "api", "PopupApi.kt")


class _AuthReset(unittest.TestCase):
    """每个用例前清任务内授权缓存（线程本地，host 单线程测试复用同一线程）。"""

    def setUp(self):
        if getattr(agent._TASK_CONFIRM_TLS, "auth", None) is not None:
            agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False

    tearDown = setUp


def _run_with_chat(scripted, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err)...]；返回 (final, seen, stdout)。wave2 同款打桩。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append([dict(m) for m in messages])
        return scripted[len(seen) - 1]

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


# ─── Gate 1 SchemaGate ───

class TestSchemaGate(unittest.TestCase):
    """非 dict 的合法 JSON 明确拒绝（不再静默改 {}）；非法 JSON 旧报错不变；dict/空串放行。"""

    def test_array_args_rejected(self):
        fn = mock.Mock(return_value={"ok": True})
        with mock.patch.dict(agent._DISPATCH, {"list_scripts": fn}):
            r = agent._exec_tool("list_scripts", '["a", "b"]')
        self.assertFalse(r["ok"])
        self.assertIn("JSON object", r["error"])
        self.assertIn("数组", r["error"])
        fn.assert_not_called()

    def test_string_scalar_rejected(self):
        r = agent._exec_tool("list_scripts", '"just a string"')
        self.assertFalse(r["ok"])
        self.assertIn("JSON object", r["error"])
        self.assertIn("字符串", r["error"])

    def test_non_dict_rejection_is_recoverable(self):
        # G7：「参数」在可自愈模式表——模型改用对象参数重试即可
        r = agent._exec_tool("list_scripts", "[1]")
        self.assertIs(r["recoverable"], True)

    def test_invalid_json_message_unchanged(self):
        r = agent._exec_tool("list_scripts", "{broken")
        self.assertFalse(r["ok"])
        self.assertEqual("工具参数不是合法 JSON", r["error"])
        self.assertIs(r["recoverable"], True)

    def test_dict_and_empty_still_pass(self):
        seen = []
        with mock.patch.dict(agent._DISPATCH, {"list_scripts": lambda a: seen.append(a) or {"ok": True}}):
            self.assertTrue(agent._exec_tool("list_scripts", '{"x": 1}')["ok"])
            self.assertTrue(agent._exec_tool("list_scripts", "")["ok"])
        self.assertEqual([{"x": 1}, {}], seen)

    def test_mcp_channel_isomorphic(self):
        # MCP 透传通道同构：非 dict 在 agent_call 之前被同一道闸拒绝
        ext = {"mcp__fs__write_file": ({"url": "x"}, "write_file", False)}
        with mock.patch.object(agent.mcpc, "agent_call") as mc:
            r = agent._exec_tool("mcp__fs__write_file", '["/a.txt"]',
                                 allowed={"mcp__fs__write_file"}, ext=ext)
        self.assertFalse(r["ok"])
        self.assertIn("JSON object", r["error"])
        self.assertIs(r["recoverable"], True)
        mc.assert_not_called()

    def test_schema_gate_before_confirm(self):
        # 编排序 gate1→gate3：危险工具拿到数组参数直接拒绝，不打扰用户弹窗
        with mock.patch.object(popup, "confirm_allow_all") as pc:
            r = agent._exec_tool("run_script", "[5]")
        self.assertFalse(r["ok"])
        self.assertIn("JSON object", r["error"])
        pc.assert_not_called()


# ─── Gate 2 CircuitBreaker：语义指纹 ───

class TestBreakerFingerprint(unittest.TestCase):
    """归一化指纹（纯函数）：换皮同指纹 / 目标不同不同指纹 / 各归一化维度。"""

    def test_cosmetic_variants_same_fingerprint(self):
        # 仿真 1b 三连：同一路径 ws_edit 换皮（注释/首尾空白/键序）必须同指纹
        base = agent._breaker_fingerprint("ws_edit", json.dumps(
            {"path": "app.py", "old_string": "def compute_total(items):",
             "new_string": "def compute_total(items, tax=0):"}, ensure_ascii=False))
        v2 = agent._breaker_fingerprint("ws_edit", json.dumps(
            {"path": "app.py", "old_string": "def compute_total(items):  # v2",
             "new_string": "def compute_total(items, tax=0):"}, ensure_ascii=False))
        v3 = agent._breaker_fingerprint("ws_edit",
            '{"new_string": "def compute_total(items, tax=0):",'
            ' "old_string": "  def compute_total( items ):", "path": "app.py"}')
        self.assertEqual(base, v2)
        self.assertEqual(base, v3)

    def test_different_target_not_same(self):
        self.assertNotEqual(agent._breaker_fingerprint("run_script", '{"id": 5}'),
                            agent._breaker_fingerprint("run_script", '{"id": 6}'))

    def test_number_quote_keyorder_normalized(self):
        a = agent._breaker_fingerprint("run_script", '{"id": 5, "params": {}}')
        self.assertEqual(a, agent._breaker_fingerprint("run_script", '{"params": {}, "id": "5"}'),
                         "键序+数字字符串归一")
        self.assertEqual(a, agent._breaker_fingerprint("run_script", '{"id": 5.0, "params": {}}'),
                         "5 = 5.0 数值归一")
        self.assertEqual(agent._breaker_fingerprint("ws_read", '{"path": "「app.py」"}'),
                         agent._breaker_fingerprint("ws_read", '{"path": "app.py"}'),
                         "中文引号剥除归一")

    def test_whitespace_collapsed(self):
        messy = json.dumps({"path": "  a.py\t"})   # 合法 JSON（控制字符转义），值为首尾空白
        self.assertEqual(agent._breaker_fingerprint("ws_read", messy),
                         agent._breaker_fingerprint("ws_read", '{"path": "a.py"}'))

    def test_command_first_word(self):
        a = agent._breaker_fingerprint("termux_run", '{"command": "ls -la /tmp"}')
        self.assertEqual(a, agent._breaker_fingerprint("termux_run", '{"command": "ls /home"}'),
                         "命令首词相同=同一目标（宁粗勿细）")
        self.assertNotEqual(a, agent._breaker_fingerprint("termux_run", '{"command": "cat /tmp/x"}'))

    def test_pagination_keys_protect_paging(self):
        # 翻页参数原值参与指纹：ws_read 分页续读是正道不是重试，不得误熔
        self.assertNotEqual(
            agent._breaker_fingerprint("ws_read", '{"path": "big.txt", "offset": 1}'),
            agent._breaker_fingerprint("ws_read", '{"path": "big.txt", "offset": 201}'))

    def test_suffix_target_keys(self):
        a = agent._breaker_fingerprint("create_trigger",
                                       '{"script_id": 3, "type": "SCHEDULE", "config": {"cron": "0 8 * * *"}}')
        self.assertEqual(a, agent._breaker_fingerprint("create_trigger",
                                                       '{"script_id": "3", "type": "EVENT", "config": {}}'),
                         "script_id 后缀命中=同一目标（其余参数不参与，宁粗）")
        self.assertNotEqual(a, agent._breaker_fingerprint("create_trigger", '{"script_id": 4}'))

    def test_no_target_fallback_full_args(self):
        a = agent._breaker_fingerprint("memory_save", '{"content": "结论A"}')
        self.assertNotEqual(a, agent._breaker_fingerprint("memory_save", '{"content": "结论B"}'),
                            "无目标参数工具：不同内容不算重试")
        self.assertEqual(a, agent._breaker_fingerprint("memory_save", '{"content": "结论A"}'),
                         "同内容重发同指纹（仍会熔）")
        self.assertEqual(agent._breaker_fingerprint("list_scripts", "{}"),
                         agent._breaker_fingerprint("list_scripts", ""),
                         "空参数指纹稳定（list_scripts ×3 熔断旧行为不变）")

    def test_invalid_json_stable(self):
        self.assertEqual(agent._breaker_fingerprint("ws_edit", "{broken args"),
                         agent._breaker_fingerprint("ws_edit", "{broken   args"),
                         "非法 JSON 原文空白坍缩后同指纹")


class TestResultSignature(unittest.TestCase):
    """结果签名（纯函数）：ok 标志 + _brief_result 同款关键字段摘要的归一哈希。"""

    def test_same_result_same_sig(self):
        a = agent._result_signature({"ok": False, "error": "锚点不存在"}, "ws_edit")
        b = agent._result_signature({"ok": False, "error": "锚点不存在"}, "ws_edit")
        self.assertEqual(a, b)

    def test_ok_flag_participates(self):
        self.assertNotEqual(agent._result_signature({"ok": True}, "ws_edit"),
                            agent._result_signature({"ok": False, "error": "x"}, "ws_edit"))

    def test_different_error_different_sig(self):
        self.assertNotEqual(agent._result_signature({"ok": False, "error": "锚点不存在"}, "ws_edit"),
                            agent._result_signature({"ok": False, "error": "权限不足"}, "ws_edit"))

    def test_polling_varied_results_differ(self):
        a = agent._result_signature({"ok": True, "output": "处理中 10%"}, "run_script")
        b = agent._result_signature({"ok": True, "output": "处理中 60%"}, "run_script")
        self.assertNotEqual(a, b, "轮询结果各异 → 签名不同（不熔的判据）")

    def test_identical_ack_same_sig(self):
        a = agent._result_signature({"ok": True, "id": 100, "name": "s"}, "patch_script")
        b = agent._result_signature({"ok": True, "id": 100, "name": "s"}, "patch_script")
        self.assertEqual(a, b, "相同 ack 文本签名相同（写类靠成功豁免不熔，见 TestBreakerGate）")

    def test_whitespace_normalized(self):
        a = agent._result_signature({"ok": False, "error": "锚点   不存在"}, "ws_edit")
        b = agent._result_signature({"ok": False, "error": "锚点 不存在"}, "ws_edit")
        self.assertEqual(a, b, "摘要空白坍缩归一")

    def test_entity_list_fields_participate(self):
        a = agent._result_signature({"ok": True, "scripts": [{"id": 1, "name": "甲"}]}, "list_scripts")
        b = agent._result_signature({"ok": True, "scripts": [{"id": 1, "name": "甲"},
                                                              {"id": 2, "name": "乙"}]}, "list_scripts")
        self.assertNotEqual(a, b, "摘要取 _brief_result 同款实体字段：列表有变化=有进展")

    def test_non_dict_stable(self):
        self.assertEqual(agent._result_signature(None, "x"), agent._result_signature(None, "x"))


class TestBreakerGate(unittest.TestCase):
    """结果感知熔断闸 v2：（指纹，签名）对窗口/次数/豁免/记窗语义不变式 + 成功写类豁免。"""

    def _sig(self, result, name):
        return agent._result_signature(result, name)

    def test_third_same_error_trips(self):
        r = []
        sig = self._sig({"ok": False, "error": "锚点不存在"}, "ws_edit")
        self.assertIsNone(agent._gate_breaker("ws_edit", '{"path": "a", "old_string": "x"}', sig, False, r))
        self.assertIsNone(agent._gate_breaker("ws_edit", '{"path": "a", "old_string": "y"}', sig, False, r))
        err = agent._gate_breaker("ws_edit", '{"path": "a", "old_string": "z"}', sig, False, r)
        self.assertIsNotNone(err, "同目标同错误第 3 次（参数换皮）必须熔断")
        self.assertIn("重复调用熔断", err["error"])

    def test_same_fp_different_results_never_trip(self):
        r = []
        for i in range(5):
            sig = self._sig({"ok": True, "output": "状态%d" % i}, "run_script")
            self.assertIsNone(agent._gate_breaker("run_script", '{"id": 5}', sig, True, r),
                              "轮询结果各异（有进展）永不熔断")

    def test_identical_successful_write_never_trips(self):
        r = []
        sig = self._sig({"ok": True, "id": 100, "rollback_hint": "x"}, "patch_script")
        for _ in range(4):
            self.assertIsNone(agent._gate_breaker("patch_script", '{"id": 100}', sig, True, r),
                              "成功的写类调用（同脚本逐段补丁，ack 文本相同）永不熔断")

    def test_identical_idle_read_trips(self):
        r = []
        sig = self._sig({"ok": True, "scripts": []}, "list_scripts")
        self.assertIsNone(agent._gate_breaker("list_scripts", "{}", sig, True, r))
        self.assertIsNone(agent._gate_breaker("list_scripts", "{}", sig, True, r))
        self.assertIsNotNone(agent._gate_breaker("list_scripts", "{}", sig, True, r),
                             "③ 无进展空调用（ok 但结果相同）第 3 次熔断")

    def test_trip_error_unrecoverable(self):
        r = []
        sig = self._sig({"ok": False, "error": "e"}, "ws_edit")
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r)
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r)
        err = agent._with_recoverable(agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r))
        self.assertIs(err["recoverable"], False, "「重复调用熔断」在 G7 不可自愈模式表")

    def test_exempt_never_appended_never_trips(self):
        r = []
        sig = self._sig({"ok": True}, "think")
        for _ in range(5):
            self.assertIsNone(agent._gate_breaker("think", '{"thought": "same"}', sig, True, r))
            self.assertIsNone(agent._gate_breaker("update_plan", '{"steps": []}', sig, True, r))
        self.assertEqual([], r, "豁免工具不记窗")
        self.assertEqual({"think", "update_plan"}, agent._BREAKER_EXEMPT)

    def test_window_slides_after_six(self):
        r = []
        sig_a = self._sig({"ok": False, "error": "e"}, "ws_edit")
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig_a, False, r)
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig_a, False, r)
        for i in range(6):
            sig = self._sig({"ok": True, "time": "t%d" % i}, "get_time")
            self.assertIsNone(agent._gate_breaker("get_time", '{"i": %d}' % i, sig, True, r))
        self.assertIsNone(agent._gate_breaker("ws_edit", '{"path": "a"}', sig_a, False, r),
                          "旧对滑出 6 次窗口后放行")
        self.assertLessEqual(len(r), agent._BREAKER_WINDOW)

    def test_tripped_call_also_recorded(self):
        r = []
        sig = self._sig({"ok": False, "error": "e"}, "ws_edit")
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r)
        agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r)
        self.assertIsNotNone(agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r))
        self.assertIsNotNone(agent._gate_breaker("ws_edit", '{"path": "a"}', sig, False, r),
                             "被熔调用同样记窗：窗口未滑出前持续熔（旧行为不变式）")


class TestBreakerMainloop(_AuthReset):
    """主循环接线 v2（结果感知）：同错重试第 3 次仍执行、回填结果被替换为熔断（sim 行为保持）；
    同脚本连打成功补丁/轮询结果各异不熔；无进展空转熔。"""

    @classmethod
    def setUpClass(cls):
        # 剧本驱动：reflector 收尾的额外 chat 调用会吃剧本——本类关停（playbook 行为在 test_playbook 覆盖）
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def test_1a_identical_args_trip_third_result(self):
        calls = []
        fake = lambda a: calls.append(a) or {"ok": False, "error": "锚点不存在"}
        args = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "x"}
        with mock.patch.dict(agent._DISPATCH, {"ws_edit": fake}):
            _final, seen, out = _run_with_chat(
                [_tool_call("ws_edit", args)] * 3 + [("收尾", [], None)], allowed_tools={"ws_edit"})
        self.assertEqual(3, len(calls), "v2：第 3 次仍执行（拿到结果才知无进展），回填被替换为熔断")
        self.assertIn("重复调用熔断", out)
        last_tools = [m for m in seen[-1] if m.get("role") == "tool"]
        self.assertIn("重复调用熔断", str(last_tools[-1].get("content")), "第 3 次回喂=熔断错误")
        self.assertIn('"recoverable": false', str(last_tools[-1].get("content")))

    def test_1b_cosmetic_variants_now_tripped(self):
        calls = []
        fake = lambda a: calls.append(a) or {"ok": False, "error": "锚点不存在"}
        v1 = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "x"}
        v2 = {"path": "app.py", "old_string": "def compute_total(items):  # v2", "new_string": "x"}
        v3 = {"path": "app.py", "old_string": "  def compute_total( items ):", "new_string": "x"}
        with mock.patch.dict(agent._DISPATCH, {"ws_edit": fake}):
            _final, _seen, out = _run_with_chat(
                [_tool_call("ws_edit", v1), _tool_call("ws_edit", v2), _tool_call("ws_edit", v3),
                 ("收尾", [], None)], allowed_tools={"ws_edit"})
        self.assertEqual(3, len(calls),
                         "1b：空白/注释换皮重试——旧原文指纹会放行 3 次，语义指纹+同错误第 3 次必须熔")
        self.assertIn("重复调用熔断", out)

    def test_recovery_edit_after_read_not_tripped(self):
        """关键回归：同路径的恢复编辑（换了正确锚点、这次成功）不再被同目标指纹连带熔断。"""
        calls = []
        def fake(a):
            calls.append(a)
            if "calc_total" in str(a.get("old_string")):
                return {"ok": True, "path": "app.py"}
            return {"ok": False, "error": "锚点不存在"}
        wrong = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "x"}
        right = {"path": "app.py", "old_string": "def calc_total(items):", "new_string": "y"}
        with mock.patch.dict(agent._DISPATCH, {"ws_edit": fake}):
            _final, seen, out = _run_with_chat(
                [_tool_call("ws_edit", wrong), _tool_call("ws_edit", wrong),
                 _tool_call("ws_edit", wrong),          # 第 3 次同错 → 熔
                 _tool_call("ws_read", {"path": "app.py"}),
                 _tool_call("ws_edit", right),           # 恢复编辑：成功 → 不熔
                 ("改好了", [], None)], allowed_tools={"ws_edit", "ws_read"})
        self.assertEqual(4, len(calls), "恢复编辑真实执行（不再被误熔；前 3 次同错 + 1 次恢复）")
        last_tools = [m for m in seen[-1] if m.get("role") == "tool"]
        self.assertIn('"ok": true', str(last_tools[-1].get("content")), "恢复编辑结果正常回喂")

    def test_distinct_targets_all_execute(self):
        calls = []
        fake = lambda a: calls.append(a) or {"ok": True}
        with mock.patch.dict(agent._DISPATCH, {"run_script": fake}):
            _final, _seen, out = _run_with_chat(
                [_tool_call("run_script", {"id": 5}), _tool_call("run_script", {"id": 6}),
                 _tool_call("run_script", {"id": 7}), ("收尾", [], None)], allowed_tools={"run_script"})
        self.assertEqual(3, len(calls), "目标不同不熔断")
        self.assertNotIn("重复调用熔断", out)

    def test_same_script_three_patches_not_tripped(self):
        """关键回归（旧执行前记窗第 3 个补丁必熔）：同脚本连打 3 个成功补丁不熔——
        成功的写类调用副作用=真实推进，ack 文本相同不算空转。"""
        calls = []
        fake = lambda a: calls.append(a) or {"ok": True, "id": 100, "name": "s"}
        with mock.patch.dict(agent._DISPATCH, {"patch_script": fake}):
            _final, _seen, out = _run_with_chat(
                [_tool_call("patch_script", {"id": 100, "old_string": "a", "new_string": "A"}),
                 _tool_call("patch_script", {"id": 100, "old_string": "b", "new_string": "B"}),
                 _tool_call("patch_script", {"id": 100, "old_string": "c", "new_string": "C"}),
                 ("收尾", [], None)], allowed_tools={"patch_script"})
        self.assertEqual(3, len(calls), "3 个补丁全部真实执行")
        self.assertNotIn("重复调用熔断", out)

    def test_polling_varied_results_not_tripped(self):
        n = [0]

        def fake(a):
            n[0] += 1
            return {"ok": True, "output": "进度 %d%%" % (n[0] * 30)}
        with mock.patch.dict(agent._DISPATCH, {"run_script": fake}), \
                mock.patch.object(popup, "confirm_allow_all", return_value="ok"):
            _final, _seen, out = _run_with_chat(
                [_tool_call("run_script", {"id": 5})] * 3 + [("收尾", [], None)],
                allowed_tools={"run_script"})
        self.assertEqual(3, n[0], "轮询结果各异：3 次都执行不熔")
        self.assertNotIn("重复调用熔断", out)

    def test_idle_polling_same_result_tripped(self):
        """③ 新覆盖：3 次空调用同结果（无进展 list）→ 第 3 次回填熔断。"""
        calls = []
        fake = lambda a: calls.append(a) or {"ok": True, "scripts": []}
        with mock.patch.dict(agent._DISPATCH, {"list_scripts": fake}):
            _final, seen, out = _run_with_chat(
                [_tool_call("list_scripts", {})] * 3 + [("没变化", [], None)],
                allowed_tools={"list_scripts"})
        self.assertEqual(3, len(calls))
        self.assertIn("重复调用熔断", out)
        last_tools = [m for m in seen[-1] if m.get("role") == "tool"]
        self.assertIn("重复调用熔断", str(last_tools[-1].get("content")))


# ─── Gate 3 RiskGate：长参数全文通道 ───

class TestRiskGateLongArgs(_AuthReset):
    """增强：>200 字符参数全文进弹窗（三态协议不变）；短参数单行形态不变。"""

    def test_long_args_full_text_to_popup(self):
        long_args = json.dumps({"code": "x" * 500}, ensure_ascii=False)   # >200 字符
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", long_args))
        text = pc.call_args[0][1]
        self.assertIn("x" * 500, text, ">200 字符参数必须全文进弹窗（弹窗内滚动查看），不再截 200")
        self.assertNotIn("已截尾", text, "未超上限不标注截尾")

    def test_over_cap_tailed_with_marker(self):
        huge_args = json.dumps({"code": "y" * 5000}, ensure_ascii=False)
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", huge_args))
        text = pc.call_args[0][1]
        self.assertIn("已截尾", text)
        self.assertNotIn("y" * 5000, text, "超 _CONFIRM_ARGS_CHARS 保护性截尾")
        self.assertIn("y" * 3000, text, "截尾上限内的大部分仍可见")

    def test_short_args_form_unchanged(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", '{"id": 5}'))
        self.assertEqual("运行脚本\n{\"id\": 5}", pc.call_args[0][1],
                         "≤200 字符保持 label+单行摘要旧形态")

    def test_high_channel_same_full_text(self):
        long_args = json.dumps({"cron": "z" * 300}, ensure_ascii=False)
        with mock.patch.object(popup, "confirm", return_value=True) as pc:
            self.assertIsNone(agent._confirm_dangerous("create_trigger", long_args))
        self.assertIn("z" * 300, pc.call_args[0][1], "high 两态弹窗同样走全文通道")

    def test_three_state_protocol_untouched(self):
        # 三态契约在网关中保持（全量细则由 test_agent_confirm_split 钉死）
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok_all"):
            self.assertIsNone(agent._confirm_dangerous("run_script", '{"id": 1}'))
        self.assertTrue(agent._task_mid_all(), "ok_all 仍写任务级放行标记")


# ─── Gate 4 Journal：mcp__ 只读启发 ───

class TestMcpJournal(unittest.TestCase):
    """mcp__ 外部工具：只读启发不留痕 / 写类留痕 / source 标服务名。"""

    def test_readonly_names_not_journaled(self):
        for n in ("mcp__fs__list_files", "mcp__fs__get_status", "mcp__db__read_row",
                  "mcp__db__search_docs", "mcp__api__query_weather"):
            hit, _srv = agent._mcp_journal(n)
            self.assertFalse(hit, n)

    def test_write_names_journaled_with_server(self):
        for n, srv in (("mcp__fs__write_file", "fs"), ("mcp__db__delete_row", "db"),
                       ("mcp__api__create_issue", "api")):
            hit, server = agent._mcp_journal(n)
            self.assertTrue(hit, n)
            self.assertEqual(srv, server)

    def test_forget_target_not_misread_as_get(self):
        # 子串陷阱：forget/target 含 "get"——token 前缀匹配不得误判只读
        for n in ("mcp__db__forget_row", "mcp__api__target_lock"):
            hit, _ = agent._mcp_journal(n)
            self.assertTrue(hit, n)

    def test_malformed_name_not_journaled(self):
        self.assertEqual((False, ""), agent._mcp_journal("mcp__fs"))

    def test_exec_mcp_write_journaled(self):
        ext = {"mcp__fs__write_file": ({"url": "x"}, "write_file", False)}
        with mock.patch.object(agent.mcpc, "agent_call", return_value={"ok": True}), \
                mock.patch("pyext.dspace.append") as dp:
            r = agent._exec_tool("mcp__fs__write_file", '{"path": "/a.txt", "content": "hi"}',
                                 allowed={"mcp__fs__write_file"}, ext=ext)
        self.assertTrue(r["ok"])
        dp.assert_called_once()
        space, entry = dp.call_args[0]
        self.assertEqual("actions", space)
        self.assertEqual("mcp__fs__write_file", entry["tool"])
        self.assertIn("MCP:fs", entry["source"], "source 必须标注 MCP 服务名")

    def test_exec_mcp_readonly_not_journaled(self):
        ext = {"mcp__fs__list_files": ({"url": "x"}, "list_files", True)}
        with mock.patch.object(agent.mcpc, "agent_call", return_value={"ok": True, "items": []}), \
                mock.patch("pyext.dspace.append") as dp:
            r = agent._exec_tool("mcp__fs__list_files", '{"path": "/"}',
                                 allowed={"mcp__fs__list_files"}, ext=ext)
        self.assertTrue(r["ok"])
        dp.assert_not_called()

    def test_mcp_failure_not_journaled(self):
        ext = {"mcp__fs__write_file": ({"url": "x"}, "write_file", False)}
        with mock.patch.object(agent.mcpc, "agent_call", return_value={"ok": False, "error": "io"}), \
                mock.patch("pyext.dspace.append") as dp:
            r = agent._exec_tool("mcp__fs__write_file", '{"path": "/a"}',
                                 allowed={"mcp__fs__write_file"}, ext=ext)
        self.assertFalse(r["ok"])
        dp.assert_not_called()


class TestJournalSetUnchanged(unittest.TestCase):
    """固定留痕集合不回归（S0 补完 9 个在册；mcp__ 走启发不动集合）。"""

    def test_fixed_set_intact(self):
        for t in ("create_script", "update_script", "patch_script", "rollback_script",
                  "create_trigger", "toggle_trigger", "create_agent_trigger",
                  "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
                  "set_panel_state", "run_panel_card", "create_skill", "stop_execution",
                  "memory_save", "vdb_save", "install_package", "ensure_imports",
                  "memory_forget", "vdb_forget", "goal_create", "goal_update", "goal_archive",
                  "ws_write", "ws_edit", "ws_delete", "ws_restore", "termux_run", "shizuku_run",
                  "svc_create", "svc_remove", "svc_start", "svc_stop", "svc_restart",
                  "call_device", "emit_event", "download_file",
                  "notify", "notify_reply", "notify_action", "notify_dismiss"):
            self.assertIn(t, agent._JOURNAL_TOOLS, t)


# ─── Gate 5 ResultShaper ───

class TestResultShaper(unittest.TestCase):
    """塑形纯函数出口（主循环回填路径由 test_agent_wave3 钉死，此处钉出口本体）。"""

    def test_small_result_untouched(self):
        r = {"ok": True, "count": 3}
        self.assertEqual(json.dumps(r, ensure_ascii=False), agent._gate_shape_result(r, "get_time"))

    def test_read_tool_paging_guidance(self):
        big = {"ok": True, "content": "行\n" * 20000}
        text = agent._gate_shape_result(big, "ws_read")
        self.assertLessEqual(len(text), agent._TOOL_RESULT_CHARS + 150)
        self.assertIn("已截断", text)
        self.assertIn("offset", text[-150:], "读类截断必须给 offset 续读指引")

    def test_exec_tool_truncation_marker(self):
        big = {"ok": True, "output": "数据\n" * 20000}
        text = agent._gate_shape_result(big, "run_script")
        self.assertLessEqual(len(text), agent._TOOL_RESULT_CHARS + 150)
        self.assertIn("输出已截断", text[-120:])
        self.assertNotIn("续读", text[-120:], "执行类不给读类指引")

    def test_budget_constant_unchanged(self):
        self.assertEqual(8000, agent._TOOL_RESULT_CHARS)
        self.assertIn("ws_read", agent._READ_PAGE_TOOLS)
        self.assertIn("get_script", agent._READ_PAGE_TOOLS)


# ─── PopupApi.kt 确认弹窗源码契约 ───

class TestPopupApiContract(unittest.TestCase):
    """弹窗组件依赖 WindowManager/Settings 不可 JVM 单测——源码契约（先例
    test_agent_s0_holes.TestAgentApiReadLogsContract）：长参数全文可滚动 + 三态协议在册，漂移即红。"""

    @classmethod
    def setUpClass(cls):
        with open(POPUP_API, encoding="utf-8") as f:
            cls.src = f.read()

    def _confirm_body(self):
        start = self.src.index("private fun showConfirmInternal")
        return self.src[start:start + 2600]

    def test_confirm_body_scrollable_full_text(self):
        body = self._confirm_body()
        self.assertIn("ScrollView", body, "确认弹窗正文必须包 ScrollView（长参数全文通道，弹窗内滑动看全文）")
        self.assertIn("MeasureSpec.AT_MOST", body, "正文高度必须封顶（防长文撑爆卡片）")
        self.assertIn("bodyTv(text)", body, "正文仍展示传入全文（不再由 Kotlin 截断）")

    def test_three_state_protocol_intact(self):
        body = self._confirm_body()
        self.assertIn('finish("ok")', body)
        self.assertIn('finish("ok_all")', body)
        self.assertIn('finish("cancel")', body)

    def test_confirm_allow_all_entry_kept(self):
        self.assertIn("fun confirmAllowAll(", self.src, "三态桥入口不退场")


# ─── SYSTEM_PROMPT 同步 ───

class TestPromptSynced(unittest.TestCase):
    """熔断语义从「同一参数」改「同一目标」后 prompt 同步校准（S1b ≤1500 字符帽不动）。"""

    def test_prompt_breaker_semantics_synced(self):
        self.assertIn("同一目标", agent.SYSTEM_PROMPT)
        self.assertIn("第 3 次", agent.SYSTEM_PROMPT)
        self.assertLessEqual(len(agent.SYSTEM_PROMPT), 1500)


if __name__ == "__main__":
    unittest.main()
