# test_agent_delegate.py —— delegate 分级委派体系用例（可写委派/多级委派/并发闸/截断落盘/确认闸/可观测）。
# 打桩方式照 test_agent_wave2.py：mock.patch.object 桩 agent.run（子代理线程内执行体）与落盘助手，
# redirect_stdout 捕获 __PA__ 事件断言 stage 上屏。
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


def _pa_events(stdout_text):
    """stdout 里的 __PA__ 事件清单（JSON 解析失败的行跳过）。"""
    out = []
    for line in stdout_text.splitlines():
        if line.startswith("__PA__"):
            try:
                out.append(json.loads(line[len("__PA__"):]))
            except Exception:
                pass
    return out


class _TlsGuard(unittest.TestCase):
    """委派线程本地/全局计数复位：用例间不串台。"""

    def tearDown(self):
        for attr in ("active", "depth"):
            if getattr(agent._DELEGATE_TLS, attr, None) is not None:
                delattr(agent._DELEGATE_TLS, attr)
        agent._DELEGATE_ACTIVE[0] = 0


class TestWriteWhitelist(_TlsGuard):
    """write 白名单构成：产物面齐全、危险/执行/外发/删除族一律不在、成员真实注册。"""

    def test_extra_is_all_low_risk(self):
        self.assertFalse(set(agent._DELEGATE_WRITE_EXTRA) & set(agent._DANGER_LEVEL),
                         "write 追加面不得含任何需确认工具（子代理线程弹不了确认窗）")

    def test_extra_covers_artifact_tools(self):
        for t in ("create_script", "update_script",
                  "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
                  "ws_write", "ws_edit",
                  "memory_save", "vdb_save",
                  "goal_update"):
            self.assertIn(t, agent._DELEGATE_WRITE_EXTRA, t)

    def test_create_skill_excluded_since_e2(self):
        # E2 起 create_skill 入 _DANGER_LEVEL mid（技能沉淀需主代理弹窗确认），
        # 子代理 write 面不再持有——需沉淀技能时由子代理写进结论、主代理直接调用
        self.assertNotIn("create_skill", agent._DELEGATE_WRITE_EXTRA)
        self.assertEqual("mid", agent._DANGER_LEVEL["create_skill"])

    def test_goal_create_archive_excluded_since_s0(self):
        # S0 起 goal_create/goal_archive 入 _DANGER_LEVEL mid（创建=每日自主烧 token 的执行面、
        # 归档=停引擎无 unarchive 反向出口），与 create_skill E2 排除同原则——回主代理弹窗；
        # goal_update 仍 low（纯数据备注），留在写面
        self.assertNotIn("goal_create", agent._DELEGATE_WRITE_EXTRA)
        self.assertNotIn("goal_archive", agent._DELEGATE_WRITE_EXTRA)
        self.assertEqual("mid", agent._DANGER_LEVEL["goal_create"])
        self.assertEqual("mid", agent._DANGER_LEVEL["goal_archive"])
        self.assertIn("goal_update", agent._DELEGATE_WRITE_EXTRA)

    def test_extra_excludes_dangerous_families(self):
        banned = (
            # 删除/回滚/遗忘（rollback_script 修复操作留主代理，与 create_skill 排除同原则）
            "ws_delete", "ws_restore", "rollback_script", "memory_forget", "vdb_forget",
            # 执行面（mid 确认族，产物由主代理试跑验收）
            "run_script", "ws_run", "run_workflow", "run_panel_card",
            "run_webapp_script", "verify_webapp", "ensure_imports", "install_package",
            "stop_execution",
            # 触发器/通知外发/远程写/系统态（high 确认族与外发面）
            "create_trigger", "toggle_trigger", "create_agent_trigger",
            "notify_reply", "notify_action", "notify_dismiss",
            "call_device", "emit_event", "download_file",
            # 目标引擎执行面（S0 起 mid 确认族：创建烧 token/归档停引擎，回主代理弹窗）
            "goal_create", "goal_archive",
            "termux_run", "screen_act", "set_panel_state", "submit_proposal",
        )
        for t in banned:
            self.assertNotIn(t, agent._DELEGATE_WRITE_EXTRA, t)

    def test_extra_members_registered(self):
        names = {t["function"]["name"] for t in agent.TOOLS}
        self.assertFalse(set(agent._DELEGATE_WRITE_EXTRA) - names,
                         "write 白名单引用了未注册工具")

    def test_write_mode_passes_union_whitelist(self):
        captured = {}

        def fake_run(task, **kw):
            captured.update(kw)
            return "好"

        with mock.patch.object(agent, "run", side_effect=fake_run):
            r = agent._ti_delegate({"task": "写个脚本", "mode": "write"})
        self.assertTrue(r["ok"], r)
        expect = set(agent._DELEGATE_TOOLS) | set(agent._DELEGATE_WRITE_EXTRA) | {"delegate"}
        self.assertEqual(expect, set(captured["allowed_tools"]))
        self.assertIn("可写", str(captured.get("source")), "行动留痕来源应带模式")

    def test_invalid_mode_rejected(self):
        r = agent._ti_delegate({"task": "x", "mode": "admin"})
        self.assertFalse(r["ok"])
        self.assertIn("readonly", r["error"])

    def test_default_mode_is_readonly(self):
        captured = {}

        def fake_run(task, **kw):
            captured.update(kw)
            return "好"

        with mock.patch.object(agent, "run", side_effect=fake_run):
            agent._ti_delegate({"task": "看一眼"})
        self.assertEqual(set(agent._DELEGATE_TOOLS) | {"delegate"}, set(captured["allowed_tools"]))


