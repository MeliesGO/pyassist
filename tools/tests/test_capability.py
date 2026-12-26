# test_capability.py —— pyext/capability.py（统一能力注册表，第一波）主机用例。
# 覆盖：collect 五族 kind 与 invoke_hint / 60s TTL 缓存 / search 打分排序（中文命中组、英文命中 MCP 服务、
# 同分 kind 优先序）/ capability_search 工具注册进核心常驻集 / 组索引迁移后内容不回归 /
# system 注入含能力检索指引 / 工具结果 1500 字符截断 / 单族失败占位条目 /
# P2 效率与新鲜度：MCP 族并发采集（耗时<串行、保序、单服务异常占位）、锁外采集不阻塞读、
# invalidate() 显式失效、工作区指纹自检（scripts 目录变化 TTL 内触发重采）。
# 打桩方式照 test_agent_wave2.py：数据源经 collect(_src=...) 注入或 mock.patch capability._default_sources，
# 不触 bridge/网络。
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

from pyext import agent, capability  # noqa: E402


def _fake_sources():
    """五族假数据源：组 2 / 核心工具 1 / MCP 服务 1（可达，2 工具）/ 脚本 2（1 暴露 1 未暴露）/ WebApp 1。"""
    return {
        "groups": lambda: {
            "notify_ops": ("通知栏操作（列表/内联回复/按钮/清除）",
                           ("notify_list", "notify_reply", "notify_action", "notify_dismiss")),
            "vdb": ("向量库共享空间（政策/考点/应用数据）",
                    ("vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save", "vdb_forget")),
        },
        "core_tools": lambda: [
            {"type": "function", "function": {
                "name": "run_script", "description": "立即运行一个脚本并拿到输出（同步等待结束）",
                "parameters": {"type": "object",
                               "properties": {"id": {"type": "integer"}}, "required": ["id"]}}},
        ],
        "mcp_servers": lambda: [{"name": "translator", "url": "http://127.0.0.1:9/mcp", "enabled": True}],
        "mcp_tools": lambda srv: {"ok": True, "tools": [
            {"name": "translate_text", "description": "翻译文本"},
            {"name": "detect_language", "description": "语种检测"}]},
        "scripts": lambda: {"ok": True, "scripts": [
            {"id": 7, "name": "每日简报", "description": "生成并播报今日日报", "exposeName": "daily.brief"},
            {"id": 8, "name": "私有脚本", "description": "未暴露", "exposeName": ""}]},
        "webapps": lambda: {"ok": True, "apps": [
            {"appId": "打卡", "name": "打卡面板", "files": ["index.js", "manifest.json"]}]},
        "watches": lambda: {"watches": [
            {"id": 3, "name": "电量提醒", "resource": "device://battery",
             "enabled": True, "config": {"semantic": "becomes"}, "evidence": "条件成立"}]},
    }


def _entries():
    return capability.collect(_src=_fake_sources())


