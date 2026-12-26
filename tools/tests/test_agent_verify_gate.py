# test_agent_verify_gate.py —— G6 产物验证闸（自我验收硬化）用例。
# 背景：不写计划的简单任务里 create_script/create_webapp 之后模型跳过试跑直接报喜没人拦
# （「显示成功其实没做完」）；G6 把「交付物必须验证」从 SYSTEM_PROMPT 软约束升成收尾硬闸门。
# 覆盖：① 登记/核销纯函数全矩阵（_artifact_register/_artifact_verify：id·名·宽匹配·豁免）；
# ② run() 集成（拦回→核销→放行闭环、纠偏上限 2 次后放行、零产物豁免、trigger/skill 登记豁免）。
# 打桩照 test_agent_wave2.py（mock _chat_openai 等）+ SimpleNamespace 假桥（createScript 真实落盘
# $HOME/scripts/<id>.py，run_script 内联真实执行）；allowed_tools 白名单跳过确认弹窗。
import io
import json
import os
import sys
import tempfile
import types
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ.setdefault("HOME", tempfile.mkdtemp(prefix="pyassist-test-"))

from pyassist import _bridge  # noqa: E402
from pyext import agent  # noqa: E402


# ─── ① 登记/核销纯函数矩阵 ───

class TestArtifactRegister(unittest.TestCase):
    """_artifact_register：产物工具 ok 才登记；豁免路径（自检过/已验证）不登记。"""

    def reg(self, name, args, result, vs=frozenset(), va=False):
        return agent._artifact_register(name, args, result, set(vs), va)

    def test_script_family_registers_with_id_name(self):
        e = self.reg("create_script", {"name": "演示"}, {"ok": True, "id": 100, "name": "演示"})
        self.assertEqual({"kind": "script", "id": 100, "name": "演示", "brief": "脚本「演示」"}, e)
        # update/patch/rollback：id 取自 args（result 也带 id 时优先 result）
        e = self.reg("patch_script", {"id": 7}, {"ok": True, "id": 7, "name": "天气"})
        self.assertEqual("script", e["kind"])
        self.assertEqual(7, e["id"])
        e = self.reg("rollback_script", {"id": 9}, {"ok": True, "name": "备份"})
        self.assertEqual(9, e["id"])

    def test_failed_call_never_registers(self):
        for n in agent._ARTIFACT_REG_TOOLS:
            self.assertIsNone(self.reg(n, {"id": 1, "name": "x", "app": "y", "script_id": 1},
                                       {"ok": False, "error": "boom"}), n)

    def test_webapp_family(self):
        e = self.reg("scaffold_webapp", {"name": "仪表盘"}, {"ok": True, "appId": "仪表盘"})
        self.assertEqual(("webapp", "仪表盘"), (e["kind"], e["name"]))
        e = self.reg("write_webapp_file", {"app": "仪表盘", "path": "src/pages/Home.js"}, {"ok": True})
        self.assertEqual("应用「仪表盘」的文件 src/pages/Home.js", e["brief"])

    def test_svc_deploy_self_checked_never_registers(self):
        # svc_deploy ok=部署后自检通过（自带自检核销自身）——根本不在登记表里
        self.assertNotIn("svc_deploy", agent._ARTIFACT_REG_TOOLS)

    def test_mcp_install_verified_skips(self):
        self.assertIsNone(self.reg("mcp_install", {"name": "fs"}, {"ok": True, "verified": True}))
        e = self.reg("mcp_install", {"name": "fs"}, {"ok": True, "verified": False})
        self.assertEqual(("mcp", "fs"), (e["kind"], e["name"]))

    def test_create_trigger_skips_when_script_already_verified(self):
        self.assertIsNone(self.reg("create_trigger", {"script_id": 100}, {"ok": True, "id": 5},
                                   vs={100}))
        e = self.reg("create_trigger", {"script_id": 100}, {"ok": True, "id": 5})
        self.assertEqual(("trigger", 100), (e["kind"], e["id"]))

    def test_create_skill_skips_after_any_verification(self):
        self.assertIsNone(self.reg("create_skill", {"name": "日报"}, {"ok": True}, va=True))
        e = self.reg("create_skill", {"name": "日报"}, {"ok": True})
        self.assertEqual(("skill", "日报"), (e["kind"], e["name"]))


