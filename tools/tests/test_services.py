# test_services.py —— pyext.services（常驻服务管家门面）+ agent svc_* 工具挂载的宿主用例。
# 覆盖：缺桥/旧桥降级（可操作文案"工具 → 服务管家"）/ 参数校验不触桥 / 结果与错误透传 /
# agent 工具注册、危险分级（create/start/stop/restart=mid、remove=high、只读面免确认）、留痕、SYSTEM_PROMPT 引导。
# 桥经 mock.patch pyassist._bridge.get_bridge 注入（与真机 Chaquopy 注入同路径）。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import services  # noqa: E402

SVC_ALIST = {"name": "alist", "state": "running", "pid": 1234, "uptime_s": 60,
             "consecutive_restarts": 0, "total_restarts": 0, "last_exit_code": None,
             "next_retry_in_s": 0, "autostart": True, "restart": "on-failure",
             "host": "127.0.0.1", "cmd": "./alist server", "workdir": "/usr/local/alist",
             "def_error": None}


def _bridge(ready_ok=True, list_result=None, action_ok=True, action_error=None):
    """仿 Kotlin ServicesApi 的 mock：ready/list/status/start/stop/restart/remove/tailLog/save/presets。"""
    b = mock.Mock()
    b.services.ready.return_value = json.dumps(
        {"ok": True} if ready_ok else
        {"ok": False, "error": "Ubuntu 环境未安装——请先到「我的 → Ubuntu 环境」一键安装"})
    b.services.list.return_value = json.dumps(
        list_result if list_result is not None else {"ok": True, "services": [SVC_ALIST]})
    b.services.status.return_value = json.dumps({"ok": True, "service": SVC_ALIST})
    for op in ("start", "stop", "restart", "remove", "save"):
        getattr(b.services, op).return_value = json.dumps(
            {"ok": True} if action_ok else {"ok": False, "error": action_error or "操作失败"})
    b.services.tailLog.return_value = json.dumps({"ok": True, "lines": ["L1", "L2"]})
    b.services.presets.return_value = json.dumps({"ok": True, "presets": [
        {"id": "alist", "name": "alist 文件网盘", "desc": "…", "port": 5244, "installable": True,
         "def": {"name": "alist", "cmd": "./alist server"}}]})
    return b


class TestServicesPyext(unittest.TestCase):
    # ─── 缺桥降级（不崩 + 可操作文案） ───

    def test_bridge_missing_degrades(self):
        with mock.patch.object(services._bridge, "get_bridge", side_effect=RuntimeError("未初始化")):
            self.assertFalse(services.available())
            r = services.list()
            self.assertFalse(r["ok"])
            self.assertIn("服务桥不可用", r["error"])
            self.assertIn("工具 → 服务管家", r["error"])
            r = services.start("alist")
            self.assertFalse(r["ok"])
            self.assertIn("Ubuntu 环境", r["error"])

    def test_legacy_bridge_without_services_field(self):
        legacy = mock.Mock(spec=[])  # 旧版 App 无 services 属性 → AttributeError
        with mock.patch.object(services._bridge, "get_bridge", return_value=legacy):
            self.assertFalse(services.available())
            r = services.list()
            self.assertFalse(r["ok"])
            self.assertIn("工具 → 服务管家", r["error"])

    def test_unparseable_bridge_reply(self):
        b = _bridge()
        b.services.list.return_value = "not-json"
        with mock.patch.object(services._bridge, "get_bridge", return_value=b):
            r = services.list()
            self.assertFalse(r["ok"])
            self.assertIn("不可解析", r["error"])

    # ─── ready / 只读面 ───

    def test_ready_and_available(self):
        with mock.patch.object(services._bridge, "get_bridge", return_value=_bridge(True)):
            self.assertTrue(services.ready()["ok"])
            self.assertTrue(services.available())
        with mock.patch.object(services._bridge, "get_bridge", return_value=_bridge(False)):
            r = services.ready()
            self.assertFalse(r["ok"])
            self.assertIn("Ubuntu 环境", r["error"])   # 桥层错误文案原样透传
            self.assertFalse(services.available())

    def test_list_and_status_passthrough(self):
        with mock.patch.object(services._bridge, "get_bridge", return_value=_bridge()):
            r = services.list()
            self.assertTrue(r["ok"])
            self.assertEqual("alist", r["services"][0]["name"])
            self.assertEqual("running", r["services"][0]["state"])
            r = services.status("alist")
            self.assertTrue(r["ok"])
            self.assertEqual(60, r["service"]["uptime_s"])

    def test_empty_name_rejected_without_bridge(self):
        with mock.patch.object(services._bridge, "get_bridge",
                               side_effect=AssertionError("不应触桥")):
            for fn in (services.status, services.start, services.stop, services.restart,
                       services.remove):
                r = fn("")
                self.assertFalse(r["ok"])
                self.assertIn("name", r["error"])
            r = services.tail_log("  ")
            self.assertFalse(r["ok"])

    # ─── 写面与日志 ───

    def test_actions_ok_and_error_passthrough(self):
        with mock.patch.object(services._bridge, "get_bridge", return_value=_bridge()):
            for fn in (services.start, services.stop, services.restart, services.remove):
                self.assertTrue(fn("alist")["ok"])
        b = _bridge(action_ok=False, action_error="未知服务「ghost」（先 svc_save 或检查定义文件）")
        with mock.patch.object(services._bridge, "get_bridge", return_value=b):
            r = services.start("ghost")
            self.assertFalse(r["ok"])
            self.assertIn("未知服务", r["error"])

    def test_tail_log_lines_coercion(self):
        b = _bridge()
        with mock.patch.object(services._bridge, "get_bridge", return_value=b):
            services.tail_log("alist")                    # 缺省 200
            services.tail_log("alist", lines="abc")       # 非法 → 200
            services.tail_log("alist", lines=99999)       # 钳 1000
            r = services.tail_log("alist", lines=50)
        seen = [c[0][1] for c in b.services.tailLog.call_args_list]
        self.assertEqual([200, 200, 1000, 50], seen)
        self.assertEqual(["L1", "L2"], r["lines"])

    def test_save_validation_and_serialization(self):
        r = services.save("not-a-dict")                   # 非 dict 不触桥
        self.assertFalse(r["ok"])
        self.assertIn("dict", r["error"])
        b = _bridge()
        with mock.patch.object(services._bridge, "get_bridge", return_value=b):
            r = services.save({"name": "demo", "cmd": "sleep 99", "autostart": True})
        self.assertTrue(r["ok"])
        sent = json.loads(b.services.save.call_args[0][0])
        self.assertEqual({"name": "demo", "cmd": "sleep 99", "autostart": True}, sent)

    def test_presets_passthrough(self):
        with mock.patch.object(services._bridge, "get_bridge", return_value=_bridge()):
            r = services.presets()
        self.assertTrue(r["ok"])
        self.assertEqual("alist", r["presets"][0]["id"])
        self.assertTrue(r["presets"][0]["installable"])