class TestCollectKinds(unittest.TestCase):
    """collect 五族覆盖：id/kind/name/desc/invoke_hint 形态与筛选规则。"""

    def test_all_kinds_present(self):
        entries = _entries()
        by_kind = {}
        for e in entries:
            by_kind.setdefault(e["kind"], []).append(e)
        self.assertEqual({"builtin_group", "builtin_tool", "mcp_service", "script", "webapp",
                          "workflow", "panel", "trigger", "service", "memory_space", "device", "watch"},
                         set(by_kind), "12 族 kind 必须全覆盖（缺源族落采集失败占位）")
        for e in entries:
            self.assertTrue(e["id"] and e["name"] and e["invoke_hint"], e)

    def test_builtin_group_entry(self):
        g = next(e for e in _entries() if e["kind"] == "builtin_group" and e["name"] == "notify_ops")
        self.assertEqual("group:notify_ops", g["id"])
        self.assertIn("通知栏操作", g["desc"])
        self.assertIn("notify_reply", g["desc"], "组条目 desc 必须含成员名")
        self.assertIn('enable_tools(groups=["notify_ops"])', g["invoke_hint"])

    def test_builtin_tool_entry_has_schema(self):
        t = next(e for e in _entries() if e["kind"] == "builtin_tool")
        self.assertEqual("tool:run_script", t["id"])
        self.assertIsInstance(t.get("schema"), dict, "核心工具条目必须带 schema")
        self.assertIn("run_script(...)", t["invoke_hint"])

    def test_mcp_service_entry(self):
        m = next(e for e in _entries() if e["kind"] == "mcp_service")
        self.assertEqual("mcp:translator", m["id"])
        self.assertIn("translate_text", m["desc"], "服务条目 desc 必须含 tools/list 摘要")
        self.assertIn("mcp__translator__", m["invoke_hint"])

    def test_mcp_unreachable_degrades(self):
        src = _fake_sources()
        src["mcp_tools"] = lambda srv: {"ok": False, "error": "连接拒绝"}
        m = next(e for e in capability.collect(_src=src) if e["kind"] == "mcp_service")
        self.assertIn("不可达", m["desc"])
        self.assertIn("不可达", m["invoke_hint"])

    def test_script_only_exposed(self):
        scripts = [e for e in _entries() if e["kind"] == "script"]
        self.assertEqual(1, len(scripts), "只有带 exposeName 的脚本进能力表")
        s = scripts[0]
        self.assertEqual("script:7", s["id"])
        self.assertEqual("daily.brief", s["name"], "script 条目 name=暴露别名")
        self.assertIn("每日简报", s["desc"])
        self.assertIn("run_script(id=7)", s["invoke_hint"])

    def test_webapp_entry(self):
        w = next(e for e in _entries() if e["kind"] == "webapp")
        self.assertEqual("webapp:打卡", w["id"])
        self.assertEqual("打卡面板", w["name"])
        self.assertIn("pyassist://webapp/打卡", w["invoke_hint"])

    def test_watch_entry(self):
        w = next(e for e in _entries() if e["kind"] == "watch")
        self.assertEqual("watch:3", w["id"])
        self.assertEqual("pyres://watch/3", w["uri"])
        self.assertEqual("电量提醒", w["name"])
        self.assertIn("监控中", w["desc"])
        self.assertIn("device://battery", w["desc"])
        self.assertIn("watch_toggle(id=3)", w["invoke_hint"])

    def test_section_failure_placeholder(self):
        """单族炸 → 落「本族采集失败」占位条目（与 MCP 不可达口径统一），不静默缺席、不拖垮其他族。"""
        src = _fake_sources()
        src["scripts"] = lambda: 1 / 0  # 单族炸
        entries = capability.collect(_src=src)
        kinds = {e["kind"] for e in entries}
        self.assertIn("builtin_group", kinds, "单族失败不得拖垮其他族")
        self.assertIn("webapp", kinds)
        ph = [e for e in entries if e["kind"] == "script"]
        self.assertEqual(1, len(ph), "失败族必须落恰好一条占位条目")
        self.assertEqual("error:script", ph[0]["id"])
        self.assertIn("采集失败", ph[0]["name"])
        self.assertIn("采集失败", ph[0]["desc"])
        self.assertTrue(ph[0]["invoke_hint"], "占位条目也要给调用指引（口径统一）")

    def test_mcp_servers_source_failure_placeholder(self):
        """MCP 注册表读取整族炸 → mcp_service 占位条目（原来只有单服务不可达占位，整族口径补齐）。"""
        src = _fake_sources()
        src["mcp_servers"] = lambda: 1 / 0
        entries = capability.collect(_src=src)
        ph = [e for e in entries if e["kind"] == "mcp_service"]
        self.assertEqual(1, len(ph))
        self.assertEqual("error:mcp_service", ph[0]["id"])
        self.assertIn("采集失败", ph[0]["desc"])


class TestCollectTTL(unittest.TestCase):
    """60s TTL：缓存期内重采 0 次；过期/refresh 重采。"""

    def setUp(self):
        capability._CACHE.update(ts=0.0, entries=None)

    def tearDown(self):
        capability._CACHE.update(ts=0.0, entries=None)

    def test_ttl_cache(self):
        builds = []

        def fake_default():
            builds.append(1)
            return _fake_sources()

        with mock.patch.object(capability, "_default_sources", side_effect=fake_default):
            first = capability.collect()
            second = capability.collect()
            self.assertEqual(1, len(builds), "TTL 内第二次 collect 必须命中缓存")
            self.assertIs(first, second)
            # 过期重采
            capability._CACHE["ts"] -= capability.TTL_S + 1
            capability.collect()
            self.assertEqual(2, len(builds), "TTL 过期必须重采")
            # refresh 强制重采
            capability.collect(refresh=True)
            self.assertEqual(3, len(builds), "refresh=True 必须强制重采")