class TestArtifactVerify(unittest.TestCase):
    """_artifact_verify：验证工具 ok 才核销；id/名精确匹配优先，对不上宽匹配同类最后登记的。"""

    def verify(self, name, args, pending, ok=True, vs=None):
        vs = vs if vs is not None else set()
        cleared = agent._artifact_verify(name, args, {"ok": ok}, pending, vs)
        return cleared, pending, vs

    def test_run_script_clears_same_id_script_and_trigger(self):
        pending = [{"kind": "script", "id": 100, "name": "演示", "brief": "脚本「演示」"},
                   {"kind": "trigger", "id": 100, "name": "", "brief": "脚本 id=100 的触发器"},
                   {"kind": "script", "id": 7, "name": "别的", "brief": "脚本「别的」"}]
        cleared, pending, vs = self.verify("run_script", {"id": 100}, pending)
        self.assertEqual(2, len(cleared))                     # 脚本 + 挂在它上面的触发器一起核销
        self.assertEqual([7], [e["id"] for e in pending])     # 别的脚本不受影响
        self.assertIn(100, vs)                                # 记入已试跑集（后续 create_trigger 豁免）

    def test_run_script_wide_match_latest_script(self):
        pending = [{"kind": "script", "id": 1, "name": "A", "brief": "脚本「A」"},
                   {"kind": "script", "id": 2, "name": "B", "brief": "脚本「B」"}]
        cleared, pending, vs = self.verify("run_script", {"id": 999}, pending)
        self.assertEqual(["B"], [e["name"] for e in cleared])   # id 对不上 → 核销最后登记的
        self.assertIn(2, vs)

    def test_failed_verification_clears_nothing(self):
        pending = [{"kind": "script", "id": 1, "name": "A", "brief": "脚本「A」"}]
        for vt in agent._ARTIFACT_VERIFY_TOOLS:
            p = list(pending)
            cleared, p, _ = self.verify(vt, {"id": 1, "app": "x", "name": "y"}, p, ok=False)
            self.assertEqual([], cleared, vt)
            self.assertEqual(1, len(p), vt)

    def test_verify_webapp_clears_all_webapp(self):
        pending = [{"kind": "webapp", "id": 0, "name": "A", "brief": "应用「A」"},
                   {"kind": "script", "id": 1, "name": "S", "brief": "脚本「S」"},
                   {"kind": "webapp", "id": 0, "name": "B", "brief": "应用「B」的文件 x.js"}]
        cleared, pending, _ = self.verify("verify_webapp", {"appId": "A"}, pending)
        self.assertEqual(2, len(cleared))                        # 全量验收：webapp 类全核销
        self.assertEqual(["script"], [e["kind"] for e in pending])

    def test_run_webapp_script_name_then_wide(self):
        pending = [{"kind": "webapp", "id": 0, "name": "A", "brief": "应用「A」"},
                   {"kind": "webapp", "id": 0, "name": "B", "brief": "应用「B」"}]
        cleared, pending, _ = self.verify("run_webapp_script", {"app": "A"}, pending)
        self.assertEqual(["A"], [e["name"] for e in cleared])
        cleared, pending, _ = self.verify("run_webapp_script", {"app": "不存在"}, pending)
        self.assertEqual(["B"], [e["name"] for e in cleared])    # 名对不上 → 同类最后登记的

    def test_ws_run_clears_latest_any_kind(self):
        pending = [{"kind": "script", "id": 1, "name": "A", "brief": "脚本「A」"},
                   {"kind": "skill", "id": 0, "name": "S", "brief": "技能「S」"}]
        cleared, pending, _ = self.verify("ws_run", {"path": "scripts/a.py"}, pending)
        self.assertEqual(["skill"], [e["kind"] for e in cleared])   # 最近一条，不限类

    def test_mcp_test_by_name(self):
        pending = [{"kind": "mcp", "id": 0, "name": "fs", "brief": "MCP 服务「fs」"}]
        cleared, pending, _ = self.verify("mcp_test", {"name": "fs"}, pending)
        self.assertEqual(["fs"], [e["name"] for e in cleared])
        self.assertEqual([], pending)


# ─── ② run() 集成：闸门拦回/核销/上限/豁免 ───

class _FakeAgent:
    """bridge.agent 假实现：createScript 真实落盘 $HOME/scripts/<id>.py（run_script 内联真跑）。"""

    def __init__(self, home):
        self.home = home
        self.next_id = 100

    def createScript(self, name, description, code, folder):
        sid = self.next_id
        self.next_id += 1
        d = os.path.join(self.home, "scripts")
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "%d.py" % sid), "w", encoding="utf-8") as f:
            f.write(code)
        return json.dumps({"ok": True, "id": sid, "name": name})

    def createTrigger(self, script_id, type_, config):
        return json.dumps({"ok": True, "id": 55})

    def createSkill(self, name, description, trigger_phrase, prompt_template, cron):
        return json.dumps({"ok": True, "name": name})


