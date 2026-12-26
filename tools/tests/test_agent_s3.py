# test_agent_s3.py —— S3 规划委派层三项用例：
# 项1 证据制计划：update_plan steps 可选 evidence（≤200）；G5 收尾核验把「标 done 无 evidence」
#     视同 pending（注入「补证据或如实说明」，计入拦截次数；拦满 2 次+最后通牒路径不变）；
#     有 evidence 的 done 正常放行；SYSTEM_PROMPT 工作节奏段已加「标完成时留产物证据」。
# 项2 子代理豁免：_DELEGATE_TLS.depth>0 跳过 G5 拦截与最后通牒直接收尾（结论完整性由父代理
#     评价）；证据制在子代理同样生效（evidence 照记、未闭环 completed=false 照算）但不拦截。
# 项3 think 按后端分流：_is_reasoning_model 纯函数（mimo/qwq/deepseek-r1/o1/o3/o4 + reasoner/
#     reasoning/thinking 标记，保守默认非 reasoning）；推理族后端 think 从 tools 摘除、
#     think nudge 失效；G4 压缩对 think arguments 豁免占位。
# 打桩方式照 test_agent_wave4.py（_exec_tool 真实执行——update_plan 要真写计划 TLS），
# fake_chat 附带捕获每轮 tools 名单（项3 schema 断言用）。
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