class TestMcpConcurrentCollect(unittest.TestCase):
    """MCP 族并发采集（P2 效率修复）：总耗时 < 串行和；条目保序；单服务异常落不可达占位。"""

    def _slow_sources(self, n=3, delay=0.4):
        src = _fake_sources()
        src["mcp_servers"] = lambda: [
            {"name": "svc%d" % i, "url": "http://127.0.0.1:9/%d" % i, "enabled": True}
            for i in range(n)]

        def _slow(srv):
            time.sleep(delay)
            return {"ok": True, "tools": [{"name": "t_%s" % srv["name"], "description": "x"}]}
        src["mcp_tools"] = _slow
        return src

    def test_concurrent_faster_than_serial(self):
        start = time.time()
        entries = capability.collect(_src=self._slow_sources(n=3, delay=0.4))
        elapsed = time.time() - start
        mcps = [e for e in entries if e["kind"] == "mcp_service"]
        self.assertEqual(3, len(mcps))
        self.assertLess(elapsed, 0.9,
                        "3 服务×0.4s 并发采集必须显著低于串行 1.2s（实测 %.2fs）" % elapsed)

    def test_order_follows_registry(self):
        entries = capability.collect(_src=self._slow_sources(n=3, delay=0.05))
        names = [e["name"] for e in entries if e["kind"] == "mcp_service"]
        self.assertEqual(["svc0", "svc1", "svc2"], names, "并发采集不得打乱注册表配置顺序")

    def test_single_service_exception_unreachable_entry(self):
        """单服务 mcp_tools 抛异常 → 该服务落「不可达」条目（与 mcpc 失败返回口径统一），不拖垮整族。"""
        src = self._slow_sources(n=3, delay=0.01)

        def _mixed(srv):
            if srv["name"] == "svc1":
                raise RuntimeError("boom")
            return {"ok": True, "tools": [{"name": "t", "description": "x"}]}
        src["mcp_tools"] = _mixed
        entries = capability.collect(_src=src)
        mcps = {e["name"]: e for e in entries if e["kind"] == "mcp_service"}
        self.assertEqual(3, len(mcps))
        self.assertIn("不可达", mcps["svc1"]["desc"])
        self.assertIn("boom", mcps["svc1"]["desc"])
        self.assertNotIn("不可达", mcps["svc0"]["desc"])


class TestCollectLocking(unittest.TestCase):
    """锁缩小（P2）：采集在锁外——重建期间并发读吃旧缓存不阻塞。"""

    def setUp(self):
        capability.invalidate()

    def tearDown(self):
        capability.invalidate()

    def test_read_not_blocked_by_slow_rebuild(self):
        fast = _fake_sources()
        slow = _fake_sources()
        slow["scripts"] = lambda: (time.sleep(1.0) or {"ok": True, "scripts": [
            {"id": 99, "name": "慢脚本", "description": "", "exposeName": "slow.one"}]})
        state = {"src": fast}
        with mock.patch.object(capability, "_default_sources", side_effect=lambda: state["src"]):
            warm = capability.collect()          # 热缓存（快数据源）
            state["src"] = slow
            done = []

            def _rebuild():
                done.append(capability.collect(refresh=True))
            t = threading.Thread(target=_rebuild)
            t.start()
            time.sleep(0.2)                      # 确保重建线程已进锁外采集段
            start = time.time()
            got = capability.collect()           # 并发读：应秒回旧缓存
            elapsed = time.time() - start
            t.join()
        self.assertLess(elapsed, 0.7, "重建期间缓存读不得被采集阻塞（实测 %.2fs）" % elapsed)
        self.assertIs(got, warm, "重建未完成前读到的是旧缓存条目")
        self.assertTrue(any(e["name"] == "slow.one" for e in done[0]), "重建结果生效")
        self.assertIsNot(done[0], warm)


