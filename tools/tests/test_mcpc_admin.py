# test_mcpc_admin.py —— pyext/mcpc_admin.py + agent.py mcp_admin 工具组主机用例。
# 覆盖：register/remove/list/test 桥 plumbing（ok/err 归一、坏 JSON/桥异常兜底、本地校验不过桥）/
# install 自包含链路（prepare→installFull 主进程装包→自动握手自检；phase 归因与短路、自检不过如实标注）/
# test 冷启动重试收敛 / search 两源解析与降级（mock HTTP）/ agent 工具面（危险分级、留痕集、组对账）/
# mcp_test 验证通过 → 本任务外部工具表热刷新（run 级，mock-LLM 回放）。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyassist import _bridge  # noqa: E402
from pyext import agent, mcpc, mcpc_admin  # noqa: E402


class FakeMcpAdmin:
    """bridge.mcpAdmin 假实现（形状对齐 api/McpAdminApi.kt；可播种 test/install 剧本）。"""

    def __init__(self):
        self.servers = {}
        self.calls = []
        self.test_script = []
        self.prepare_result = {"ok": True, "name": "svc", "port": 8857,
                               "startCmd": "npx -y pkg", "installCmd": "npm install -g pkg"}
        self.finish_result = {"ok": True, "url": "http://127.0.0.1:8857/mcp", "service": "ubuntu-svc"}
        self.full_result = {"ok": True, "url": "http://127.0.0.1:8857/mcp", "service": "ubuntu-svc"}

    def register(self, name, url, token):
        self.calls.append(("register", name, url, token))
        if name in self.servers:
            return json.dumps({"ok": False, "error": "名称「%s」已存在" % name})
        self.servers[name] = {"url": url, "token": token or "", "enabled": True}
        return json.dumps({"ok": True, "name": name})

    def remove(self, name):
        self.calls.append(("remove", name))
        if name not in self.servers:
            return json.dumps({"ok": False, "error": "服务「%s」不存在" % name})
        self.servers.pop(name)
        return json.dumps({"ok": True, "note": "已从注册表移除"})

    def list(self):
        return json.dumps({"ok": True, "corrupted": False, "servers": [
            {"name": n, "url": s["url"], "enabled": True, "managed": False}
            for n, s in self.servers.items()]})

    def test(self, name):
        self.calls.append(("test", name))
        if self.test_script:
            return json.dumps(self.test_script.pop(0))
        if name not in self.servers:
            return json.dumps({"ok": False, "error": "服务「%s」不存在（mcp_list 查已登记服务）" % name})
        return json.dumps({"ok": True, "handshake": "连接成功：mock 1.0（协议 2025-11-25）",
                           "tools": [{"name": "echo", "description": "回声"}]})

    def prepareInstall(self, name, channel, pkg, startCmd, port):
        self.calls.append(("prepareInstall", name, channel, pkg, startCmd, port))
        return json.dumps(dict(self.prepare_result))

    def finishInstall(self, name):
        self.calls.append(("finishInstall", name))
        return json.dumps(dict(self.finish_result))

    def installFull(self, name):
        """主进程装包全包（新自包含链路）：播种 full_result。"""
        self.calls.append(("installFull", name))
        return json.dumps(dict(self.full_result))


class _Bridge:
    def __init__(self, admin):
        self.mcpAdmin = admin


class AdminCase(unittest.TestCase):
    def setUp(self):
        self.admin = FakeMcpAdmin()
        _bridge.set_bridge(_Bridge(self.admin))

    def tearDown(self):
        _bridge.set_bridge(None)