def _run_with_chat(scripted, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err) 或异常...]；
    返回 (final, seen, stdout, remember_calls, LLM 调用数)。
    seen=[{"messages": [...], "tool_names": [...]}] 逐轮捕获（tool_names=本轮请求的 schema 名单）。"""
    seen = []

    def fake_chat(messages, *args, **kw):
        seen.append({
            "messages": [dict(m) for m in messages],
            "tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])],
        })
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_chat_ollama", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue(), list(mdb.return_value.remember.call_args_list), len(seen)


def _plan_call(steps):
    return ("", [{"id": "c1", "name": "update_plan",
                  "args_str": json.dumps({"steps": steps}, ensure_ascii=False)}], None)


def _ws_file(rel, content="x"):
    """测试工作区落真实文件（证据机检：路径形态 evidence 查沙箱内存在性）。
    HOME 是全套件进程共享的——登记 _WS_CREATED 由 tearDown 清理（勿用 scripts/ 路径：
    test_capability 的工作区指纹用例对该目录出现敏感）。"""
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


def _tool_call(name, args, cid="c1"):
    return ("", [{"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


class TestEvidencePlan(unittest.TestCase):
    """项1：证据制计划——标 done 无 evidence 视同 pending；有 evidence 放行；拦满路径不变。"""

    @classmethod
    def setUpClass(cls):
        # 剧本驱动：reflector 收尾的额外 chat 调用会吃剧本——本类关停（playbook 行为在 test_playbook 覆盖）
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def tearDown(self):
        agent._set_plan(None)
        _ws_cleanup()

    def test_done_without_evidence_blocks_wrapup(self):
        _ws_file("raw_a.json", "{}")   # 证据机检放行：补的路径证据需真实存在
        _ws_file("report.md", "# r")
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "抓数据源", "status": "done"},
                        {"text": "生成报告", "status": "done"}]),
            ("全部做完了", [], None),          # 标假 done（无证据）→ 应被拦下
            _plan_call([{"text": "抓数据源", "status": "done", "evidence": "raw_a.json"},
                        {"text": "生成报告", "status": "done", "evidence": "report.md"}]),
            ("这次真做完了", [], None),
        ])
        self.assertEqual("这次真做完了", final)
        self.assertEqual(4, n)
        self.assertIn("标完成缺证据，拦下收尾（第 1/2 次）", out)
        # 第 3 次调 LLM 的上下文带着证据核验提示（给「补证据或如实说明」出口，不是硬拦死）
        hints = [str(m.get("content")) for m in seen[2]["messages"]
                 if str(m.get("content", "")).startswith("提示：计划第")]
        self.assertTrue(hints, "应注入缺证据提示")
        self.assertIn("未留产物证据", hints[0])
        self.assertIn("抓数据源", hints[0])
        self.assertIn("如实说明", hints[0])
        self.assertEqual([], remembers, "补证据后真完成（completed=true）不得自动沉淀")

    def test_done_with_evidence_wraps_normally(self):
        _ws_file("out/a.json", "{}")
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "done", "evidence": "out/a.json"}]),
            ("收工", [], None),
        ])
        self.assertEqual("收工", final)
        self.assertEqual(2, n, "done+evidence 不得拦截")
        self.assertNotIn("拦下收尾", out)

    def test_evidence_block_counts_toward_two_strikes(self):
        """缺证据注入计入拦截次数：拦满 2 次 → 通牒（缺证据变体）→ 放行；completed 强制 false。"""
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "done"}]),
            ("收尾一", [], None),          # 拦第 1 次（缺证据）
            ("收尾二", [], None),          # 拦第 2 次（缺证据）
            ("收尾三", [], None),          # 拦满 → 注最后通牒再答一轮
            ("真的收尾", [], None),         # 放行
        ])
        self.assertEqual("真的收尾", final)
        self.assertEqual(5, n)
        self.assertIn("缺证据，拦下收尾（第 1/2 次）", out)
        self.assertIn("缺证据，拦下收尾（第 2/2 次）", out)
        self.assertEqual(1, out.count("注最后通牒"), "拦满路径不变：通牒只注一次")
        # 放行轮上下文带缺证据变体最后通牒
        ult = [str(m.get("content")) for m in seen[-1]["messages"]
               if m.get("role") == "system" and "最后通牒" in str(m.get("content", ""))]
        self.assertEqual(1, len(ult))
        self.assertIn("缺产物证据", ult[0])
        self.assertIn("如实声明", ult[0])
        # 缺证据放行的收尾：经验沉淀强制 completed=false（视同 pending 的账目语义）
        self.assertEqual(1, len(remembers))
        self.assertFalse(remembers[0].args[2]["completed"])

    def test_pending_takes_priority_over_evidence_gap(self):
        """pending 与缺证据并存时：拦截提示走既有「未完成」变体（行为不回归）。"""
        _ws_file("out/100.py", "print(1)")
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "写代码", "status": "done"},
                        {"text": "试跑验证", "status": "pending"}]),
            ("做完了", [], None),
            _plan_call([{"text": "写代码", "status": "done", "evidence": "out/100.py"},
                        {"text": "试跑验证", "status": "done", "evidence": "试跑 ok"}]),
            ("全部完成", [], None),
        ])
        self.assertEqual("全部完成", final)
        self.assertEqual(4, n)
        self.assertIn("步未完成，拦下收尾（第 1/2 次）", out)
        # 拦截提示（第 3 次调 LLM 的上下文）走既有「未完成」变体，不混缺证据文案
        hints = [str(m.get("content")) for m in seen[2]["messages"]
                 if str(m.get("content", "")).startswith("提示：计划第")]
        self.assertTrue(hints)
        self.assertIn("试跑验证", hints[0])
        self.assertIn("未完成", hints[0])
        self.assertNotIn("未留产物证据", hints[0], "pending 优先，不混缺证据文案")

    def test_update_plan_evidence_normalized(self):
        """evidence 归一化：截 200、空白丢弃、非 done 步骤也可带；不进 _format_plan 注入文本。"""
        r = agent._ti_update_plan({"steps": [
            {"text": "a", "status": "done", "evidence": "证" * 300},
            {"text": "b", "status": "done", "evidence": "   "},
            {"text": "c", "status": "in_progress", "evidence": "进行中笔记"},
        ]})
        self.assertTrue(r["ok"])
        steps = agent._plan()
        self.assertEqual(200, len(steps[0]["evidence"]))
        self.assertNotIn("evidence", steps[1], "空白 evidence 不留存")
        self.assertEqual("进行中笔记", steps[2]["evidence"])
        self.assertNotIn("进行中笔记", agent._format_plan(steps),
                         "evidence 不进计划注入文本（省 token）")
        self.assertIn("产物证据", json.dumps(
            [t for t in agent.TOOLS if t["function"]["name"] == "update_plan"],
            ensure_ascii=False), "schema 应带 evidence 字段说明")

    def test_system_prompt_mentions_evidence(self):
        self.assertIn("标完成时留产物证据", agent.SYSTEM_PROMPT)
        self.assertLessEqual(len(agent.SYSTEM_PROMPT), 1500)


class TestEvidenceMachineCheck(unittest.TestCase):
    """证据机检（机检替代自报）：路径形态查沙箱存在性 / logId 形态查桥 readLogs /
    纯文本放行标注未机检 / 机检失败视同无 evidence（注入「产物证据核验失败」）。"""

    def tearDown(self):
        agent._set_plan(None)
        _ws_cleanup()

    def test_missing_path_evidence_blocks_wrapup(self):
        """编假路径证据（产物不存在）→ 视同无证据拦下；补真实路径证据后放行。"""
        _ws_file("real/report.md", "# 真报告")
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "生成报告", "status": "done", "evidence": "产物：ghost/report.md"}]),
            ("做完了", [], None),          # 机检失败 → 拦
            _plan_call([{"text": "生成报告", "status": "done", "evidence": "real/report.md"}]),
            ("真做完了", [], None),         # 机检放行
        ])
        self.assertEqual("真做完了", final)
        self.assertEqual(4, n)
        self.assertIn("产物证据核验失败，拦下收尾（第 1/2 次）", out)
        self.assertIn("不存在或越界", out)
        hints = [str(m.get("content")) for m in seen[2]["messages"]
                 if str(m.get("content", "")).startswith("提示：计划第")]
        self.assertTrue(hints and "产物证据核验失败" in hints[0], "注入文案=核验失败变体")
        self.assertIn("如实说明", hints[0], "纯查询步骤的如实说明出口保留")
        self.assertEqual([], remembers, "补真证据后真完成不沉淀")

    def test_escape_path_fails_check(self):
        """越界路径（../ 逃逸）经沙箱解析失败=核验失败（防逃逸）。"""
        self.assertFalse(agent._verify_evidence("../etc/passwd"))
        self.assertFalse(agent._verify_evidence("/etc/passwd"))

    def test_logid_evidence_via_bridge(self):
        """logId 形态（纯数字/带标签前缀）→ 桥 readLogs 存在性；不存在=核验失败。"""
        with mock.patch.object(agent, "_bridge_tool", return_value={"ok": True, "id": 100}):
            self.assertTrue(agent._verify_evidence("100"))
            self.assertTrue(agent._verify_evidence("logId:100"))
        with mock.patch.object(agent, "_bridge_tool", return_value={"ok": False, "error": "日志不存在 id=9"}):
            self.assertFalse(agent._verify_evidence("9"))
        # 桥不可达（host 无桥环境）→ 放行标注未机检，不拦死收尾
        with mock.patch.object(agent, "_bridge_tool", side_effect=RuntimeError("no bridge")):
            self.assertTrue(agent._verify_evidence("100"))

    def test_text_evidence_passes_unverified(self):
        """纯文本说明（无路径/logId 形态）→ 放行并标注「未机检」——纯查询步骤出口不破坏。"""
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "盘点脚本", "status": "done", "evidence": "共 3 个脚本，已如实核对"}]),
            ("盘点完毕", [], None),
        ])
        self.assertEqual("盘点完毕", final)
        self.assertEqual(2, n, "纯文本证据放行不拦截")
        self.assertIn("未机检", out)
        self.assertEqual([], remembers)


class TestDelegateWrapExemption(unittest.TestCase):
    """项2：子代理（depth>0）豁免 G5 拦截与最后通牒；证据制同样生效但只记录。"""

    @classmethod
    def setUpClass(cls):
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def tearDown(self):
        agent._set_plan(None)
        for attr in ("active", "depth"):
            if getattr(agent._DELEGATE_TLS, attr, None) is not None:
                delattr(agent._DELEGATE_TLS, attr)

    def test_subagent_skips_g5_interception(self):
        agent._DELEGATE_TLS.depth = 1   # 模拟子代理线程（_ti_delegate._work 同套路）
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "查 A", "status": "done", "evidence": "a 结论"},
                        {"text": "查 B", "status": "pending"}]),
            ("查到这些，B 没查完", [], None),   # 主代理此处必被拦；子代理直接放行
        ])
        self.assertEqual("查到这些，B 没查完", final)
        self.assertEqual(2, n, "子代理不得被 G5 吃掉轮次")
        self.assertIn("豁免拦截", out)
        self.assertNotIn("拦下收尾", out)
        self.assertNotIn("最后通牒", out)
        # 账目语义不变：未闭环收尾 completed=false 照记（结论完整性由父代理评价）
        self.assertEqual(1, len(remembers))
        self.assertFalse(remembers[0].args[2]["completed"])

    def test_subagent_evidence_still_recorded(self):
        agent._DELEGATE_TLS.depth = 2
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "盘点脚本", "status": "done", "evidence": "共 3 个脚本"}]),
            ("盘点完毕", [], None),
        ])
        self.assertEqual("盘点完毕", final)
        steps = agent._plan()
        self.assertEqual("共 3 个脚本", steps[0]["evidence"], "子代理 evidence 照记")
        self.assertEqual([], remembers, "全闭环（done+evidence）成功收尾不沉淀")

    def test_main_agent_still_blocked(self):
        """对照：depth=0（主代理）既有拦截语义不变。"""
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "pending"}]),
            ("收尾一", [], None),
            _plan_call([{"text": "步骤一", "status": "done", "evidence": "done"}]),
            ("收工", [], None),
        ])
        self.assertEqual("收工", final)
        self.assertIn("拦下收尾（第 1/2 次）", out)


class TestReasoningModelRouting(unittest.TestCase):
    """项3：_is_reasoning_model 纯函数 + 推理族后端 think 摘除/nudge 失效 + 压缩豁免。"""

    @classmethod
    def setUpClass(cls):
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def tearDown(self):
        agent._set_plan(None)

    def test_is_reasoning_model_table(self):
        cases = [
            ("mimo-v2.5", True), ("mimo-v1", True),                    # 内置 MiMo 全系推理
            ("o1-preview", True), ("o1-mini", True), ("o3-mini", True),
            ("o4-mini", True), ("openai/o1", True),
            ("deepseek-r1", True), ("deepseek-r1-distill-qwen-32b", True),
            ("deepseek-reasoner", True),
            ("qwq-32b", True), ("qwq-plus", True),
            ("qwen3-235b-a22b-thinking-2507", True),                   # thinking 标记
            ("some-reasoning-model", True),                            # reasoning 标记
            # 非推理族（保守默认）
            ("gpt-4o", False), ("gpt-4o-mini", False),                 # 4o 不得误命中 o1/o3/o4
            ("deepseek-v3", False), ("deepseek-chat", False),
            ("qwen2.5-coder:3b", False), ("qwen3-32b", False),
            ("glm-4.5", False), ("kimi-k2", False),
            (None, False), ("", False), ("   ", False),
        ]
        for name, want in cases:
            self.assertEqual(want, agent._is_reasoning_model(name), name)

    def test_effective_model_name_fallback_chain(self):
        # 缺省内置端点 = mimo 推理族（与 _chat_openai 的 model or DEFAULT_MODEL 同链）
        self.assertEqual("mimo-v2.5", agent._effective_model_name("openai", None, None))
        self.assertEqual("deepseek-r1", agent._effective_model_name("openai", "deepseek-r1", None))
        self.assertEqual("qwen2.5-coder:3b", agent._effective_model_name("ollama", None, None))
        self.assertEqual("qwq-32b", agent._effective_model_name("ollama", None, "qwq-32b"))

    def test_reasoning_backend_drops_think_schema(self):
        # 显式推理族模型
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)],
                                                        openai_model="deepseek-r1")
        self.assertNotIn("think", seen[0]["tool_names"], "推理族后端不得发 think schema")
        self.assertIn("推理族后端", out)
        # 缺省内置端点（mimo-v2.5）同样摘除
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)])
        self.assertNotIn("think", seen[0]["tool_names"], "缺省 mimo 端点属推理族")
        # 非推理族保留
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)], openai_model="gpt-4o")
        self.assertIn("think", seen[0]["tool_names"])
        self.assertNotIn("推理族后端", out)
        # Ollama 缺省本地小模型保留
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)], provider="ollama")
        self.assertIn("think", seen[0]["tool_names"])
        # Ollama 配推理族模型同样摘除
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)],
                                                        provider="ollama", ollama_model="qwq-32b")
        self.assertNotIn("think", seen[0]["tool_names"])

    def test_think_nudge_disabled_on_reasoning_backend(self):
        # 确定性停滞（固定结果×4）：v2 停滞信号确实命中，但推理族后端 nudge 被摘除
        fixed = lambda _a: {"ok": True, "time": "固定"}
        with mock.patch.dict(agent._DISPATCH, {"get_time": fixed}):
            final, seen, out, remembers, n = _run_with_chat(
                [_tool_call("get_time", {})] * 4 + [("完成", [], None)], openai_model="deepseek-r1")
        self.assertEqual("完成", final)
        for snap in seen:
            self.assertFalse(any("连续多轮没有实质进展" in str(m.get("content", ""))
                                 for m in snap["messages"]),
                             "推理族后端 think nudge 自然失效")

    def test_think_nudge_still_fires_on_plain_backend(self):
        """对照（v2 停滞检测）：非推理族后端连续 2 轮「无写入+结果签名重复」→ nudge 照注。"""
        fixed = lambda _a: {"ok": True, "time": "固定"}
        with mock.patch.dict(agent._DISPATCH, {"get_time": fixed}):
            final, seen, out, remembers, n = _run_with_chat(
                [_tool_call("get_time", {})] * 4 + [("完成", [], None)], openai_model="gpt-4o")
        self.assertEqual("完成", final)
        self.assertTrue(any("连续多轮没有实质进展" in str(m.get("content", ""))
                            for m in seen[-1]["messages"]))

    def test_think_nudge_not_fired_when_progressing(self):
        """v2：顺畅推进不打扰——查询结果每轮在变（轮询有进展）→ 不注 nudge。"""
        counter = [0]

        def varied(_a):
            counter[0] += 1
            return {"ok": True, "time": "第%d次" % counter[0]}
        with mock.patch.dict(agent._DISPATCH, {"get_time": varied}):
            final, seen, out, remembers, n = _run_with_chat(
                [_tool_call("get_time", {})] * 4 + [("完成", [], None)], openai_model="gpt-4o")
        self.assertEqual("完成", final)
        for snap in seen:
            self.assertFalse(any("连续多轮没有实质进展" in str(m.get("content", ""))
                                 for m in snap["messages"]),
                             "结果在变=有进展，不得打扰")

    def test_think_nudge_not_fired_with_write_rounds(self):
        """v2：有写入类动作（ws_write）的轮次=有进展——即使查询结果重复也不注 nudge。"""
        fixed = lambda _a: {"ok": True, "scripts": []}
        with mock.patch.dict(agent._DISPATCH, {"list_scripts": fixed}):
            final, seen, out, remembers, n = _run_with_chat([
                _tool_call("list_scripts", {}),
                _tool_call("ws_write", {"path": "note.txt", "content": "x"}),
                _tool_call("ws_write", {"path": "note.txt", "content": "y"}),
                ("完成", [], None)], openai_model="gpt-4o")
        self.assertEqual("完成", final)
        for snap in seen:
            self.assertFalse(any("连续多轮没有实质进展" in str(m.get("content", ""))
                                 for m in snap["messages"]))

    def test_think_nudge_once_per_streak(self):
        """每 streak 只提示一次：停滞持续不再轰炸；进展打断后新 streak 可再提示。"""
        fixed = lambda _a: {"ok": True, "time": "固定"}
        with mock.patch.dict(agent._DISPATCH, {"get_time": fixed}):
            final, seen, out, remembers, n = _run_with_chat(
                [_tool_call("get_time", {})] * 6 + [("完成", [], None)], openai_model="gpt-4o")
        self.assertEqual("完成", final)
        nudges = [m for m in seen[-1]["messages"]
                  if "连续多轮没有实质进展" in str(m.get("content", ""))]
        self.assertEqual(1, len(nudges), "同一 streak 内 nudge 只注一次（后续停滞轮不重复注）")

    def test_think_nudge_new_streak_after_progress(self):
        """streak 语义完整：写入动作打断停滞后，新的停滞 streak 允许再次提示（不是全任务只一次）。
        #L3 起注入先去重：陈旧 nudge 不留存（system 消息压缩豁免，无限堆积吃预算），
        re-prompt 语义不变——两次 streak 各有一轮带着 nudge，末尾只留最新一条。"""
        fixed = lambda _a: {"ok": True, "time": "固定"}
        with mock.patch.dict(agent._DISPATCH, {"get_time": fixed}):
            final, seen, out, remembers, n = _run_with_chat(
                [_tool_call("get_time", {})] * 3 +                     # 停滞 streak#1 → nudge#1
                [_tool_call("ws_write", {"path": "note.txt", "content": "x"})] +   # 有进展打断
                [_tool_call("get_time", {})] * 3 +                     # 新停滞 streak → nudge#2
                [("完成", [], None)], openai_model="gpt-4o")
        self.assertEqual("完成", final)
        rounds_with_nudge = sum(1 for snap in seen
                                if any("连续多轮没有实质进展" in str(m.get("content", ""))
                                       for m in snap["messages"]))
        self.assertGreaterEqual(rounds_with_nudge, 2, "进展打断后新 streak 再次提示（每 streak 一次语义）")
        nudges_final = [m for m in seen[-1]["messages"]
                        if "连续多轮没有实质进展" in str(m.get("content", ""))]
        self.assertEqual(1, len(nudges_final), "陈旧 nudge 注入前去重，上下文只留最新一条（#L3）")

    def test_compress_exempts_think_arguments(self):
        think_args = json.dumps({"thought": "锚" * 500}, ensure_ascii=False)
        code_args = json.dumps({"code": "x" * 1000}, ensure_ascii=False)
        msgs = [
            {"role": "system", "content": "s"},
            {"role": "assistant", "content": "", "tool_calls": [
                {"id": "t1", "type": "function",
                 "function": {"name": "think", "arguments": think_args}},
                {"id": "t2", "type": "function",
                 "function": {"name": "create_script", "arguments": code_args}}]},
            {"role": "tool", "tool_call_id": "t1", "content": "{}"},
            {"role": "tool", "tool_call_id": "t2", "content": "{}"},
        ] + [{"role": "user", "content": "近 %d" % i} for i in range(12)]
        changed = agent._compress_context(msgs, keep_last=12)
        self.assertGreater(changed, 0)
        tcs = {tc["id"]: tc for tc in msgs[1]["tool_calls"]}
        self.assertEqual(think_args, tcs["t1"]["function"]["arguments"],
                         "think 思考原文豁免占位（最需要锚定时不得蒸发）")
        self.assertEqual(agent._ARGS_COMPRESSED, tcs["t2"]["function"]["arguments"],
                         "其他工具长参数照压")
        # 幂等：重压后 think 原文仍在
        agent._compress_context(msgs, keep_last=12)
        self.assertEqual(think_args, tcs["t1"]["function"]["arguments"])


class TestPlanSlot(unittest.TestCase):
    """项4 计划槽移位（保前缀缓存）：计划消息挪到消息列表尾部原位更新同一槽——
    AGENT.md/记忆/技能/API 索引等静态前缀保持不动；压缩遍历逻辑兼容（system 角色永不压）。"""

    def tearDown(self):
        agent._set_plan(None)
        _ws_cleanup()

    def _done_plan(self):
        return _plan_call([{"text": "步骤一", "status": "done", "evidence": "已如实核对"}])

    def test_plan_message_lives_at_tail(self):
        final, seen, out, remembers, n = _run_with_chat([
            self._done_plan(),
            _tool_call("get_time", {}),
            ("收工", [], None),
        ])
        self.assertEqual("收工", final)
        self.assertEqual(3, n)
        r3 = seen[2]["messages"]
        # 计划消息在尾部（最新 user/工具结果之后、下次 LLM 调用前），不再钉在位置 1
        self.assertEqual("system", r3[-1].get("role"))
        self.assertTrue(str(r3[-1].get("content", "")).startswith(agent._PLAN_MARKER),
                        "计划槽必须压在消息列表尾部")
        self.assertFalse(str(r3[1].get("content", "")).startswith(agent._PLAN_MARKER),
                         "位置 1 不再是计划槽（旧行为摧毁其后全部前缀缓存）")
        # 同一槽原位更新：全上下文只有一条计划消息
        plans = [m for m in r3 if str(m.get("content", "")).startswith(agent._PLAN_MARKER)]
        self.assertEqual(1, len(plans))

    def test_static_prefix_order_unchanged(self):
        """静态前缀（SYSTEM_PROMPT/工具分级/API 索引 + user）顺序不动——计划槽移位不碰前缀。
        心智层 MindContext 注入（S1 环境/S5 关系/S2b 画像）是前置可选 system 块，断言时剔除。"""
        final, seen, out, remembers, n = _run_with_chat([
            self._done_plan(), _tool_call("get_time", {}), ("收工", [], None)])
        r3 = seen[2]["messages"]
        self.assertEqual(agent.SYSTEM_PROMPT, r3[0].get("content"))
        _MINDCTX_PREFIXES = ("（你知道以下现场情况", "你们的关系：", "关于用户的长期画像")
        core = [m for m in r3 if not str(m.get("content", "")).startswith(_MINDCTX_PREFIXES)]
        roles = [m.get("role") for m in core[:4]]
        self.assertEqual(["system", "system", "system", "user"], roles)
        self.assertTrue(str(core[1].get("content", "")).startswith("工具分级加载"))
        self.assertTrue(str(core[2].get("content", "")).startswith("内置 API 权威索引"))
        self.assertEqual("测试任务", core[3].get("content"))

    def test_plan_slot_survives_compression(self):
        """压缩兼容：小预算强制每轮压缩——计划槽（system 角色）永不压、内容完整、仍在尾部。"""
        counter = [0]

        def big_varied(_a):
            counter[0] += 1
            # 长且逐轮变化的结果：凑满保留区外条目让压缩真实发生，同时避开空转熔断
            return {"ok": True, "time": "第%d次 " % counter[0] + "数" * 260}
        with mock.patch.dict(agent._DISPATCH, {"get_time": big_varied}):
            final, seen, out, remembers, n = _run_with_chat(
                [self._done_plan()] + [_tool_call("get_time", {})] * 8 + [("收工", [], None)],
                context_budget_chars=10)
        self.assertEqual("收工", final)
        self.assertIn("上下文已压缩", out, "压缩确实发生过（前置条件）")
        last = seen[-1]["messages"]
        plans = [m for m in last if str(m.get("content", "")).startswith(agent._PLAN_MARKER)]
        self.assertEqual(1, len(plans), "压缩后仍只有一条计划消息")
        self.assertEqual("system", plans[0].get("role"))
        self.assertIn("步骤一", str(plans[0].get("content")), "压缩不压 system 计划槽——内容完整")
        self.assertIs(last[-1], plans[0], "压缩后计划槽仍在尾部原位更新")
        compressed = [m for m in last if str(m.get("content", "")).endswith("（早期结果已压缩）")]
        self.assertTrue(compressed, "旧 tool 结果确实被压缩（计划槽豁免有对照）")


if __name__ == "__main__":
    unittest.main()