class TestInvalidateAndFingerprint(unittest.TestCase):
    """G2 新鲜度：invalidate() 显式失效 + 工作区指纹自检（create_script 后 TTL 内立即可见）。"""

    def setUp(self):
        capability.invalidate()

    def tearDown(self):
        capability.invalidate()

    def _counting_sources(self, counter):
        def fake_default():
            counter.append(1)
            return _fake_sources()
        return fake_default

    def test_invalidate_forces_rebuild_within_ttl(self):
        builds = []
        with mock.patch.object(capability, "_default_sources",
                               side_effect=self._counting_sources(builds)):
            capability.collect()
            capability.collect()
            self.assertEqual(1, len(builds), "TTL 内命中缓存")
            capability.invalidate()
            capability.collect()
            self.assertEqual(2, len(builds), "invalidate() 后 TTL 内也必须重采")

    def test_workspace_fingerprint_change_rebuilds(self):
        """工作区 scripts 目录出现/增文件 → 指纹变 → TTL 内重采（G2：create_script 后立即检索可见）。"""
        builds = []
        home = os.environ["HOME"]
        ws_scripts = os.path.join(home, "workspace", "scripts")   # ws_root() 缺省 = $HOME/workspace
        with mock.patch.object(capability, "_default_sources",
                               side_effect=self._counting_sources(builds)):
            capability.collect()
            capability.collect()
            self.assertEqual(1, len(builds))
            os.makedirs(ws_scripts)                # scripts 目录出现（指纹 None → 有）
            capability.collect()
            self.assertEqual(2, len(builds), "目录出现必须触发重采")
            with open(os.path.join(ws_scripts, "新脚本.py"), "w", encoding="utf-8") as f:
                f.write("# @uuid t\n")            # 目录条目数 +1（兜同秒 mtime 粒度）
            capability.collect()
            self.assertEqual(3, len(builds), "目录内增文件必须触发重采")

    def test_fingerprint_stable_no_rebuild(self):
        builds = []
        with mock.patch.object(capability, "_default_sources",
                               side_effect=self._counting_sources(builds)):
            capability.collect()
            capability.collect()
            capability.collect()
            self.assertEqual(1, len(builds), "指纹稳定 + TTL 内不得重采")


class TestSearchScoring(unittest.TestCase):
    """search 打分排序：中文命中组 / 英文命中 MCP 服务 / 同分 kind 优先序 / limit 与空查询。"""

    def test_chinese_query_hits_group(self):
        hits = capability.search("通知", _entries=_entries())
        self.assertTrue(hits)
        self.assertEqual("builtin_group", hits[0]["kind"])
        self.assertEqual("notify_ops", hits[0]["name"])
        self.assertIn("enable_tools", hits[0]["invoke_hint"])

    def test_english_query_hits_mcp_service(self):
        hits = capability.search("translate", _entries=_entries())
        self.assertTrue(hits)
        self.assertEqual("mcp_service", hits[0]["kind"])
        self.assertEqual("translator", hits[0]["name"])
        self.assertIn("mcp__translator__", hits[0]["invoke_hint"])

    def test_chinese_query_hits_exposed_script(self):
        hits = capability.search("日报", _entries=_entries())
        self.assertTrue(hits)
        self.assertEqual("script", hits[0]["kind"])
        self.assertEqual("daily.brief", hits[0]["name"])
        self.assertIn("run_script(id=7)", hits[0]["invoke_hint"])

    def test_tie_break_kind_order(self):
        # 「脚本」同分命中 builtin_tool(run_script) 与 script(暴露脚本)：核心工具排前
        hits = capability.search("脚本", _entries=_entries())
        kinds = [h["kind"] for h in hits]
        self.assertIn("builtin_tool", kinds)
        self.assertIn("script", kinds)
        self.assertLess(kinds.index("builtin_tool"), kinds.index("script"))

    def test_limit_and_empty_query(self):
        self.assertEqual([], capability.search("", _entries=_entries()))
        self.assertEqual([], capability.search("   ", _entries=_entries()))
        hits = capability.search("notify", limit=1, _entries=_entries())
        self.assertEqual(1, len(hits))
        self.assertEqual([], capability.search("绝不存在的关键词xyz", _entries=_entries()))