class TestRegisterRemoveList(AdminCase):
    def test_register_ok_and_conflict(self):
        r = mcpc_admin.register("notion", "https://mcp.notion.com/mcp", token="t1")
        self.assertTrue(r["ok"])
        self.assertEqual(("register", "notion", "https://mcp.notion.com/mcp", "t1"), self.admin.calls[-1])
        # 名称冲突：桥错误原文透传（Kotlin 侧校验语义）
        r2 = mcpc_admin.register("notion", "https://x.example/mcp")
        self.assertFalse(r2["ok"])
        self.assertIn("已存在", r2["error"])

    def test_register_local_validation_skips_bridge(self):
        self.assertFalse(mcpc_admin.register("", "https://x/mcp")["ok"])
        self.assertFalse(mcpc_admin.register("a", "")["ok"])
        self.assertEqual([], self.admin.calls, "本地校验不过不得触桥")

    def test_remove_ok_and_missing(self):
        self.admin.servers["x"] = {"url": "http://x/mcp"}
        self.assertTrue(mcpc_admin.remove("x")["ok"])
        self.assertNotIn("x", self.admin.servers)
        self.assertFalse(mcpc_admin.remove("x")["ok"])

    def test_list_shape(self):
        self.admin.servers["a"] = {"url": "http://a/mcp"}
        r = mcpc_admin.list()
        self.assertTrue(r["ok"])
        self.assertFalse(r["corrupted"])
        self.assertEqual("a", r["servers"][0]["name"])
        self.assertIn("managed", r["servers"][0])

    def test_bridge_exception_and_bad_json_normalized(self):
        class Boom:
            def register(self, *a):
                raise RuntimeError("binder 死亡")

            def test(self, *a):
                return "not json{{"

        _bridge.set_bridge(_Bridge(Boom()))
        r = mcpc_admin.register("a", "http://x/mcp")
        self.assertFalse(r["ok"])
        self.assertIn("桥调用失败", r["error"])
        r2 = mcpc_admin.test("a", wait_ready_s=0)
        self.assertFalse(r2["ok"])
        self.assertIn("不可解析", r2["error"])


class TestInstallFlow(AdminCase):
    """新自包含链路：prepare → installFull（主进程装包，输出不过上下文）→ 自动握手自检（复用 test 冷启编排）。"""

    def test_success_self_contained_with_verify(self):
        self.admin.servers["ubuntu-svc"] = {"url": "http://127.0.0.1:8857/mcp"}   # 自检握手可过
        r = mcpc_admin.install("svc", "npm", "pkg")
        self.assertTrue(r["ok"], r)
        self.assertEqual("ubuntu-svc", r["service"])
        self.assertEqual(8857, r["port"])
        self.assertEqual("http://127.0.0.1:8857/mcp", r["url"])
        self.assertTrue(r["verified"])
        self.assertEqual(1, r["tools_count"])
        self.assertEqual(["echo"], r["tools_top"])
        self.assertIn("mcp__", r["note"])
        self.assertEqual(("prepareInstall", "svc", "npm", "pkg", "", 0), self.admin.calls[0])
        self.assertEqual(("installFull", "svc"), self.admin.calls[1])
        self.assertEqual(("test", "ubuntu-svc"), self.admin.calls[2])
        self.assertNotIn(("finishInstall", "svc"), self.admin.calls, "新链路不走旧 finish")

    def test_prepare_fail_no_install(self):
        self.admin.prepare_result = {"ok": False, "error": "名称「SVC」非法（小写字母/数字起头…）"}
        r = mcpc_admin.install("SVC", "npm", "pkg")
        self.assertFalse(r["ok"])
        self.assertEqual("prepare", r["phase"])
        self.assertNotIn(("installFull", "SVC"), self.admin.calls, "prepare 失败不得装包")

    def test_local_validation_phase_prepare(self):
        self.assertEqual("prepare", mcpc_admin.install("", "npm", "pkg")["phase"])
        self.assertEqual("prepare", mcpc_admin.install("a", "golang", "pkg")["phase"])
        self.assertEqual([], self.admin.calls)

    def test_install_full_fail_phase_install(self):
        self.admin.full_result = {"ok": False, "error": "安装命令失败（退出码 1）：EACCES"}
        r = mcpc_admin.install("svc", "npm", "pkg")
        self.assertFalse(r["ok"])
        self.assertEqual("install", r["phase"])
        self.assertIn("退出码 1", r["error"])
        self.assertIn("自定义项已保留", r["hint"])

    def test_verify_fail_still_ok_but_honest(self):
        # 装好了但握手自检不过（服务未进注册表 → test 报不存在）：ok=True、verified=False 如实标注
        r = mcpc_admin.install("svc", "npm", "pkg")
        self.assertTrue(r["ok"])
        self.assertFalse(r["verified"])
        self.assertEqual(0, r["tools_count"])
        self.assertIn("mcp_test", r["note"])