class TestDelegateDepth(_TlsGuard):
    """多级委派：深度上限 2、轮数随层递减（8→5）、第 2 层白名单去掉 delegate。"""

    def test_allowed_by_depth(self):
        d1 = agent._delegate_allowed("readonly", 1)
        d2 = agent._delegate_allowed("readonly", 2)
        self.assertIn("delegate", d1, "第 1 层可再委派")
        self.assertNotIn("delegate", d2, "第 2 层禁止再委派")
        self.assertNotIn("delegate", agent._delegate_allowed("write", 2))

    def test_depth_limit_refused_without_thread(self):
        agent._DELEGATE_TLS.depth = 2  # 模拟身处第 2 层
        with mock.patch.object(agent, "run") as mr:
            r = agent._ti_delegate({"task": "再派一层"})
        self.assertFalse(r["ok"])
        self.assertIn("深度上限", r["error"])
        self.assertFalse(mr.called, "超深度不得启动子代理线程")
        self.assertEqual(0, agent._DELEGATE_ACTIVE[0], "超深度不得占并发槽")

    def test_rounds_shrink_by_depth(self):
        rounds = []

        def fake_run(task, **kw):
            rounds.append(kw.get("max_rounds"))
            return "好"

        with mock.patch.object(agent, "run", side_effect=fake_run):
            agent._ti_delegate({"task": "x", "max_rounds": 99})
        agent._DELEGATE_TLS.depth = 1  # 模拟身处第 1 层 → 子代理是第 2 层
        with mock.patch.object(agent, "run", side_effect=fake_run):
            agent._ti_delegate({"task": "y", "max_rounds": 99})
        self.assertEqual([8, 5], rounds, "第 1 层钳 8、第 2 层钳 5")

    def test_nested_delegate_end_to_end(self):
        """外层子代理（第 1 层）在线程内再派内层（第 2 层）：两轮数/白名单逐级收紧。"""
        seen = []

        def fake_run(task, **kw):
            seen.append({"task": task, "max_rounds": kw.get("max_rounds"),
                         "allowed": set(kw.get("allowed_tools") or ())})
            if task == "外层任务":
                inner = agent._ti_delegate({"task": "内层任务"})
                return "外层结论，内层说：%s" % (inner.get("answer") or inner.get("error"))
            return "内层结论"

        with mock.patch.object(agent, "run", side_effect=fake_run):
            r = agent._ti_delegate({"task": "外层任务"})
        self.assertTrue(r["ok"], r)
        self.assertIn("内层结论", r["answer"])
        self.assertEqual(2, len(seen))
        outer, inner = seen[0], seen[1]
        self.assertEqual(8, outer["max_rounds"])
        self.assertEqual(5, inner["max_rounds"])
        self.assertIn("delegate", outer["allowed"])
        self.assertNotIn("delegate", inner["allowed"], "第 2 层不得再委派")