def _tool(name, args, cid="c1"):
    return ("", [{"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


def _text(t):
    return (t, [], None)


class TestVerifyGateIntegration(unittest.TestCase):

    def setUp(self):
        self.home = tempfile.mkdtemp(prefix="pyassist-gate-")
        self._old_home = os.environ.get("HOME")
        os.environ["HOME"] = self.home
        _bridge.set_bridge(types.SimpleNamespace(agent=_FakeAgent(self.home)))

    def tearDown(self):
        _bridge.set_bridge(None)
        if self._old_home:
            os.environ["HOME"] = self._old_home

    def _seed_script(self, sid=100, code="print('seed ok')"):
        d = os.path.join(self.home, "scripts")
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "%d.py" % sid), "w", encoding="utf-8") as f:
            f.write(code)

    def _run(self, scripted, allowed):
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
                final = agent.run("测试任务", allowed_tools=set(allowed))
        return final, seen, buf.getvalue()

    def test_intercept_then_verify_then_release(self):
        """create_script 后直接收尾 → 闸拦注入纠偏 → run_script 核销 → 再放行。"""
        final, seen, out = self._run([
            _tool("create_script", {"name": "演示", "code": "print('hi')"}),
            _text("做好了"),                                  # r2 → 闸拦（第 1/2 次）
            _tool("run_script", {"id": 100}),
            _text("做好了，已试跑验证通过"),                     # r4 → 放行
        ], allowed={"create_script", "run_script"})
        self.assertEqual("做好了，已试跑验证通过", final)
        self.assertEqual(4, len(seen))
        r3_sys = [str(m.get("content") or "") for m in seen[2] if m.get("role") == "system"]
        self.assertTrue(any("你创建/修改了" in c and "脚本「演示」" in c for c in r3_sys),
                        "拦回轮应注入未验证产物纠偏：%s" % r3_sys[-2:])
        self.assertIn("[agent] 产物登记：脚本「演示」（待验证，共 1 个）", out)
        self.assertIn("拦下收尾（第 1/2 次）", out)
        self.assertIn("[agent] 产物验收：run_script 核销 脚本「演示」", out)

    def test_nudge_cap_releases_with_warning(self):
        """模型无视纠偏连续收尾：拦满 2 次后第 3 次放行并打印警告（防死循环）。"""
        final, seen, out = self._run([
            _tool("create_script", {"name": "演示", "code": "print('hi')"}),
            _text("不用验证，就是好了"),                        # r2 → 拦 1
            _text("真的好了"),                                 # r3 → 拦 2
            _text("好吧其实没试跑，原因是演示性质"),              # r4 → 放行
        ], allowed={"create_script", "run_script"})
        self.assertEqual(4, len(seen))
        self.assertIn("拦下收尾（第 1/2 次）", out)
        self.assertIn("拦下收尾（第 2/2 次）", out)
        self.assertIn("纠偏满 2 次仍 1 个产物未验证，放行", out)
        self.assertEqual("好吧其实没试跑，原因是演示性质", final)

    def test_zero_artifact_task_untouched(self):
        """纯问答/闲聊（没登记任何产物）：一轮直接收尾，零行为变化。"""
        final, seen, out = self._run([_text("今天周三")], allowed={"run_script"})
        self.assertEqual("今天周三", final)
        self.assertEqual(1, len(seen))
        self.assertNotIn("产物验证闸", out)
        self.assertNotIn("产物登记", out)

    def test_create_trigger_exempt_after_script_verified(self):
        """run_script 试跑通过后再 create_trigger：触发器不重复登记（实质已验），收尾不拦。"""
        self._seed_script(100)
        final, seen, out = self._run([
            _tool("run_script", {"id": 100}),
            # EVENT 型不走 cron 校验（host 无 croniter，SCHEDULE 校验必败——与本闸无关的环境因素）
            _tool("create_trigger", {"script_id": 100, "type": "EVENT",
                                     "config": {"event": "power_connected"}}),
            _text("脚本验证过，充电提醒已挂好"),
        ], allowed={"create_script", "run_script", "create_trigger"})
        self.assertEqual(3, len(seen))
        self.assertNotIn("产物验证闸", out)

    def test_create_skill_exempt_after_verification(self):
        """任一验证成功后 create_skill 不登记（沉淀的是已验证流程）；无验证直接沉淀 → 拦。"""
        self._seed_script(100)
        # 豁免路径
        final, seen, out = self._run([
            _tool("run_script", {"id": 100}),
            _tool("create_skill", {"name": "日报", "prompt_template": "跑日报流程"}),
            _text("已沉淀为技能"),
        ], allowed={"run_script", "create_skill"})
        self.assertEqual(3, len(seen))
        self.assertNotIn("产物验证闸", out)
        # 反例：没验证过任何东西就沉淀 → 登记 → 收尾被拦
        final2, seen2, out2 = self._run([
            _tool("create_skill", {"name": "空想", "prompt_template": "没跑过的流程"}),
            _text("沉淀好了"),                                  # → 拦 1
            _text("这个技能只是模板沉淀，流程本身无需试跑"),        # → 拦 2
            _text("如实说：流程没在本任务验证过"),                 # → 放行
        ], allowed={"create_skill"})
        self.assertEqual(4, len(seen2))
        self.assertIn("产物登记：技能「空想」", out2)
        self.assertIn("纠偏满 2 次", out2)

    def test_prompt_documents_hard_gate(self):
        """SYSTEM_PROMPT 一句纪律在册（漂移守卫）。"""
        self.assertIn("系统会硬性核验未验证产物", agent.SYSTEM_PROMPT)


if __name__ == "__main__":
    unittest.main()