class TestTestRetry(AdminCase):
    def test_cold_retry_converges(self):
        self.admin.servers["svc"] = {"url": "http://127.0.0.1:8857/mcp"}
        self.admin.test_script = [
            {"ok": False, "handshake": "连接失败：Read timed out"},
            {"ok": False, "handshake": "连接失败：Read timed out"},
        ]
        with mock.patch.object(mcpc_admin.time, "sleep") as msleep:
            r = mcpc_admin.test("svc", wait_ready_s=120)
        self.assertTrue(r["ok"], r)
        self.assertEqual("连接成功：mock 1.0（协议 2025-11-25）", r["handshake"])
        self.assertEqual("echo", r["tools"][0]["name"])
        self.assertEqual(2, msleep.call_count, "两次冷失败各睡一次后第三次成功")
        self.assertEqual(3, len([c for c in self.admin.calls if c[0] == "test"]))

    def test_missing_service_no_retry(self):
        with mock.patch.object(mcpc_admin.time, "sleep") as msleep:
            r = mcpc_admin.test("ghost", wait_ready_s=120)
        self.assertFalse(r["ok"])
        self.assertIn("不存在", r["error"])
        msleep.assert_not_called()

    def test_budget_exhausted_returns_last_error(self):
        self.admin.servers["svc"] = {"url": "http://x/mcp"}
        self.admin.test_script = [{"ok": False, "handshake": "连接失败：Read timed out"}] * 50
        clock = {"t": 0.0}
        with mock.patch.object(mcpc_admin.time, "monotonic", side_effect=lambda: clock["t"]), \
                mock.patch.object(mcpc_admin.time, "sleep", side_effect=lambda s: clock.__setitem__("t", clock["t"] + s)):
            r = mcpc_admin.test("svc", wait_ready_s=8)
        self.assertFalse(r["ok"])
        self.assertIn("连接失败", r["handshake"])


class TestSearch(unittest.TestCase):
    NPM_PAYLOAD = {"objects": [
        {"package": {"name": "@modelcontextprotocol/server-filesystem", "version": "2026.1.0",
                     "description": "MCP filesystem server"}},
        {"package": {"name": "12306-mcp", "version": "0.3.10", "description": "火车票查询"}},
    ]}
    MCP_PAYLOAD = {"servers": [
        {"server": {"name": "io.github.modelcontextprotocol/server-filesystem",
                    "description": "官方文件系统服务", "version": "1.0",
                    "packages": [{"registryType": "npm", "identifier": "@modelcontextprotocol/server-filesystem"},
                                 {"registryType": "pypi", "identifier": "mcp-fs"}]}},
        {"server": {"name": "com.example/remote-only", "description": "纯远程", "version": "0.1",
                    "packages": []}},
    ]}

    def _mock_http(self, npm=None, mcp=None):
        def fake(url, timeout=12):
            if "npmmirror" in url:
                if isinstance(npm, Exception):
                    raise npm
                return npm
            if isinstance(mcp, Exception):
                raise mcp
            return mcp
        return mock.patch.object(mcpc_admin, "_get_json", side_effect=fake)

    def test_both_sources_merged(self):
        with self._mock_http(npm=self.NPM_PAYLOAD, mcp=self.MCP_PAYLOAD):
            r = mcpc_admin.search("filesystem")
        self.assertTrue(r["ok"])
        srcs = [x["source"] for x in r["results"]]
        self.assertEqual(["npm", "npm", "mcp", "mcp"], srcs)
        official = r["results"][2]
        self.assertEqual("@modelcontextprotocol/server-filesystem", official["npm"])
        self.assertEqual("mcp-fs", official["pip"], "npm/pip 标识带给 mcp_install 用")
        self.assertNotIn("npm", r["results"][3])
        self.assertIn("mcp_install", r["usage"])

    def test_official_unreachable_degrades_with_note(self):
        with self._mock_http(npm=self.NPM_PAYLOAD, mcp=RuntimeError("DNS 解析失败")):
            r = mcpc_admin.search("x")
        self.assertTrue(r["ok"])
        self.assertEqual(["npm", "npm"], [x["source"] for x in r["results"]])
        self.assertIn("官方注册表不可达", r["note"])

    def test_both_dead_ok_false(self):
        with self._mock_http(npm=RuntimeError("offline"), mcp=RuntimeError("offline")):
            r = mcpc_admin.search("x")
        self.assertFalse(r["ok"])
        self.assertIn("两个搜索源都不可用", r["error"])

    def test_blank_query(self):
        self.assertFalse(mcpc_admin.search("  ")["ok"])