# ─── agent svc_* 工具挂载（危险分级 + 留痕 + 领域组 + 组索引引导；实现经 pyext.services 薄封装） ───

from pyext import agent  # noqa: E402


class TestServicesAgentTool(unittest.TestCase):
    def test_group_registered(self):
        desc, members = agent._TOOL_GROUPS["services"]
        self.assertIn("服务", desc)
        self.assertEqual(("svc_list", "svc_status", "svc_create", "svc_deploy", "svc_start",
                          "svc_stop", "svc_restart", "svc_tail_log", "svc_remove"), members)
        for n in members:
            self.assertIn(n, agent._DISPATCH)

    def test_danger_levels(self):
        # 写面分级：定义/一站式部署/启停 mid（任务内一次），删除 high（每次确认）；只读面不入表 = low 免确认
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_create"])
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_deploy"])
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_start"])
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_stop"])
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_restart"])
        self.assertEqual("high", agent._DANGER_LEVEL["svc_remove"])
        for n in ("svc_list", "svc_status", "svc_tail_log"):
            self.assertNotIn(n, agent._DANGER_LEVEL)

    def test_journal_and_prompt_registered(self):
        for n in ("svc_create", "svc_remove", "svc_start", "svc_stop", "svc_restart"):
            self.assertIn(n, agent._JOURNAL_TOOLS)
        # S1b 起服务管家说明从 SYSTEM_PROMPT 迁入领域组索引（每轮注入）；
        # 「别假装成功」属输出协议，仍留在 SYSTEM_PROMPT
        from pyext import capability
        idx = capability.groups_index_text()
        self.assertIn("服务管家", idx)
        self.assertIn("工具 → 服务管家", idx)
        self.assertIn("别假装成功", agent.SYSTEM_PROMPT)

    def test_delegate_write_excludes_svc(self):
        # 服务管理属执行面：子代理 write 白名单不纳入（含 svc_create）；只读 svc_* 也不进底座
        for n in agent._TOOL_GROUPS["services"][1]:
            self.assertNotIn(n, agent._DELEGATE_WRITE_EXTRA)
            self.assertNotIn(n, agent._DELEGATE_TOOLS)

    def test_create_requires_name_and_cmd(self):
        r = agent._ti_svc_create({"name": " ", "cmd": "x"})
        self.assertFalse(r["ok"])
        r = agent._ti_svc_create({"name": "demo", "cmd": ""})
        self.assertFalse(r["ok"])

    def test_create_builds_definition(self):
        with mock.patch.object(services, "save", return_value={"ok": True}) as m:
            r = agent._ti_svc_create({"name": "demo", "cmd": "python3 bot.py",
                                      "workdir": "/root/shared/bot", "autostart": True,
                                      "restart": "always", "host": "0.0.0.0"})
        self.assertTrue(r["ok"])
        self.assertEqual({"name": "demo", "cmd": "python3 bot.py", "workdir": "/root/shared/bot",
                          "autostart": True, "restart": "always", "host": "0.0.0.0"}, m.call_args[0][0])
        # 可选字段缺省不进定义（走 supervisor 默认值）
        with mock.patch.object(services, "save", return_value={"ok": True}) as m2:
            agent._ti_svc_create({"name": "demo", "cmd": "x"})
        self.assertEqual({"name": "demo", "cmd": "x"}, m2.call_args[0][0])

    def test_create_validation_error_passthrough(self):
        with mock.patch.object(services, "save",
                               return_value={"ok": False, "error": "名称须为 1-32 位字母/数字/_/-"}):
            r = agent._ti_svc_create({"name": "坏名字", "cmd": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("名称", r["error"])

    def test_action_name_required(self):
        for fn in (agent._ti_svc_start, agent._ti_svc_stop, agent._ti_svc_restart, agent._ti_svc_remove):
            r = fn({"name": "  "})
            self.assertFalse(r["ok"])
            self.assertIn("svc_list", r["error"])

    def test_action_success_and_gate_error(self):
        with mock.patch.object(services, "start", return_value={"ok": True}):
            r = agent._ti_svc_start({"name": "alist"})
            self.assertTrue(r["ok"])
            self.assertIn("alist", r["note"])
        with mock.patch.object(services, "start", return_value={
                "ok": False, "error": "Ubuntu 环境未安装——请先到「我的 → Ubuntu 环境」一键安装"}):
            r = agent._ti_svc_start({"name": "alist"})
        self.assertFalse(r["ok"])
        self.assertIn("Ubuntu 环境", r["error"])   # 可操作引导原样透传

    def test_list_compact_and_truncation(self):
        many = [dict(SVC_ALIST, name="s%d" % i, cmd="c" * 300) for i in range(60)]
        with mock.patch.object(services, "list",
                               return_value={"ok": True, "services": many}):
            r = agent._ti_svc_list({})
        self.assertTrue(r["ok"])
        self.assertEqual(60, r["count"])
        self.assertEqual(50, len(r["services"]))     # 上限 50 + truncated 标记
        self.assertTrue(r["truncated"])
        self.assertEqual(161, len(r["services"][0]["cmd"]))   # cmd 截 160+…

    def test_tail_log_trims_to_3000(self):
        with mock.patch.object(services, "tail_log",
                               return_value={"ok": True, "lines": ["x" * 100] * 100}):
            r = agent._ti_svc_tail_log({"name": "alist", "lines": 100})
        self.assertTrue(r["ok"])
        self.assertEqual(3000, len(r["log"]))
        self.assertTrue(r["truncated"])

    def test_not_ready_guidance_text(self):
        """未就绪文案落到 agent 面：可操作引导（服务管家入口 + Ubuntu 环境），不假装成功。"""
        with mock.patch.object(services, "list", return_value={
                "ok": False, "error": "服务桥不可用（…）——工具 → 服务管家（需先在「我的 → Ubuntu 环境」一键安装 Ubuntu 环境）"}):
            r = agent._ti_svc_list({})
        self.assertFalse(r["ok"])
        self.assertIn("工具 → 服务管家", r["error"])
        self.assertIn("Ubuntu 环境", r["error"])

    def test_pyext_exception_normalized(self):
        with mock.patch.object(services, "list", side_effect=RuntimeError("boom")):
            r = agent._ti_svc_list({})
        self.assertFalse(r["ok"])
        self.assertIn("服务管家异常", r["error"])


class TestStageBin(unittest.TestCase):
    """stage_bin（noexec 补救）：工作区文件 cp+chmod 进 rootfs 登台区；参数校验不触 ubuntu。
    注意：用 patch.object 钉 pyext.ubuntu.run（全量跑时 pyext 包属性已绑定真模块，
    patch.dict(sys.modules) 会被 from-import 绕过——跨文件污染实证）。"""

    def test_path_validation_no_ubuntu(self):
        for bad in ("", "/sdcard/Download/x", "relative/x"):
            r = services.stage_bin(bad)
            self.assertFalse(r["ok"])
            self.assertIn("/root/shared/", r["error"])

    def test_success_returns_guest_path(self):
        import pyext.ubuntu as ub
        with mock.patch.object(ub, "run", return_value={"ready": True, "exit_code": 0, "output": "staged-ok"}) as mrun:
            r = services.stage_bin("/root/shared/dl/frpc")
        self.assertTrue(r["ok"])
        self.assertEqual("/usr/local/pyassist-bin/frpc", r["guest_path"])
        # cp+chmod 进了 proot 命令，源/目的都 shlex 引用
        cmd = mrun.call_args[0][0]
        self.assertIn("cp", cmd)
        self.assertIn("chmod 755", cmd)
        self.assertIn("/root/shared/dl/frpc", cmd)

    def test_custom_name_and_env_not_ready(self):
        import pyext.ubuntu as ub
        with mock.patch.object(ub, "run", return_value={"ready": False}):
            r = services.stage_bin("/root/shared/dl/x")
        self.assertFalse(r["ok"])
        self.assertIn("Ubuntu 环境未就绪", r["error"])

    def test_install_failure_reports_exit_code(self):
        import pyext.ubuntu as ub
        with mock.patch.object(ub, "run", return_value={"ready": True, "exit_code": 1, "output": ""}):
            r = services.stage_bin("/root/shared/dl/x", name="x tool")   # 非法 name 先拦
        self.assertFalse(r["ok"])
        self.assertIn("name 形态非法", r["error"])
        with mock.patch.object(ub, "run", return_value={"ready": True, "exit_code": 1, "output": ""}):
            r = services.stage_bin("/root/shared/dl/x")
        self.assertFalse(r["ok"])
        self.assertIn("退出码 1", r["error"])


class TestSvcDeployTool(unittest.TestCase):
    """agent svc_deploy 一站式：save→start→3s 自检→紧凑结果；失败回滚可选。"""

    def _mock_facade(self, state="running", exit_code=None):
        """显式构造门面 mock 表（save/start/status/tail_log/remove）。"""
        return {
            "save": mock.Mock(return_value={"ok": True}),
            "start": mock.Mock(return_value={"ok": True}),
            "status": mock.Mock(return_value={"ok": True, "service": {
                "state": state, "pid": 4321, "autostart": True, "last_exit_code": exit_code}}),
            "tail_log": mock.Mock(return_value={"ok": True, "lines": ["boot ok"]}),
            "remove": mock.Mock(return_value={"ok": True}),
        }

    def test_success_running(self):
        mocks = self._mock_facade()
        with mock.patch.multiple(services, **mocks), mock.patch.object(agent.taskctx, "sleep") as t:
            r = agent._ti_svc_deploy({"name": "demo", "cmd": "x.sh", "autostart": True,
                                      "bins": ["/root/shared/b/x"], "env": {"A": "1"}})
        self.assertTrue(r["ok"])
        self.assertEqual("running", r["state"])
        self.assertEqual(4321, r["pid"])
        self.assertEqual("boot ok", r["log_tail"])
        t.assert_called_once_with(3)
        # 定义组装带 bins/env/autostart
        defn = mocks["save"].call_args[0][0]
        self.assertEqual(["/root/shared/b/x"], defn["bins"])
        self.assertEqual({"A": "1"}, defn["env"])
        self.assertTrue(defn["autostart"])

    def test_not_running_keep_default(self):
        mocks = self._mock_facade(state="failed", exit_code=1)
        with mock.patch.multiple(services, **mocks), mock.patch.object(agent, "time"):
            r = agent._ti_svc_deploy({"name": "demo", "cmd": "bad"})
        self.assertFalse(r["ok"])
        self.assertIn("failed", r["error"])
        self.assertIn("退出码 1", r["error"])
        mocks["remove"].assert_not_called()   # 默认保留定义便于排查

    def test_not_running_rollback(self):
        mocks = self._mock_facade(state="stopped", exit_code=1)
        with mock.patch.multiple(services, **mocks), mock.patch.object(agent, "time"):
            r = agent._ti_svc_deploy({"name": "demo", "cmd": "bad", "keep_on_failure": False})
        self.assertFalse(r["ok"])
        self.assertTrue(r.get("rolled_back"))
        mocks["remove"].assert_called_once_with("demo")

    def test_save_failure_short_circuit(self):
        with mock.patch.object(services, "save", return_value={"ok": False, "error": "noexec 区"}):
            r = agent._ti_svc_deploy({"name": "demo", "cmd": "/root/shared/x"})
        self.assertFalse(r["ok"])
        self.assertIn("noexec", r["error"])

    def test_registered_mid_and_grouped(self):
        """svc_deploy 注册进 services 组、mid 危险级（定义落盘+执行面复合）、留痕集在册。"""
        self.assertIn("svc_deploy", agent._TOOL_GROUPS["services"][1])
        self.assertEqual("mid", agent._DANGER_LEVEL["svc_deploy"])
        self.assertIn("svc_deploy", agent._JOURNAL_TOOLS)


if __name__ == "__main__":
    unittest.main()