class TestDelegateConcurrency(_TlsGuard):
    """全局并发闸：≥3 个在跑即拒绝新委派；正常完成槽位回落。"""

    def test_busy_when_pool_full(self):
        agent._DELEGATE_ACTIVE[0] = agent._DELEGATE_MAX_CONCURRENT
        with mock.patch.object(agent, "run") as mr:
            r = agent._ti_delegate({"task": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("繁忙", r["error"])
        self.assertFalse(mr.called)

    def test_slot_released_after_done(self):
        with mock.patch.object(agent, "run", return_value="好"):
            r = agent._ti_delegate({"task": "x"})
        self.assertTrue(r["ok"])
        self.assertEqual(0, agent._DELEGATE_ACTIVE[0], "完成后并发槽必须回落")

    def test_slot_released_on_error(self):
        with mock.patch.object(agent, "run", side_effect=RuntimeError("炸")):
            r = agent._ti_delegate({"task": "x"})
        self.assertFalse(r["ok"])
        self.assertEqual(0, agent._DELEGATE_ACTIVE[0])


class TestDelegateReport(_TlsGuard):
    """结果通道：2500 阈值（answer+前置键整体 <3000，远低于主循环 8000 截断线）、超出落盘工作区
    shared/delegate/、回摘要+路径（键序前置：路径截断后仍可见）；落盘失败如实标注。"""

    def test_overflow_writes_full_report_to_workspace(self):
        full = "头" + "数据" * 5000 + "尾"  # 10001 字符
        with mock.patch.object(agent, "run", return_value=full):
            r = agent._ti_delegate({"task": "产出长报告"})
        self.assertTrue(r["ok"], r)
        self.assertTrue(r["truncated"])
        self.assertEqual(agent._DELEGATE_ANSWER_CHARS, len(r["answer"]))
        rel = r.get("full_report")
        self.assertTrue(rel and rel.startswith("shared/delegate/"), r)
        from pyext import workspace
        fp = os.path.join(workspace.ws_root(), rel)
        self.assertTrue(os.path.isfile(fp), "落盘文件必须真实存在")
        with open(fp, encoding="utf-8") as f:
            disk = f.read()
        self.assertIn("尾", disk[-50:], "落盘必须是全文而非截断版")
        self.assertIn("全文 %d 字符" % len(full), disk)

    def test_result_json_fits_main_loop_budget(self):
        """P0-3：delegate 结果整体 ≤3000（远低于主循环 tool 结果 8000 截断线，双截断口径不打架）；
        键序前置——即使被裁一刀，full_report 路径与 ws_read 指引仍在前段可见。"""
        full = "数据" * 5000
        with mock.patch.object(agent, "run", return_value=full):
            r = agent._ti_delegate({"task": "产出长报告"})
        text = json.dumps(r, ensure_ascii=False)
        self.assertLessEqual(len(text), 3000, "answer≤2500 + 前置键后整体必须装进 3000 预算")
        self.assertLess(text.index('"full_report"'), text.index('"answer"'),
                        "落盘路径必须排在 answer 前（dict 序=json 序，截断后仍可见）")
        self.assertIn("ws_read", text[:1000], "ws_read 指引必须在前段")
        clipped = text[:3000]
        self.assertIn("full_report", clipped)
        self.assertIn("ws_read", clipped)

    def test_report_write_failure_degrades_gracefully(self):
        full = "长" * 9000
        with mock.patch.object(agent, "run", return_value=full), \
                mock.patch("pyext.workspace.write_file", return_value={"ok": False, "error": "盘满"}):
            r = agent._ti_delegate({"task": "产出长报告"})
        self.assertTrue(r["ok"], r)
        self.assertTrue(r["truncated"])
        self.assertNotIn("full_report", r)
        self.assertIn("落盘失败", r["note"])

    def test_short_answer_no_file(self):
        with mock.patch.object(agent, "run", return_value="短结论"), \
                mock.patch.object(agent, "_write_delegate_report") as wr:
            r = agent._ti_delegate({"task": "x"})
        self.assertFalse(r["truncated"])
        self.assertFalse(wr.called, "未超阈值不得落盘")
        self.assertIn("第1层", r["message"], "层级/模式/耗时应进结果摘要（日志步骤 brief）")


class TestDelegateConfirmGuard(_TlsGuard):
    """危险确认闸对子代理 fail-closed：线程标记下需确认工具一律拒绝并说明原因，主线程不受影响。"""

    def test_confirm_tools_refused_in_delegate_thread(self):
        agent._DELEGATE_TLS.active = True
        with mock.patch.object(agent, "_confirm_dangerous") as cd, \
                mock.patch.dict(agent._DISPATCH, {"run_script": lambda a: {"ok": True}}):
            r = agent._exec_tool("run_script", json.dumps({"id": 1}))
        self.assertFalse(r["ok"])
        self.assertIn("确认通道不可用", r["error"])
        self.assertIn("主代理", r["error"])
        self.assertFalse(r["recoverable"], "确认类拒绝必须标不可自愈（防子代理换参重试）")
        self.assertFalse(cd.called, "子代理线程根本不该走到弹窗确认")

    def test_whitelist_preauth_does_not_bypass_guard(self):
        """白名单预授权路径（allowed 非空跳过 _confirm_dangerous）同样被闸。"""
        agent._DELEGATE_TLS.active = True
        r = agent._exec_tool("termux_run", "{}", allowed={"termux_run"})
        self.assertFalse(r["ok"])
        self.assertIn("确认通道不可用", r["error"])

    def test_mcp_tools_refused_in_delegate_thread(self):
        agent._DELEGATE_TLS.active = True
        ext = {"mcp__srv__write": ("http://x", "srv", False)}
        r = agent._exec_tool("mcp__srv__write", "{}", allowed={"mcp__srv__write"}, ext=ext)
        self.assertFalse(r["ok"])
        self.assertIn("确认通道不可用", r["error"])

    def test_main_thread_unaffected(self):
        with mock.patch.object(agent, "_confirm_dangerous", return_value=None) as cd, \
                mock.patch.dict(agent._DISPATCH, {"run_script": lambda a: {"ok": True, "output": "跑完了"}}):
            r = agent._exec_tool("run_script", json.dumps({"id": 1}))
        self.assertTrue(r["ok"], r)
        self.assertTrue(cd.called, "主线程仍走既有弹窗确认通道")


class TestDelegateObservability(_TlsGuard):
    """可观测：委派 start/finish 发 __PA__ stage 事件（带层级/模式）；嵌套层事件带 delegate 标记。"""

    def test_stage_events_carry_mode_and_depth(self):
        buf = io.StringIO()
        with mock.patch.object(agent, "run", return_value="结论"):
            with redirect_stdout(buf):
                agent._ti_delegate({"task": "盘点脚本库现状"})
        stages = [e for e in _pa_events(buf.getvalue()) if e.get("type") == "stage"]
        names = [e.get("name") or "" for e in stages]
        self.assertTrue(any("子代理·盘点脚本库现" in n and "第1层" in n and "只读" in n
                            for n in names), names)
        self.assertTrue(any("完成" in n for n in names), names)

    def test_write_mode_and_nested_depth_in_stage(self):
        agent._DELEGATE_TLS.active = True
        agent._DELEGATE_TLS.depth = 1
        buf = io.StringIO()
        with mock.patch.object(agent, "run", return_value="结论"):
            with redirect_stdout(buf):
                agent._ti_delegate({"task": "写产物", "mode": "write"})
        stages = [e for e in _pa_events(buf.getvalue()) if e.get("type") == "stage"]
        names = [e.get("name") or "" for e in stages]
        self.assertTrue(any("第2层" in n and "可写" in n for n in names), names)
        self.assertTrue(all(e.get("delegate") for e in stages),
                        "子代理线程发出的 stage 必须带 delegate=true 来源标记")

    def test_failure_stage_event(self):
        buf = io.StringIO()
        with mock.patch.object(agent, "run", side_effect=RuntimeError("炸")):
            with redirect_stdout(buf):
                r = agent._ti_delegate({"task": "会炸的任务"})
        self.assertFalse(r["ok"])
        stages = [e for e in _pa_events(buf.getvalue()) if e.get("type") == "stage"]
        self.assertTrue(any("失败" in (e.get("name") or "") for e in stages), stages)


if __name__ == "__main__":
    unittest.main()