# ─── agent 工具面 ───

def _run_agent(scripted, setup_bridge=None):
    """mock-LLM 回放驱动（照 test_agent_wave2._run 打桩面）：scripted=每轮 (content, calls, err)。
    返回 (final, captured)——captured 含每轮 tools 名表与 tool 消息 content。"""
    captured = {"rounds_tools": {}, "tool_msgs": []}
    state = {"round": 0}

    def fake_chat(messages, api_key, on_delta, **kw):
        state["round"] += 1
        r = state["round"]
        tools = kw.get("tools") or []
        captured["rounds_tools"][r] = [t["function"]["name"] for t in tools]
        captured["tool_msgs"] = [str(m.get("content", "")) for m in messages if m.get("role") == "tool"]
        item = scripted[r - 1] if r - 1 < len(scripted) else AssertionError("剧本耗尽 r%d" % r)
        content, calls, err = item
        for i, c in enumerate(calls or []):
            c.setdefault("id", "r%dc%d" % (r, i))
        return content, calls, err

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools") as m_tools, \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        # 启动时无外部工具；mcp_test 触发热刷新时返回新服务工具
        new_tool = {"type": "function", "function": {
            "name": "mcp__svc__echo", "description": "[外部服务 svc] 回声",
            "parameters": {"type": "object", "properties": {}}}}
        srv = {"name": "svc", "url": "http://127.0.0.1:8857/mcp", "token": "", "enabled": True}
        m_tools.side_effect = [([], {}), ([new_tool], {"mcp__svc__echo": (srv, "echo", True)})]
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试 MCP 服务")
    return final, captured


