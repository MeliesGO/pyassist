# test_agentckpt.py —— agent 任务（internal:assistant）断点续跑包 host 直测。
# 契约向量 tools/tests/vectors/resume_chain.json「agent_resume」节；双端对拍在 test_resume_contract.py。
# 覆盖：续跑包生命周期（begin/on_plan/load/clear）、extras 白名单、链 id 语义（首段=logId）、
# 续跑注入文案（resume_message）、agent.run 集成（resume 注入+计划锚恢复+update_plan 落盘+
# delegate 子代理不建档）、写入失败静默降级。
import io
import json
import os
import sys
import tempfile
import threading
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ.setdefault("HOME", tempfile.mkdtemp(prefix="pyassist-test-"))

from pyext import agent, agentckpt  # noqa: E402


def _ckpt_file(tmp, chain):
    return os.path.join(tmp, "agent_%s.json" % chain)


class _CkptCase(unittest.TestCase):
    """每个用例独立 checkpoint 目录 + 清线程本地上下文。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["PYASSIST_CHECKPOINT_DIR"] = self.tmp
        agentckpt.clear()   # 清 TLS 上下文（防跨用例串台；文件不存在也幂等）

    def tearDown(self):
        agentckpt.clear()
        os.environ.pop("PYASSIST_CHECKPOINT_DIR", None)


class TestContextFromExtras(_CkptCase):
    """context_from_extras 纯函数：白名单过滤 + 续跑三键解析 + 链 id 语义。"""

    def test_first_segment_chain_is_logid(self):
        ctx = agentckpt.context_from_extras("干活", {"trigger": "SCHEDULE"}, 4242)
        self.assertEqual("4242", ctx["chain"])       # 首段链 id = logId 字符串
        self.assertEqual(0, ctx["seg"])
        self.assertFalse(ctx["resume"])
        self.assertEqual("干活", ctx["task"])

    def test_resume_segment_inherits_chain(self):
        ctx = agentckpt.context_from_extras(
            "干活", {"resume": "1", "resume_seg": "2", "resume_chain": "4242",
                     "voice_config": "{\"silent\":true}", "voice_history": "[...大体积不存...]",
                     "voice_scripts": "[{...}]"}, 9900)
        self.assertEqual("4242", ctx["chain"])       # 续跑段继承 resume_chain（不认本段 logId）
        self.assertEqual(2, ctx["seg"])
        self.assertTrue(ctx["resume"])
        # 白名单：voice_config 留，history/scripts 大体积键丢弃
        self.assertEqual({"voice_config": "{\"silent\":true}"}, ctx["extras"])

    def test_whitelist_keys(self):
        extras = {k: "v_%s" % k for k in agentckpt.EXTRAS_WHITELIST}
        extras["voice_command"] = "指令本体不重复存"   # task 已覆盖
        extras["weird_key"] = "x"
        ctx = agentckpt.context_from_extras("t", extras, 1)
        self.assertEqual(sorted("v_%s" % k for k in agentckpt.EXTRAS_WHITELIST),
                         sorted(ctx["extras"].values()))
        self.assertNotIn("weird_key", ctx["extras"])
        self.assertNotIn("voice_command", ctx["extras"])

    def test_no_logid_returns_none(self):
        self.assertIsNone(agentckpt.context_from_extras("t", {}, 0))
        self.assertIsNone(agentckpt.context_from_extras("t", {}, None))

    def test_bad_seg_defaults_zero(self):
        ctx = agentckpt.context_from_extras("t", {"resume_seg": "abc"}, 7)
        self.assertEqual(0, ctx["seg"])


class TestLifecycle(_CkptCase):
    """续跑包写/读/删生命周期（文件名钉链 id；原子写；损坏降级）。"""

    def test_begin_writes_initial_package(self):
        self.assertTrue(agentckpt.begin("任务A", {"trigger": "GOAL"}, 0, "100"))
        p = _ckpt_file(self.tmp, "100")
        self.assertTrue(os.path.isfile(p))
        with open(p, encoding="utf-8") as f:
            d = json.load(f)
        self.assertEqual("任务A", d["task"])
        self.assertEqual({"trigger": "GOAL"}, d["extras"])
        self.assertEqual([], d["plan"])
        self.assertEqual(0, d["seg"])
        self.assertIn("updated_at", d)

    def test_on_plan_refreshes_plan_and_progress(self):
        agentckpt.begin("任务A", {}, 0, "100")
        steps = [{"text": "查现状", "status": "done", "evidence": "已查询确认"},
                 {"text": "写产物", "status": "in_progress"},
                 {"text": "收尾汇报", "status": "pending"}]
        self.assertTrue(agentckpt.on_plan(steps))
        d = agentckpt.load("100")
        self.assertEqual(steps, d["plan"])
        self.assertEqual("已完成 1/3 步；当前推进：「写产物」", d["progress"])

    def test_clear_deletes_package(self):
        agentckpt.begin("任务A", {}, 0, "100")
        agentckpt.clear("100")
        self.assertIsNone(agentckpt.load("100"))
        self.assertFalse(os.path.exists(_ckpt_file(self.tmp, "100")))
        self.assertTrue(agentckpt.clear("100"))   # 幂等

    def test_clear_defaults_to_tls_chain(self):
        agentckpt.begin("任务A", {}, 0, "100")
        agentckpt.clear()                          # 缺省取线程上下文链 id
        self.assertFalse(os.path.exists(_ckpt_file(self.tmp, "100")))

    def test_on_plan_noop_without_begin(self):
        self.assertFalse(agentckpt.on_plan([{"text": "x", "status": "pending"}]))
        self.assertEqual([], os.listdir(self.tmp))

    def test_on_plan_noop_in_other_thread(self):
        """delegate 子代理/worker 线程无线程上下文：update_plan 不污染主任务续跑包。"""
        agentckpt.begin("任务A", {}, 0, "100")
        box = {}

        def _child():
            box["r"] = agentckpt.on_plan([{"text": "子计划", "status": "pending"}])

        th = threading.Thread(target=_child)
        th.start()
        th.join()
        self.assertFalse(box["r"])
        self.assertEqual([], agentckpt.load("100")["plan"])   # 主任务包未被子计划覆盖

    def test_begin_without_chain_degrades(self):
        self.assertFalse(agentckpt.begin("t", {}, 0, ""))
        self.assertEqual([], os.listdir(self.tmp))

    def test_corrupt_package_loads_none(self):
        with open(_ckpt_file(self.tmp, "100"), "w", encoding="utf-8") as f:
            f.write("{broken")                       # 强杀写半截的兜底
        self.assertIsNone(agentckpt.load("100"))

    def test_path_traversal_rejected(self):
        self.assertFalse(agentckpt.begin("t", {}, 0, "../evil"))
        self.assertIsNone(agentckpt.load("../evil"))
        self.assertEqual([], os.listdir(self.tmp))


class TestResumeMessage(_CkptCase):
    """续跑注入文案（纯函数）：有计划渲染进度/证据；包丢失降级提示。"""

    def test_with_plan(self):
        prev = {"task": "整理日报", "seg": 0,
                "plan": [{"text": "收集数据", "status": "done", "evidence": "logId:55"},
                         {"text": "写报告", "status": "in_progress"}],
                "progress": "已完成 1/2 步；当前推进：「写报告」"}
        msg = agentckpt.resume_message(prev, 1)
        self.assertIn("第 2 段", msg)
        self.assertIn("整理日报", msg)
        self.assertIn("[x] 1. 收集数据（证据：logId:55）", msg)
        self.assertIn("[→] 2. 写报告", msg)
        self.assertIn("已完成 1/2 步", msg)
        self.assertIn("别重做", msg)

    def test_package_lost_degrades(self):
        msg = agentckpt.resume_message(None, 3)
        self.assertIn("第 4 段", msg)
        self.assertIn("已丢失", msg)
        self.assertIn("核对当前真实进展", msg)


# ─── agent.run 集成（打桩照 test_agent_wave2.py：mock _chat_openai 等） ───

def _tool_call(name, args, cid="c1"):
    return ("", [{"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


def _run_agent(scripted, ckpt_ctx, task="测试任务"):
    """跑 agent.run 捕获各轮 messages；返回 (final, rounds_msgs)。"""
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
            final = agent.run(task, ckpt_ctx=ckpt_ctx)
    return final, seen, buf.getvalue()


class TestAgentRunIntegration(_CkptCase):

    def test_first_segment_writes_package_and_plan_lands(self):
        ctx = agentckpt.context_from_extras("三段任务", {"trigger": "SCHEDULE"}, 777)
        final, seen, _ = _run_agent([
            _tool_call("update_plan", {"steps": [
                {"text": "步骤一", "status": "in_progress"},
                {"text": "步骤二", "status": "pending"}]}),
            _tool_call("update_plan", {"steps": [
                {"text": "步骤一", "status": "done", "evidence": "已查询确认"},
                {"text": "步骤二", "status": "done", "evidence": "已完成说明"}]}, "c2"),
            ("全部完成", [], None),
        ], ctx, task="三段任务")
        self.assertTrue(os.path.isfile(_ckpt_file(self.tmp, "777")))
        d = agentckpt.load("777")
        self.assertEqual("三段任务", d["task"])
        self.assertEqual("步骤一", d["plan"][0]["text"])
        self.assertEqual("已完成 2/2 步", d["progress"])
        self.assertEqual(0, d["seg"])
        # agent.run 不清包（清除是 assistant 收尾职责）——模拟正常收尾删掉
        agentckpt.clear(ctx["chain"])
        self.assertFalse(os.path.exists(_ckpt_file(self.tmp, "777")))

    def test_resume_segment_injects_message_and_restores_plan(self):
        # 上一段残留续跑包（首段 logId=777 即链 id）
        agentckpt.begin("三段任务", {"trigger": "SCHEDULE"}, 0, "777")
        agentckpt.on_plan([{"text": "步骤一", "status": "done", "evidence": "已查询确认"},
                           {"text": "步骤二", "status": "pending"}])
        agentckpt._TLS.ctx = None   # 模拟上段线程已消亡（文件保留=强杀残留；TLS 不跨段）
        ctx = agentckpt.context_from_extras(
            "三段任务", {"trigger": "SCHEDULE", "resume": "1", "resume_seg": "1",
                         "resume_chain": "777"}, 888)
        final, seen, out = _run_agent([
            _tool_call("update_plan", {"steps": [
                {"text": "步骤一", "status": "done", "evidence": "已查询确认"},
                {"text": "步骤二", "status": "done", "evidence": "已完成说明"}]}),
            ("步骤二已完成，全部搞定", [], None),
        ], ctx)
        round1_sys = [str(m.get("content") or "") for m in seen[0] if m.get("role") == "system"]
        # 续跑注入：第 2 段 + 原计划进度 + 别重做纪律
        self.assertTrue(any("断点续跑" in c and "第 2 段" in c for c in round1_sys),
                        "首轮应有续跑系统消息：%s" % round1_sys[-3:])
        self.assertTrue(any("步骤一" in c and "别重做" in c for c in round1_sys))
        # 计划锚恢复：首轮即带计划槽位注入（[当前计划] 标记）
        self.assertTrue(any(c.startswith("[当前计划]") and "步骤二" in c for c in round1_sys),
                        "首轮应恢复计划锚：%s" % round1_sys[-3:])
        # 本段续跑包刷新为 seg=1 + 新计划
        d = agentckpt.load("777")
        self.assertEqual(1, d["seg"])
        self.assertEqual("done", d["plan"][1]["status"])
        self.assertIn("[agent] 断点续跑：第 2 段接续链 777（上一段包 已读）", out)

    def test_resume_with_lost_package_degrades(self):
        ctx = agentckpt.context_from_extras(
            "任务", {"trigger": "mcp", "resume": "1", "resume_seg": "1", "resume_chain": "404"}, 9)
        final, seen, out = _run_agent([("重新开始做完了", [], None)], ctx)
        round1_sys = [str(m.get("content") or "") for m in seen[0] if m.get("role") == "system"]
        self.assertTrue(any("断点续跑" in c and "已丢失" in c for c in round1_sys))
        self.assertIn("丢失降级", out)

    def test_delegate_child_does_not_begin(self):
        """子代理线程（_DELEGATE_TLS.depth>0）run() 不建档：续跑包只属于顶层任务。"""
        agent._DELEGATE_TLS.depth = 1
        try:
            ctx = agentckpt.context_from_extras("子任务", {"trigger": "x"}, 555)
            _run_agent([("子代理结论", [], None)], ctx)
        finally:
            agent._DELEGATE_TLS.depth = 0
        self.assertFalse(os.path.exists(_ckpt_file(self.tmp, "555")))

    def test_no_ckpt_ctx_no_package(self):
        """无 ckpt_ctx（交互通道/host 直跑）：不写包，行为与旧版一致。"""
        final, seen, _ = _run_agent([("好的", [], None)], None)
        self.assertEqual([], os.listdir(self.tmp))
        round1_sys = [str(m.get("content") or "") for m in seen[0] if m.get("role") == "system"]
        self.assertFalse(any("断点续跑" in c for c in round1_sys))


if __name__ == "__main__":
    unittest.main()