class TestAgentIntegration(unittest.TestCase):
    """agent 接入：工具注册进核心集 / 组索引迁移不回归 / system 注入检索指引 / 结果截断。"""

    def setUp(self):
        capability._CACHE.update(ts=0.0, entries=None)

    def tearDown(self):
        capability._CACHE.update(ts=0.0, entries=None)

    def test_capability_search_registered_in_core(self):
        self.assertIn("capability_search", agent._CORE_TOOLS, "capability_search 必须进核心常驻集")
        self.assertIn("capability_search", agent._DISPATCH)
        names = {t["function"]["name"] for t in agent.TOOLS}
        self.assertIn("capability_search", names)
        for g, (_d, members) in agent._TOOL_GROUPS.items():
            self.assertNotIn("capability_search", members, "核心工具不得重复进领域组")

    def test_groups_index_text_migrated_content(self):
        # 迁移后内容不回归：同一行式格式（组名+中文别名+一句话+成员），与 G2 原断言同源；
        # 2026-09-29 评估报告⑤：组名后挂中文别名、末尾恒挂 mcp 虚拟组行（成员动态不入静态组）
        text = capability.groups_index_text()
        self.assertEqual(text, capability.groups_index_text(agent._TOOL_GROUPS))
        for name, (desc, members) in agent._TOOL_GROUPS.items():
            self.assertIn("- %s（%s）：%s（%s）" % (
                name, "/".join(agent._GROUP_CN_ALIAS[name]), desc, "、".join(members)), text)
        self.assertIn("webapp", text)
        self.assertIn("notify_ops", text)
        self.assertIn(agent._MCP_GROUP_INDEX_LINE, text, "mcp 虚拟组必须登记进组索引")

    def test_system_prompt_has_search_guide(self):
        final, seen, _out = _run_with_chat([("好", [], None)])
        self.assertEqual("好", final)
        sys_text = "\n".join(str(m.get("content")) for m in seen[0]["messages"] if m.get("role") == "system")
        self.assertIn("领域工具组索引", sys_text)
        self.assertIn("能力检索指引", sys_text)
        self.assertIn("capability_search", sys_text)
        self.assertIn("capability_search", seen[0]["tool_names"], "核心常驻集每轮都发")

    def test_tool_returns_hint_and_truncates(self):
        with mock.patch.object(capability, "_default_sources", side_effect=_fake_sources):
            r = agent._ti_capability_search({"query": "通知"})
            self.assertTrue(r["ok"], r)
            self.assertEqual("notify_ops", r["results"][0]["name"])
            self.assertIn("invoke_hint", r["results"][0])
            # 大量条目截 1500 字符
            big = _fake_sources()
            big["scripts"] = lambda: {"ok": True, "scripts": [
                {"id": i, "name": "脚本%d" % i, "description": "长描述" * 30, "exposeName": "exp.%d" % i}
                for i in range(50)]}
            with mock.patch.object(capability, "_default_sources", side_effect=lambda: big):
                capability._CACHE.update(ts=0.0, entries=None)
                r2 = agent._ti_capability_search({"query": "脚本", "limit": 50})
                self.assertLessEqual(len(json.dumps(r2, ensure_ascii=False)), 1500)
                self.assertGreaterEqual(r2["count"], 1)
                self.assertTrue(r2.get("truncated"))

    def test_tool_no_hit_hint(self):
        with mock.patch.object(capability, "_default_sources", side_effect=_fake_sources):
            r = agent._ti_capability_search({"query": "绝不存在xyz"})
            self.assertTrue(r["ok"])
            self.assertEqual(0, r["count"])
            self.assertIn("hint", r)