def _call(name, args):
    return ("", [{"id": "", "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


class TestAgentToolFace(AdminCase):
    def test_danger_levels_and_journal(self):
        self.assertEqual("mid", agent._DANGER_LEVEL["mcp_register"])
        self.assertEqual("high", agent._DANGER_LEVEL["mcp_install"])
        self.assertEqual("high", agent._DANGER_LEVEL["mcp_remove"])
        self.assertNotIn("mcp_test", agent._DANGER_LEVEL)
        self.assertNotIn("mcp_search", agent._DANGER_LEVEL)
        for t in ("mcp_register", "mcp_install", "mcp_remove"):
            self.assertIn(t, agent._JOURNAL_TOOLS, t)

    def test_group_membership(self):
        self.assertIn("mcp_admin", agent._TOOL_GROUPS)
        self.assertEqual(("mcp_search", "mcp_install", "mcp_test", "mcp_register", "mcp_remove"),
                         agent._TOOL_GROUPS["mcp_admin"][1])

    def test_mcp_test_success_refreshes_current_task_tools(self):
        """mcp_test 验证通过 → reset_agent_tools_cache + 本任务工具表热刷新（下轮即带 mcp__ 工具）。"""
        self.admin.servers["svc"] = {"url": "http://127.0.0.1:8857/mcp"}
        with mock.patch.object(mcpc, "reset_agent_tools_cache") as m_reset:
            final, cap = _run_agent([
                _call("mcp_test", {"name": "svc"}),
                ("验证通过，已可直接调用", [], None),
            ])
        m_reset.assert_called()
        self.assertNotIn("mcp__svc__echo", cap["rounds_tools"][1], "第 1 轮（任务启动采集）尚无新工具")
        self.assertIn("mcp__svc__echo", cap["rounds_tools"][2], "热刷新后第 2 轮即并入")
        self.assertTrue(any("本任务工具表已刷新" in c for c in cap["tool_msgs"]), cap["tool_msgs"])

    def test_mcp_test_fail_no_refresh(self):
        self.admin.test_script = [{"ok": False, "error": "服务「ghost」不存在（mcp_list 查已登记服务）"}]
        with mock.patch.object(mcpc, "reset_agent_tools_cache") as m_reset:
            final, cap = _run_agent([
                _call("mcp_test", {"name": "ghost"}),
                ("服务不存在", [], None),
            ])
        m_reset.assert_not_called()
        self.assertNotIn("mcp__svc__echo", cap["rounds_tools"][2])

    def test_register_success_resets_cache(self):
        with mock.patch.object(mcpc, "reset_agent_tools_cache") as m_reset:
            r = agent._DISPATCH["mcp_register"]({"name": "qq", "url": "https://q.example/mcp"})
        self.assertTrue(r["ok"], r)
        m_reset.assert_called()
        self.assertIn("mcp_test", r["note"])

    def test_install_ok_triggers_hot_refresh(self):
        """2026-09 普查 #3 修复：mcp_install 装完即 _refresh_ext_tools 热并入本任务（成败如实标注）。"""
        with mock.patch.object(mcpc_admin, "install",
                               return_value={"ok": True, "verified": True, "note": "已装"}), \
                mock.patch.object(agent, "_refresh_ext_tools", return_value=True) as m_ref:
            r = agent._DISPATCH["mcp_install"]({"name": "svc", "channel": "npm", "package": "p"})
        self.assertTrue(r["ok"])
        m_ref.assert_called_once()
        self.assertIn("热并入", r["note"])

    def test_install_fail_no_refresh(self):
        with mock.patch.object(mcpc_admin, "install",
                               return_value={"ok": False, "error": "端口被占用", "phase": "install"}), \
                mock.patch.object(agent, "_refresh_ext_tools") as m_ref:
            r = agent._DISPATCH["mcp_install"]({"name": "svc", "channel": "npm", "package": "p"})
        self.assertFalse(r["ok"])
        m_ref.assert_not_called()

    def test_install_refresh_failure_annotated_not_amplified(self):
        with mock.patch.object(mcpc_admin, "install",
                               return_value={"ok": True, "verified": True, "note": "已装"}), \
                mock.patch.object(agent, "_refresh_ext_tools", return_value=False):
            r = agent._DISPATCH["mcp_install"]({"name": "svc", "channel": "npm", "package": "p"})
        self.assertTrue(r["ok"], "刷新未成不放大成安装失败")
        self.assertIn("下个任务自动可用", r["note"])

    def test_search_tool_schema_and_call(self):
        t = next(t for t in agent.TOOLS if t["function"]["name"] == "mcp_search")
        self.assertIn("mcp_install 一站式装+自检", t["function"]["description"])
        with mock.patch.object(mcpc_admin, "_get_json",
                               side_effect=lambda url, timeout=12: TestSearch.NPM_PAYLOAD
                               if "npmmirror" in url else (_ for _ in ()).throw(RuntimeError("x"))):
            r = agent._DISPATCH["mcp_search"]({"query": "fs"})
        self.assertTrue(r["ok"], r)
        self.assertIn("note", r)


if __name__ == "__main__":
    unittest.main()
