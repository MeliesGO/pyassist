# test_agent_wave5.py —— agent 功能逻辑修复「第三波」用例：
# 项8 mid 确认三态弹窗「本次任务都允许」（ok_all 后同类免弹 / high 不受影响 / 拒绝 per 工具名不变）；
# 项9 同轮多个 delegate 真并发（worker 线程池 + TLS 透传 + 并发闸复用；非 delegate 串行语义不变）；
# 项10 rollback_script 工具（版本历史回滚往返 / 历史留痕走 updateScript / codecheck 照常 / 分组与留痕注册）。
# 打桩方式照 test_agent_wave4.py；delegate 并发用例：外层 real_run 真实驱动主循环，
# 内层 agent.run 桩成假子代理（_ti_delegate 内 run(...) 走模块全局查找，命中桩）。
import io
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, popup  # noqa: E402
from pyassist import _bridge  # noqa: E402


def _run_with_chat(scripted, run_fn=None, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err) 或异常...]；
    run_fn 可指定外层驱动入口（缺省 agent.run；delegate 并发用例外层须传未打桩的 real_run）。
    返回 (final, 每轮 messages, stdout)。"""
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
            final = (run_fn or agent.run)("测试任务", **run_kwargs)
    return final, seen, buf.getvalue()


def _call(name, args, cid):
    return {"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}


class _AuthReset(unittest.TestCase):
    """任务内授权缓存/都允许标记复位（线程本地，host 单线程测试复用同一线程）。"""

    def setUp(self):
        agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False

    tearDown = setUp


# ─── 项8：mid 三态弹窗「本次任务都允许」 ───

class TestMidAllowAll(_AuthReset):
    """ok_all：任务级全量放行——本任务内所有 mid 工具免弹；high 不受影响仍每次弹。"""

    def test_ok_all_exempts_other_mid_tools(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok_all") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            # 换完全不同的 mid 工具：不再弹窗
            self.assertIsNone(agent._confirm_dangerous("ws_run", "{}"))
            self.assertIsNone(agent._confirm_dangerous("install_package", "{}"))
            self.assertIsNone(agent._confirm_dangerous("stop_execution", "{}"))
        self.assertEqual(1, pc.call_count, "ok_all 后本任务内全部 mid 免弹")
        self.assertTrue(agent._task_mid_all())
        self.assertIs(agent._task_auth("run_script"), True)

    def test_ok_all_does_not_affect_high(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok_all"):
            agent._confirm_dangerous("run_script", "{}")
        with mock.patch.object(popup, "confirm", return_value=True) as pc:
            self.assertIsNone(agent._confirm_dangerous("create_trigger", "{}"))
            self.assertIsNone(agent._confirm_dangerous("create_trigger", "{}"))
        self.assertEqual(2, pc.call_count, "high 级不受「都允许」影响，仍每次弹")

    def test_ok_once_only_caches_same_tool(self):
        """「允许一次」语义不变：本工具免弹，别的 mid 工具照弹。"""
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            self.assertIsNone(agent._confirm_dangerous("ws_run", "{}"))  # 另一个 mid：照弹
        self.assertEqual(2, pc.call_count)
        self.assertFalse(agent._task_mid_all(), "允许一次不得置任务级标记")

    def test_reject_unchanged_per_tool(self):
        """拒绝语义保持 per 工具名：拒绝 run_script 后它换参硬拒，别的 mid 工具照弹可允许。"""
        with mock.patch.object(popup, "confirm_allow_all",
                               side_effect=["cancel", "ok"]) as pc:
            r = agent._confirm_dangerous("run_script", json.dumps({"id": 1}))
            self.assertIn("用户拒绝", r["error"])
            r2 = agent._confirm_dangerous("run_script", json.dumps({"id": 2}))  # 换参：硬拒不弹
            self.assertIn("此前已拒绝", r2["error"])
            self.assertIsNone(agent._confirm_dangerous("ws_run", "{}"))  # 别的 mid 照弹、可允许
        self.assertEqual(2, pc.call_count, "拒绝后别的 mid 工具首次仍要弹")
        self.assertIs(agent._task_auth("run_script"), False)
        self.assertIs(agent._task_auth("ws_run"), True)

    def test_mid_all_not_shared_across_tasks(self):
        """「都允许」不跨任务：run() 开头清标记——陈旧 True 不得让新任务免弹。"""
        agent._TASK_CONFIRM_TLS.mid_all = True   # 模拟上一任务残留
        agent._TASK_CONFIRM_TLS.auth = {"run_script": True}
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc, \
                mock.patch.dict(agent._DISPATCH, {"run_script": lambda a: {"ok": True, "output": "done"}}):
            final, seen, out = _run_with_chat([
                ("", [_call("run_script", {"id": 1}, "c1")], None),
                ("跑完了", [], None),
            ])
        self.assertEqual("跑完了", final)
        self.assertEqual(1, pc.call_count, "新任务必须重新弹窗（都允许/授权缓存不跨任务）")
        self.assertFalse(agent._task_mid_all())

    def test_prompt_documents_allow_all(self):
        self.assertIn("本次任务都允许", agent.SYSTEM_PROMPT)
        self.assertIn("允许一次", agent.SYSTEM_PROMPT)


class TestConfirmAllowAllBridge(_AuthReset):
    """pyext popup.confirm_allow_all 桥映射：三态原样透传；旧桥无 confirmAllowAll 时回落两态。"""

    class _Popup3:
        def __init__(self, r):
            self.r = r
            self.calls = []

        def confirmAllowAll(self, title, text, timeout, ok, ok_all, cancel):
            self.calls.append((title, text, timeout, ok, ok_all, cancel))
            return self.r

    class _Popup2:   # 旧桥：只有两态 confirm
        def __init__(self, r):
            self.r = r

        def confirm(self, title, text, timeout, ok, cancel):
            return self.r

    class _B:
        def __init__(self, p):
            self.popup = p

    def tearDown(self):
        _bridge.set_bridge(None)
        super().tearDown()

    def test_tri_state_passthrough(self):
        p = self._Popup3("ok_all")
        _bridge.set_bridge(self._B(p))
        self.assertEqual("ok_all", popup.confirm_allow_all("t", "x", timeout=5))
        self.assertEqual(("t", "x", 5, "允许一次", "本次任务都允许", "拒绝"), p.calls[0])

    def test_legacy_bridge_fallback_maps_two_state(self):
        _bridge.set_bridge(self._B(self._Popup2("ok")))
        self.assertEqual("ok", popup.confirm_allow_all("t", "x"))
        _bridge.set_bridge(self._B(self._Popup2("cancel")))
        self.assertEqual("cancel", popup.confirm_allow_all("t", "x"))
        _bridge.set_bridge(self._B(self._Popup2(None)))
        self.assertIsNone(popup.confirm_allow_all("t", "x"))


# ─── 项9：同轮多个 delegate 真并发 ───

class _DelegateGuard(unittest.TestCase):
    """委派线程本地/全局计数复位：用例间不串台。"""

    def tearDown(self):
        for attr in ("active", "depth"):
            if getattr(agent._DELEGATE_TLS, attr, None) is not None:
                delattr(agent._DELEGATE_TLS, attr)
        agent._DELEGATE_ACTIVE[0] = 0
        agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False
        from pyext import taskctx
        taskctx.clear()


class TestDelegateTrueParallel(_DelegateGuard):
    """同轮 2 个 delegate：worker 线程真并发（时间区间重叠 + 计数峰值 2），
    结果按调用序回填；TLS（LLM 配置/任务归属）透传到子代理。"""

    def _drive(self, calls_round1, child_impl, final_round=("汇总完毕", [], None), **kw):
        """外层真实主循环 + 内层假子代理；返回 (final, seen, children, stdout)。
        外层入口用未打桩的 real_run（agent.run 桩成假子代理后，主循环内
        _ti_delegate 的 run(...) 模块全局查找命中桩，外层直调 real_run 不受影响）。"""
        children = []
        real_run = agent.run

        def fake_child(task, **ckw):
            rec = child_impl(task, **ckw)
            children.append(rec)
            return rec["answer"]

        with mock.patch.object(agent, "run", side_effect=fake_child):
            final, seen, out = _run_with_chat([calls_round1, final_round], run_fn=real_run, **kw)
        return final, seen, children, out

    def test_two_delegates_overlap_and_in_order(self):
        barrier = threading.Barrier(2, timeout=10)
        hold = threading.Event()

        def impl(task, **ckw):
            t0 = time.monotonic()
            barrier.wait()          # 串行执行时这里必然超时炸——并发才可双双通过
            hold.wait(0.05)         # 注意：time.sleep 被测试骨架桩掉，真实等待用 Event().wait
            t1 = time.monotonic()
            return {"task": task, "start": t0, "end": t1, "peak": agent._DELEGATE_ACTIVE[0],
                    "answer": "结论-%s" % task, "thread": threading.current_thread().name,
                    "cfg": ckw, "log": __import__("pyext.taskctx", fromlist=["taskctx"]).get()}

        from pyext import taskctx
        taskctx.set(777)
        calls = ("", [_call("delegate", {"task": "调查A"}, "c1"),
                      _call("delegate", {"task": "调查B"}, "c2")], None)
        final, seen, children, out = self._drive(calls, impl, openai_model="m-x")
        self.assertEqual("汇总完毕", final)
        self.assertEqual(2, len(children))
        a, b = children
        # ① 真并发：时间区间重叠（max(start) < min(end)）；串行时 barrier 早已超时
        self.assertLess(max(a["start"], b["start"]), min(a["end"], b["end"]),
                        "两个 delegate 必须时间重叠（真并发）")
        # ② 计数闸：峰值 2、完成后回落
        self.assertEqual(2, max(a["peak"], b["peak"]))
        self.assertEqual(0, agent._DELEGATE_ACTIVE[0])
        # ③ worker 线程跑（不在主循环线程内联执行）
        self.assertTrue(all("agent-delegate" in c["thread"] for c in children),
                        [c["thread"] for c in children])
        # ④ TLS 透传：LLM 配置与任务归属经 worker → 子代理线程
        self.assertEqual("m-x", a["cfg"].get("openai_model"))
        self.assertEqual(777, a["log"])
        self.assertEqual(8, a["cfg"].get("max_rounds"), "第 1 层轮数上限")
        self.assertIn("delegate", set(a["cfg"].get("allowed_tools") or ()))
        # ⑤ 结果按调用序回填（第二轮上下文里 tool 消息序 = 调用序）
        r2_tools = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertEqual(["c1", "c2"], [m.get("tool_call_id") for m in r2_tools])
        self.assertIn("结论-调查A", r2_tools[0]["content"])
        self.assertIn("结论-调查B", r2_tools[1]["content"])

    def test_concurrency_gate_refuses_overflow(self):
        """4 个 delegate 同轮：全局闸 ≤3——3 个成功、1 个被「繁忙」拒（可自愈错误回流）。"""
        hold = threading.Event()

        def impl(task, **ckw):
            hold.wait(0.5)          # time.sleep 被骨架桩掉；Event().wait 真实占住并发槽
            return {"task": task, "answer": "结论-%s" % task}

        calls = ("", [_call("delegate", {"task": "T%d" % i}, "c%d" % i) for i in range(4)], None)
        final, seen, children, out = self._drive(calls, impl)
        self.assertEqual(3, len(children), "闸内 3 个真正执行")
        r2_tools = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertEqual(4, len(r2_tools), "4 个调用都要按序回填（含被拒的）")
        results = [json.loads(m["content"]) for m in r2_tools]
        oks = [r for r in results if r.get("ok")]
        errs = [r for r in results if not r.get("ok")]
        self.assertEqual(3, len(oks))
        self.assertEqual(1, len(errs))
        self.assertIn("繁忙", errs[0]["error"])
        self.assertEqual(0, agent._DELEGATE_ACTIVE[0], "全部结束后并发槽回落")

    def test_non_delegate_stays_serial_on_loop_thread(self):
        """混合轮：delegate 并发飞，普通工具仍在主循环线程串行执行；结果全部按序回填。"""
        serial = {}
        main_ident = threading.get_ident()

        def fake_ws_list(a):
            serial["thread_ident"] = threading.get_ident()
            serial["at"] = time.monotonic()
            return {"ok": True, "files": ["a.py"]}

        def impl(task, **ckw):
            threading.Event().wait(0.2)   # time.sleep 被骨架桩掉；真实等待用 Event().wait
            return {"task": task, "answer": "结论-%s" % task}

        calls = ("", [_call("delegate", {"task": "调查A"}, "c1"),
                      _call("ws_list", {"prefix": "scripts"}, "c2"),
                      _call("delegate", {"task": "调查B"}, "c3")], None)
        with mock.patch.dict(agent._DISPATCH, {"ws_list": fake_ws_list}):
            final, seen, children, out = self._drive(calls, impl)
        self.assertEqual(main_ident, serial["thread_ident"], "非 delegate 工具必须在主循环线程串行执行")
        self.assertEqual(2, len(children))
        r2_tools = [m for m in seen[1] if m.get("role") == "tool"]
        self.assertEqual(["c1", "c2", "c3"], [m.get("tool_call_id") for m in r2_tools])
        self.assertTrue(all(json.loads(m["content"]).get("ok") for m in r2_tools))

    def test_single_delegate_keeps_serial_order(self):
        """单 delegate 轮不启用并发通道：后续工具等它跑完再执行（旧行为不变）。"""
        order = []

        def impl(task, **ckw):
            threading.Event().wait(0.1)   # time.sleep 被骨架桩掉；真实等待用 Event().wait
            order.append("delegate_done")
            return {"task": task, "answer": "结论"}

        def fake_ws_list(a):
            order.append("serial_tool")
            return {"ok": True, "files": []}

        calls = ("", [_call("delegate", {"task": "调查A"}, "c1"),
                      _call("ws_list", {}, "c2")], None)
        with mock.patch.dict(agent._DISPATCH, {"ws_list": fake_ws_list}):
            self._drive(calls, impl)
        self.assertEqual(["delegate_done", "serial_tool"], order,
                         "单 delegate 必须保持串行语义（后续工具等它完成）")


# ─── 项10：rollback_script ───

class TestRollbackScript(unittest.TestCase):
    """版本历史回滚：往返/留痕（走 updateScript 版本化写入）/codecheck 照常/注册面。"""

    V1 = "from pyassist import notify\nnotify(title='v1', text='旧版')\n"
    V2 = "from pyassist import notify\nnotify(title='v2', text='改坏的版')\n"

    def _store(self):
        """内存版版本历史桥面：listScriptVersions/getScriptVersion/updateScript。"""
        store = {"current": self.V2,
                 "versions": [{"timestamp": 1700000000000, "content": self.V1}]}
        calls = []

        def fake_bridge_tool(method, *args):
            calls.append((method,)+tuple(args))
            if method == "listScriptVersions":
                return {"ok": True, "id": 7, "name": "测试脚本",
                        "versions": [{"timestamp": v["timestamp"], "chars": len(v["content"]),
                                      "preview": v["content"][:120]}
                                     for v in store["versions"]]}
            if method == "getScriptVersion":
                v = next((v for v in store["versions"] if v["timestamp"] == args[1]), None)
                if v is None:
                    return {"ok": False, "error": "历史版本不存在 timestamp=%s" % args[1]}
                return {"ok": True, "id": 7, "name": "测试脚本",
                        "timestamp": v["timestamp"], "chars": len(v["content"]),
                        "content": v["content"]}
            if method == "updateScript":
                # Kotlin saveContent 语义：现版先入历史，再落新正文
                store["versions"].insert(0, {"timestamp": 1700000001000, "content": store["current"]})
                store["current"] = args[1]
                return {"ok": True, "id": 7, "name": "测试脚本"}
            raise AssertionError("意外桥调用 %s" % method)
        return store, calls, fake_bridge_tool

    def test_rollback_roundtrip_latest(self):
        store, calls, bt = self._store()
        with mock.patch.object(agent, "_bridge_tool", side_effect=bt):
            r = agent._ti_rollback_script({"id": 7})
        self.assertTrue(r["ok"], r)
        self.assertEqual(self.V1, store["current"], "正文必须回滚到历史版本内容")
        # 历史留痕：回滚走 updateScript 版本化写入（现版自动进历史，天然可再回滚）
        self.assertEqual(self.V2, store["versions"][0]["content"], "被替换的现版必须自动进历史")
        methods = [c[0] for c in calls]
        self.assertEqual(["listScriptVersions", "getScriptVersion", "updateScript"], methods)
        self.assertEqual(("updateScript", 7, self.V1), calls[-1])
        self.assertIn("已回滚", r.get("message", ""))
        self.assertIn("run_script", r.get("hint", ""), "回滚后必须提示试跑验证")

    def test_rollback_explicit_timestamp(self):
        store, calls, bt = self._store()
        with mock.patch.object(agent, "_bridge_tool", side_effect=bt):
            r = agent._ti_rollback_script({"id": 7, "timestamp": 1700000000000})
        self.assertTrue(r["ok"], r)
        self.assertEqual(("getScriptVersion", 7, 1700000000000), calls[1])

    def test_rollback_missing_timestamp_lists_available(self):
        store, calls, bt = self._store()
        with mock.patch.object(agent, "_bridge_tool", side_effect=bt):
            r = agent._ti_rollback_script({"id": 7, "timestamp": 1})
        self.assertFalse(r["ok"])
        self.assertIn("1700000000000", r["error"], "报错要列出可用版本时间戳")
        self.assertNotIn("updateScript", [c[0] for c in calls], "找不到版本不得写入")

    def test_rollback_no_versions(self):
        store, calls, bt = self._store()
        store["versions"] = []
        with mock.patch.object(agent, "_bridge_tool", side_effect=bt):
            r = agent._ti_rollback_script({"id": 7})
        self.assertFalse(r["ok"])
        self.assertIn("没有历史版本", r["error"])

    def test_rollback_codecheck_blocks_bad_version(self):
        """codecheck 照常：历史版本校验不过 → 不落盘（updateScript 不被调用）。"""
        store, calls, bt = self._store()
        store["versions"][0]["content"] = "from pyassist import nonexistent_fn_xyz\n"
        with mock.patch.object(agent, "_bridge_tool", side_effect=bt):
            r = agent._ti_rollback_script({"id": 7})
        self.assertFalse(r["ok"])
        self.assertIn("静态校验", r["error"])
        self.assertNotIn("updateScript", [c[0] for c in calls])
        self.assertEqual(self.V2, store["current"], "校验不过正文不得动")

    def test_rollback_script_not_found(self):
        with mock.patch.object(agent, "_bridge_tool",
                               return_value={"ok": False, "error": "脚本不存在 id=9"}):
            r = agent._ti_rollback_script({"id": 9})
        self.assertFalse(r["ok"])
        self.assertIn("不存在", r["error"])

    def test_registration_surface(self):
        """注册面对账：script_author 组 / _JOURNAL_TOOLS / low 免确认 / 不进委派写面。"""
        self.assertIn("rollback_script", agent._TOOL_GROUPS["script_author"][1])
        self.assertIn("rollback_script", agent._JOURNAL_TOOLS)
        self.assertNotIn("rollback_script", agent._DANGER_LEVEL, "危险级 low=不入表（修复操作免确认）")
        self.assertNotIn("rollback_script", agent._DELEGATE_WRITE_EXTRA,
                         "回滚是修复操作，留给主代理（与 create_skill 排除同原则）")
        names = {t["function"]["name"] for t in agent.TOOLS}
        self.assertIn("rollback_script", names)


if __name__ == "__main__":
    unittest.main()