def _run_with_chat(scripted, skills=None, **run_kwargs):
    """跑 agent.run（照 test_agent_wave2.py 打桩）：捕获首轮 messages 与 tools 名清单。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append({
            "messages": [dict(m) for m in messages],
            "tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])],
        })
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills",
                              return_value=[dict(s) for s in (skills if skills is not None else [])]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue()


class TestCapabilityMain(unittest.TestCase):
    """main()（internal:capability 通道）：collect 单行 JSON stdout 契约（Kotlin 按行取 '[' 开头行解析）。"""

    def test_main_prints_single_line_json(self):
        with mock.patch.object(capability, "_default_sources", side_effect=_fake_sources), \
                mock.patch.dict(capability._CACHE, {"ts": 0.0, "entries": None}):
            buf = io.StringIO()
            with redirect_stdout(buf):
                capability.main()
        out = buf.getvalue()
        # 单行：末尾换行外无内部换行
        self.assertEqual(1, len(out.strip().splitlines()))
        entries = json.loads(out.strip())
        self.assertIsInstance(entries, list)
        kinds = {e["kind"] for e in entries}
        self.assertIn("builtin_group", kinds)
        self.assertIn("webapp", kinds)
        # 每行形态与 collect 一致（Kotlin 解析契约）
        for e in entries:
            self.assertIn("id", e)
            self.assertIn("invoke_hint", e)


class TestUriAndResolve(unittest.TestCase):
    """UR 层（第二波）守卫：全条目带 uri、resolve 各 kind 正例/别名/负例、新 6 族采集。"""

    SRC = {
        "groups": lambda: {"memory": ("记忆库", ("memory_forget",))},
        "core_tools": lambda: [{"function": {"name": "run_script", "description": "跑脚本",
                                             "parameters": {"type": "object"}}}],
        "mcp_servers": lambda: [],
        "mcp_tools": lambda srv: {},
        "scripts": lambda: {"scripts": [{"id": 42, "name": "天气抓取", "exposeName": "weather",
                                          "description": "抓天气"}]},
        "webapps": lambda: {"apps": [{"appId": "dash", "name": "仪表盘", "files": ["index.js"]}]},
        "workflows": lambda: {"workflows": [{"id": 7, "name": "晨间例行", "description": "日报"}]},
        "panels": lambda: {"panels": [{"name": "家居", "icon": "🏠", "path": "/x"}]},
        "triggers": lambda: {"triggers": [{"id": 9, "type": "SCHEDULE", "name": "晨间例行",
                                            "enabled": True, "scriptId": 42, "configJson": "{}"}]},
        "services": lambda: {"services": [{"name": "frpc", "status": "running"}]},
        "spaces": lambda: {"spaces": ["agent", "shared:exam"]},
        "devices": lambda: {"devices": [{"name": "PC"}]},
        "watches": lambda: {"watches": [{"id": 5, "name": "盯服务器", "resource": "dspace://runs",
                                          "enabled": False, "config": {"semantic": "changes"},
                                          "evidence": ""}]},
    }

    @classmethod
    def setUpClass(cls):
        cls.entries = capability.collect(_src=cls.SRC)

    def test_all_kinds_present_with_uri(self):
        kinds = {e["kind"] for e in self.entries}
        self.assertEqual({"builtin_group", "builtin_tool", "script", "webapp", "workflow",
                          "panel", "trigger", "service", "memory_space", "device", "watch"}, kinds)
        for e in self.entries:
            self.assertTrue(e.get("uri", "").startswith("pyres://"),
                            "条目缺统一 uri：%s" % e["id"])
            self.assertIn("id", e)   # 旧字段保留（Kotlin 能力目录契约）

    def test_resolve_exact_and_alias(self):
        # 精确 uri：脚本按 id
        r = capability.resolve("pyres://script/42", _entries=self.entries)
        self.assertTrue(r["ok"])
        self.assertEqual("run_script", r["action"]["tool"])
        self.assertEqual({"id": "42"}, r["action"]["args"])
        # 别名：脚本按暴露名（name=weather）
        r = capability.resolve("pyres://script/weather", _entries=self.entries)
        self.assertTrue(r["ok"] and r["action"]["tool"] == "run_script")
        # 工作流/服务/记忆空间/设备/面板/触发器
        for uri, tool in (("pyres://workflow/7", "run_workflow"),
                          ("pyres://service/frpc", "svc_status"),
                          ("pyres://memory_space/shared:exam", "vdb_search"),
                          ("pyres://device/PC", "device_capabilities"),
                          ("pyres://panel/家居", "get_panel_state"),
                          ("pyres://trigger/9", "toggle_trigger")):
            r = capability.resolve(uri, _entries=self.entries)
            self.assertTrue(r["ok"], uri)
            self.assertEqual(tool, r["action"]["tool"], uri)
        # WebApp → open 深链
        r = capability.resolve("pyres://webapp/dash", _entries=self.entries)
        self.assertEqual("pyassist://webapp/dash", r["action"]["open"])
        # 缩写 kind 段：group/tool
        r = capability.resolve("pyres://group/memory", _entries=self.entries)
        self.assertTrue(r["ok"] and r["action"]["tool"] == "enable_tools")
        r = capability.resolve("pyres://tool/run_script", _entries=self.entries)
        self.assertTrue(r["ok"] and r["action"]["tool"] == "run_script")

    def test_resolve_negative_and_suggestions(self):
        r = capability.resolve("pyres://script/999", _entries=self.entries)
        self.assertFalse(r["ok"])
        self.assertTrue(r.get("suggestions"), "未命中应给同族建议")
        r = capability.resolve("http://x/y", _entries=self.entries)
        self.assertFalse(r["ok"])
        self.assertIn("非法", r["error"])

    def test_new_family_fail_placeholder(self):
        src = dict(self.SRC)
        src["workflows"] = lambda: (_ for _ in ()).throw(RuntimeError("桥炸了"))
        entries = capability.collect(_src=src)
        err = [e for e in entries if e["kind"] == "workflow"]
        self.assertEqual(1, len(err), "采集失败族应落占位条目")
        self.assertIn("采集失败", err[0]["desc"])


if __name__ == "__main__":
    unittest.main()
