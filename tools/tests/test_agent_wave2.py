# test_agent_wave2.py —— agent 引擎改进第二波用例（G2 工具分级加载 / G4 预算化压缩 / G3 delegate 子代理）。
# 打桩方式照 test_agent_wave1.py：mock.patch.object 桩 _chat_openai/_load_skills/memdb/apiinfo/mcpc，
# fake_chat 捕获每轮 messages 与 tools kwarg 断言分级 schema；delegate 线程桩 agent.run。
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
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


def _run_with_chat(scripted, skills=None, task="测试任务", **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err) 或异常...]；返回 (final, calls_seen, stdout)。
    calls_seen=[{"messages": [...], "tool_names": [...]}]——tools kwarg 的名字清单逐轮捕获。"""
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
            final = agent.run(task, **run_kwargs)
    return final, seen, buf.getvalue()


def _tool_call(name, args):
    return ("", [{"id": "c1", "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


class TestG2GroupingDriftGuard(unittest.TestCase):
    """G2 分组漂移守卫：核心集∪各组 == TOOLS 全集、互不重叠、成员真实存在。"""

    def test_full_coverage_no_overlap(self):
        names = {t["function"]["name"] for t in agent.TOOLS}
        core = set(agent._CORE_TOOLS)
        members = []
        for g, (_d, ms) in agent._TOOL_GROUPS.items():
            members.extend(ms)
        grp = set(members)
        self.assertEqual(names, core | grp, "核心集∪领域组必须等于 TOOLS 全集")
        self.assertFalse(core & grp, "核心集与领域组不得重叠")
        self.assertEqual(len(members), len(grp), "组间成员不得重复")
        self.assertFalse((core | grp) - names, "分组引用了不存在的工具名")

    def test_s2b_counts_and_roster(self):
        """S2b 重划对账：核心 26（-3 goals 迁出 +create_script/query_data 升入）+ 16 组 74 成员 = 100 全集。
        （mcp_admin 组 2026-09-21 加入：15 组 66 成员 92 全集 → 16 组 71 成员 97 全集；
        svc_deploy 一站式 2026-09-23 加入：71 成员 97 全集 → 72 成员 98 全集；
        timemachine_search 时光机 2026-09-24 加入：72 成员 98 全集 → 73 成员 99 全集；
        update_profile 画像蒸馏 2026-09-29 加入（心智层 S2b）：73 成员 99 全集 → 74 成员 100 全集；
        follow_up 回访沉淀 2026-09-29 加入（心智层 S4）：74 成员 100 全集 → 75 成员 101 全集；
        jobs 任务队列（B3 job_enqueue/job_list/job_cancel）2026-09-29 加入：75 成员 101 全集 → 78 成员 104 全集；
        lab 自我实验四工具（experiment_list/create/activate/adopt）2026-10-02 加入：78 成员 104 全集 → 82 成员 108 全集；
        ur_resolve 统一资源寻址 2026-10-04 加入（UR 层）：82 成员 108 全集 → 83 成员 109 全集；
        ur_deps 资源引用查询 2026-10-04 加入（UR 层 P2，入 ws_admin）：83 成员 109 全集 → 84 成员 110 全集；
        view_image 看图 2026-10-04 加入（多模态输入，入 device_ops）：84 成员 110 全集 → 85 成员 111 全集；
        watch 三工具（watch_list/create/toggle，Watch 运行时原语 Step 2，入 triggers）：
        85 成员 111 全集 → 88 成员 114 全集；
        world_state 世界状态聚合 2026-10-06 加入（E2，升入核心）：88 成员 114 全集 → 88 成员 115 全集；
        world_rename 世界实体改名 2026-10-06 加入（E3，入 data_spaces）：88 成员 115 全集 → 89 成员 116 全集）"""
        self.assertEqual(116, len(agent.TOOLS))
        self.assertEqual(27, len(agent._CORE_TOOLS))
        self.assertEqual(17, len(agent._TOOL_GROUPS))
        self.assertEqual(89, sum(len(m) for _d, m in agent._TOOL_GROUPS.values()))
        self.assertEqual(
            {"script_author", "triggers", "workflows", "panels", "webapp", "device_ops",
             "services", "notify_ops", "data_spaces", "remote", "sessions", "agent_meta",
             "memory", "ws_admin", "goals", "jobs", "mcp_admin"},
            set(agent._TOOL_GROUPS), "17 组清单钉死（含 mcp_admin/jobs）")
        # 消亡组不得复活
        for gone in ("termux", "shizuku", "vision", "skills", "proactive", "memory_admin", "vdb"):
            self.assertNotIn(gone, agent._TOOL_GROUPS, gone)

    def test_s2b_core_moves(self):
        """S2b 核心重编：goal_list/create_script/query_data 在核心；goal_create/update/archive 迁 goals 组。"""
        core = set(agent._CORE_TOOLS)
        for t in ("goal_list", "create_script", "query_data"):
            self.assertIn(t, core, t)
        self.assertEqual(("goal_create", "goal_update", "goal_archive"),
                         agent._TOOL_GROUPS["goals"][1])
        for t in ("goal_create", "goal_update", "goal_archive"):
            self.assertNotIn(t, core, t)
        self.assertEqual(("update_script", "patch_script", "rollback_script",
                          "ensure_imports", "install_package", "list_packages"),
                         agent._TOOL_GROUPS["script_author"][1])
        self.assertEqual(("list_data_spaces", "data_stats", "world_rename"),
                         agent._TOOL_GROUPS["data_spaces"][1])

    def test_s2b_merged_groups(self):
        """S2b 并组：device_ops=termux+shizuku+vision（引导语义不丢）；memory=memory_admin+vdb；
        agent_meta=skills+proactive；记忆检索技能映射改指 memory。"""
        desc, members = agent._TOOL_GROUPS["device_ops"]
        self.assertEqual(("termux_run", "shizuku_run", "screen_act", "view_image"), members)
        for kw in ("Termux 联动", "工具 → Shizuku", "别假装成功", "视觉操作屏幕", "uid 2000"):
            self.assertIn(kw, desc, "并组后引导路径不得丢：%s" % kw)
        desc_m, members_m = agent._TOOL_GROUPS["memory"]
        self.assertEqual(("memory_forget", "memory_stats", "vdb_list_spaces", "vdb_search",
                          "vdb_scan", "vdb_save", "vdb_forget", "timemachine_search"), members_m)
        self.assertIn("多空间向量库", desc_m)
        self.assertEqual(("create_skill", "submit_proposal", "update_profile", "follow_up",
                          "experiment_list", "experiment_create", "experiment_activate", "experiment_adopt",
                          "ur_resolve"),
                         agent._TOOL_GROUPS["agent_meta"][1])
        self.assertEqual(("memory",), agent._SKILL_GROUPS["记忆检索"])
        self.assertEqual(("webapp", "script_author"), agent._SKILL_GROUPS["WebApp 创作"])
        # mcp_admin 组（2026-09-21）：成员钉死 + 标准流程指引不丢（2026-09-23 起 install 一站式自检）
        desc_a, members_a = agent._TOOL_GROUPS["mcp_admin"]
        self.assertEqual(("mcp_search", "mcp_install", "mcp_test", "mcp_register", "mcp_remove"), members_a)
        for kw in ("mcp_search 找包", "mcp_install", "mcp_test"):
            self.assertIn(kw, desc_a, "组描述标准流程指引不得丢：%s" % kw)

    def test_enable_and_delegate_are_core(self):
        self.assertIn("enable_tools", agent._CORE_TOOLS)
        self.assertIn("delegate", agent._CORE_TOOLS)

    def test_group_cn_alias_roster(self):
        """2026-09-29 评估报告⑤：组中文别名表与 _TOOL_GROUPS 一一对齐（键集合相等）、
        别名不得撞两组（一词二义会让 enable_tools 命中歧义组）。"""
        self.assertEqual(set(agent._TOOL_GROUPS), set(agent._GROUP_CN_ALIAS),
                         "别名表键必须与 17 组一一对应")
        seen = {}
        for g, als in agent._GROUP_CN_ALIAS.items():
            self.assertTrue(als, "每组至少给一个中文别名：%s" % g)
            for a in als:
                self.assertNotIn(a, seen, "别名「%s」撞组：%s vs %s" % (a, seen.get(a), g))
                seen[a] = g
            self.assertEqual(g, agent._GROUP_ALIASES[g], "组名本身必须恒命中自身")
        # mcp 虚拟组不占用静态组名额（漂移守卫 16/75 钉死值不破）
        self.assertNotIn(agent._MCP_GROUP, agent._TOOL_GROUPS)

    def test_request_schemas_core_only_by_default(self):
        names = {t["function"]["name"] for t in agent._request_tool_schemas(set())}
        self.assertEqual(set(agent._CORE_TOOLS), names)
        self.assertIn("run_script", names)
        self.assertIn("create_script", names)   # S2b 升核心
        self.assertIn("query_data", names)      # S2b 升核心
        self.assertNotIn("vdb_search", names)
        self.assertNotIn("termux_run", names)
        self.assertNotIn("goal_create", names)  # S2b 迁出核心

    def test_request_schemas_with_group_and_allowed(self):
        names = {t["function"]["name"] for t in agent._request_tool_schemas({"memory"})}
        self.assertIn("vdb_search", names)
        self.assertIn("memory_forget", names)
        self.assertIn("run_script", names)  # 核心仍在
        # 白名单交集：只留白名单内的
        names2 = {t["function"]["name"] for t in
                  agent._request_tool_schemas({"script_author"}, {"patch_script", "think"})}
        self.assertEqual({"patch_script", "think"}, names2)


class TestG2TieredLoading(unittest.TestCase):
    """G2 运行时行为：默认只发核心集；enable_tools 后下轮带上领域组；技能命中自动展开。"""

    def tearDown(self):
        agent._ENABLED_GROUPS_TLS.groups = set()

    def test_default_sends_core_only(self):
        final, seen, out = _run_with_chat([("好", [], None)])
        names = seen[0]["tool_names"]
        self.assertIn("run_script", names)
        self.assertNotIn("vdb_search", names)
        self.assertNotIn("create_webapp", names)
        # 组索引已注入 system
        sys_text = "\n".join(str(m.get("content")) for m in seen[0]["messages"] if m.get("role") == "system")
        self.assertIn("领域工具组索引", sys_text)
        self.assertIn("webapp", sys_text)

    def test_enable_tools_expands_next_round(self):
        final, seen, out = _run_with_chat([
            _tool_call("enable_tools", {"groups": ["memory"]}),
            ("查完了", [], None),
        ])
        self.assertEqual("查完了", final)
        self.assertNotIn("vdb_search", seen[0]["tool_names"])
        self.assertIn("vdb_search", seen[1]["tool_names"], "enable_tools 后本轮起必须带上")

    def test_enable_tools_bad_group_returns_available(self):
        r = agent._ti_enable_tools({"groups": ["不存在的组"]})
        self.assertFalse(r["ok"])
        # 2026-09-29 评估报告⑤：available 清单同列「组名（中文别名）」，且登记 mcp 虚拟组
        self.assertTrue(any(x.startswith("memory（") for x in r["available"]))
        self.assertTrue(any(x.startswith("device_ops（") for x in r["available"]))
        self.assertTrue(any(x.startswith("mcp（外部工具/MCP") for x in r["available"]))
        self.assertNotIn("vdb", r["available"], "S2b 后 vdb 组已并入 memory")
        r2 = agent._ti_enable_tools({"groups": []})
        self.assertFalse(r2["ok"])

    def test_skill_hit_auto_expands_mapped_groups(self):
        # 任务文本命中内置技能「WebApp 创作」（触发词「做个应用」）→ webapp+script_author 组自动展开
        final, seen, out = _skill_run("帮我做个应用")
        self.assertIn("create_webapp", seen[0]["tool_names"])
        self.assertIn("create_script", seen[0]["tool_names"])

    def test_user_skill_without_mapping_falls_back_to_core_only(self):
        """S1b 根修：无白名单/无组映射的用户技能命中后，兜底从全 18 组展开改为 core-only
        （每日定时技能不再每轮烧全量 schema），且技能注入带 enable_tools 指引。
        显式非推理族模型：S3 起缺省 mimo 端点（推理族）会从 schema 摘除 think，
        本用例断的是分级加载契约（core-only 精确集），需后端中立。"""
        skills = [{"name": "每日晨报", "triggerPhrase": "晨报", "promptTemplate": "汇总今日日程"}]
        final, seen, out = _run_with_chat([("好", [], None)], skills=skills, task="给我一份晨报",
                                          openai_model="gpt-4o")
        names = seen[0]["tool_names"]
        self.assertEqual(set(agent._CORE_TOOLS), set(names),
                         "无映射技能命中后只发核心工具（不再全组展开）")
        self.assertNotIn("vdb_search", names)
        self.assertNotIn("create_webapp", names)
        sys_text = "\n".join(str(m.get("content")) for m in seen[0]["messages"] if m.get("role") == "system")
        self.assertIn("命中技能「每日晨报」", sys_text)
        self.assertIn("enable_tools", sys_text, "core-only 兜底必须给模型自行展开的指引")

    def test_whitelist_covers_its_groups(self):
        final, seen, out = _run_with_chat([("好", [], None)], allowed_tools={"patch_script"})
        names = seen[0]["tool_names"]
        self.assertIn("patch_script", names, "白名单工具所在组必须自动展开（技能可用面不回归）")
        self.assertIn("api_lookup", names)
        self.assertNotIn("run_script", names, "白名单外的核心工具也不应出现")


# 外部 MCP 工具桩：两个服务各一个工具（mcp__fs__read / mcp__db__query）
_EXT_TOOL_FS = {"type": "function", "function": {"name": "mcp__fs__read", "description": "读文件",
                                                 "parameters": {"type": "object", "properties": {}}}}
_EXT_TOOL_DB = {"type": "function", "function": {"name": "mcp__db__query", "description": "查库",
                                                 "parameters": {"type": "object", "properties": {}}}}


def _run_with_ext(scripted, task="测试任务", **run_kwargs):
    """带外部 MCP 工具面的 run：mcpc.agent_tools 桩返回 fs+db 两服务工具表。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append({"tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])]})
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools",
                              return_value=([dict(_EXT_TOOL_FS), dict(_EXT_TOOL_DB)], {"mcp__fs__read": None})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run(task, **run_kwargs)
    return final, seen, buf.getvalue()


class TestTier2ToolFace(unittest.TestCase):
    """2026-09-29 评估报告第二梯队⑤：MCP 工具纳入分级加载 / enable_tools 支持 disable / 组中文别名。"""

    def tearDown(self):
        agent._ENABLED_GROUPS_TLS.groups = set()
        agent._ENABLED_MCP_TLS.svcs = set()

    def test_mcp_tools_not_in_schema_by_default(self):
        final, seen, out = _run_with_ext([("好", [], None)])
        self.assertNotIn("mcp__fs__read", seen[0]["tool_names"],
                         "外部 MCP 工具默认不进 schema（与内置分级加载同规则）")
        self.assertNotIn("mcp__db__query", seen[0]["tool_names"])

    def test_enable_mcp_group_expands_all(self):
        final, seen, out = _run_with_ext([
            _tool_call("enable_tools", {"groups": ["mcp"]}),
            ("好", [], None),
        ])
        self.assertNotIn("mcp__fs__read", seen[0]["tool_names"])
        self.assertIn("mcp__fs__read", seen[1]["tool_names"], "enable_tools(mcp) 后本轮起带上全部外部工具")
        self.assertIn("mcp__db__query", seen[1]["tool_names"])

    def test_enable_mcp_single_service(self):
        final, seen, out = _run_with_ext([
            _tool_call("enable_tools", {"groups": ["mcp:fs"]}),
            ("好", [], None),
        ])
        self.assertIn("mcp__fs__read", seen[1]["tool_names"])
        self.assertNotIn("mcp__db__query", seen[1]["tool_names"], "mcp:<服务名> 只展开该服务")

    def test_disable_shrinks_schema(self):
        """disable 关闭已展开组：线程本地 enabled 集合能减，长任务后段 schema 随之瘦身。"""
        final, seen, out = _run_with_ext([
            _tool_call("enable_tools", {"groups": ["memory", "mcp"]}),
            _tool_call("enable_tools", {"disable": ["memory", "mcp"]}),
            ("好", [], None),
        ])
        self.assertIn("vdb_search", seen[1]["tool_names"])
        self.assertIn("mcp__fs__read", seen[1]["tool_names"])
        self.assertNotIn("vdb_search", seen[2]["tool_names"], "disable 后下轮 schema 移除该组")
        self.assertNotIn("mcp__fs__read", seen[2]["tool_names"], "disable mcp 后外部工具一并移除")

    def test_disable_only_call_ok(self):
        r = agent._ti_enable_tools({"disable": ["记忆"]})
        self.assertTrue(r["ok"], "只传 disable 合法（groups 可缺省）")
        r2 = agent._ti_enable_tools({"groups": [], "disable": []})
        self.assertFalse(r2["ok"], "groups/disable 全空仍拒绝")

    def test_cn_alias_expands_group(self):
        final, seen, out = _run_with_ext([
            _tool_call("enable_tools", {"groups": ["记忆"]}),   # 中文别名命中 memory 组
            ("好", [], None),
        ])
        self.assertIn("vdb_search", seen[1]["tool_names"], "中文别名「记忆」必须命中 memory 组")

    def test_mcp_test_success_auto_expands_service(self):
        """mcp_test 验证通过 → 就地展开该服务（「verified 即本任务可用」契约在分级加载下保持成立）。"""
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append({"tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])]})
            item = scripted[len(seen) - 1]
            if isinstance(item, Exception):
                raise item
            return item

        scripted = [
            _tool_call("mcp_test", {"name": "fs"}),
            ("好", [], None),
        ]
        with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools",
                                  return_value=([dict(_EXT_TOOL_FS), dict(_EXT_TOOL_DB)], {})), \
                mock.patch.object(agent.mcpc_admin, "test", return_value={"ok": True}), \
                mock.patch.object(agent.time, "sleep"):
            mdb.return_value.recall.return_value = []
            buf = io.StringIO()
            with redirect_stdout(buf):
                agent.run("测试任务")
        self.assertNotIn("mcp__fs__read", seen[0]["tool_names"])
        self.assertIn("mcp__fs__read", seen[1]["tool_names"], "mcp_test 通过后下轮自动带上该服务工具")
        self.assertNotIn("mcp__db__query", seen[1]["tool_names"], "只展开验证过的服务")


def _skill_run(task):
    """带内置技能表的 run（技能命中路径）。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append({"tool_names": [t["function"]["name"] for t in (kw.get("tools") or [])]})
        return ("好", [], None)

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills",
                              return_value=[dict(s) for s in agent._BUILTIN_SKILLS]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run(task)
    return final, seen, buf.getvalue()


class TestG4BudgetCompression(unittest.TestCase):
    """G4：预算估算/两档压缩/system 与 plan 不压/摘要保关键字段/run 触发接线。"""

    def test_estimate_tokens(self):
        msgs = [{"role": "user", "content": "x" * 100}, {"role": "tool", "content": "y" * 50}]
        self.assertEqual(120, agent._estimate_tokens(msgs))
        self.assertEqual(0, agent._estimate_tokens([]))

    def test_budget_resolve(self):
        self.assertEqual(60000, agent._context_budget())
        self.assertEqual(1234, agent._context_budget(1234))
        with mock.patch("pyext.store.get", return_value=45000):
            self.assertEqual(45000, agent._context_budget())

    def _sample_messages(self):
        msgs = [
            {"role": "system", "content": "系统提示 " + "长" * 500},
            {"role": "system", "content": agent._PLAN_MARKER + "\n[ ] 1. 步骤 " + "长" * 300},
            {"role": "assistant", "content": "这是一段很长的思考 " + "字" * 300,
             "tool_calls": [{"id": "t1", "type": "function",
                             "function": {"name": "run_script", "arguments": "{}"}}]},
            {"role": "tool", "tool_call_id": "t1",
             "content": json.dumps({"ok": True, "output": "关键输出-" + "数据" * 300}, ensure_ascii=False)},
        ]
        # 凑满保留区外的旧条目 + 12 条保留区
        msgs += [{"role": "user", "content": "近 %d" % i} for i in range(12)]
        return msgs

    def test_two_tier_compression(self):
        msgs = self._sample_messages()
        agent._compress_context(msgs, keep_last=12)
        # system 与 plan 永不压
        self.assertEqual("系统提示 " + "长" * 500, msgs[0]["content"])
        self.assertTrue(msgs[1]["content"].startswith(agent._PLAN_MARKER))
        self.assertIn("长" * 100, msgs[1]["content"])
        # 旧 assistant 正文 → 首 100 字符+标记
        self.assertTrue(msgs[2]["content"].endswith("（早期内容已压缩）"))
        self.assertLessEqual(len(msgs[2]["content"]), 120)
        # 旧 tool 结果 → _brief_result 一行摘要，保关键字段
        self.assertIn("关键输出", msgs[3]["content"])
        self.assertTrue(msgs[3]["content"].endswith("（早期结果已压缩）"))
        self.assertTrue(msgs[3]["content"].startswith("✓"))
        self.assertLess(len(msgs[3]["content"]), 200)
        # 保留区不动
        self.assertEqual("近 0", msgs[4]["content"])
        # 幂等：重压不变
        snapshot = [m.get("content") for m in msgs]
        agent._compress_context(msgs, keep_last=12)
        self.assertEqual(snapshot, [m.get("content") for m in msgs])

    def test_brief_fallback_on_bad_json(self):
        msgs = [{"role": "tool", "tool_call_id": "x", "content": "坏JSON " + "长" * 300}]
        msgs += [{"role": "user", "content": "u"} for _ in range(12)]
        agent._compress_context(msgs, keep_last=12)
        self.assertTrue(msgs[0]["content"].endswith("（早期结果已压缩）"))
        self.assertLessEqual(len(msgs[0]["content"]), 240)

    def test_compress_list_result_keeps_entity_ids(self):
        """P0-2：list_scripts 大结果压缩成「名称:id」紧凑表——实体 id 不丢，可跟进 get/run/toggle。"""
        big = {"ok": True,
               "scripts": [{"id": i, "name": "脚本%d" % i, "description": "描" * 40,
                            "folder": "工具", "runCount": i} for i in range(20)]}
        raw = json.dumps(big, ensure_ascii=False)
        msgs = [
            {"role": "assistant", "content": "查一下脚本库",
             "tool_calls": [{"id": "t1", "type": "function",
                             "function": {"name": "list_scripts", "arguments": "{}"}}]},
            {"role": "tool", "tool_call_id": "t1", "content": raw},
        ]
        msgs += [{"role": "user", "content": "近 %d" % i} for i in range(12)]
        agent._compress_context(msgs, keep_last=12)
        self.assertIn("脚本0:0", msgs[1]["content"], "压缩后实体名称:id 必须保住")
        self.assertTrue(msgs[1]["content"].endswith("（早期结果已压缩）"))
        self.assertLess(len(msgs[1]["content"]), len(raw), "压缩只缩不胀")
        self.assertLess(len(msgs[1]["content"]), 700, "紧凑表总长受限")

    def test_compress_small_list_stays_short(self):
        """P0-2 守卫：小列表压缩后同样简短（紧凑表或截 200 孰短用孰，绝不把短结果撑长）。"""
        small = {"ok": True, "scripts": [{"id": 1, "name": "短", "description": "描" * 300}]}
        raw = json.dumps(small, ensure_ascii=False)
        msgs = [
            {"role": "assistant", "content": "查",
             "tool_calls": [{"id": "t1", "type": "function",
                             "function": {"name": "list_scripts", "arguments": "{}"}}]},
            {"role": "tool", "tool_call_id": "t1", "content": raw},
        ]
        msgs += [{"role": "user", "content": "u"} for _ in range(12)]
        agent._compress_context(msgs, keep_last=12)
        self.assertLessEqual(len(msgs[1]["content"]), 240)
        self.assertIn("短:1", msgs[1]["content"])

    def test_run_triggers_compress_only_over_budget(self):
        with mock.patch.object(agent, "_compress_context") as cc:
            _run_with_chat([("好", [], None)], context_budget_chars=1)
            self.assertTrue(cc.called, "超预算必须触发压缩")
        with mock.patch.object(agent, "_compress_context") as cc2:
            _run_with_chat([("好", [], None)])
            self.assertFalse(cc2.called, "默认预算下小上下文不得触发")


class TestG3Delegate(unittest.TestCase):
    """G3：只读底座白名单/rounds 上限/截断落盘/底座禁嵌套（嵌套按层级放行见 test_agent_delegate）/事件来源标记。"""

    def test_whitelist_is_readonly(self):
        self.assertFalse(set(agent._DELEGATE_TOOLS) & set(agent._JOURNAL_TOOLS),
                         "白名单不得含写类工具")
        self.assertFalse(set(agent._DELEGATE_TOOLS) & set(agent._DANGER_LEVEL),
                         "白名单不得含危险确认工具")
        self.assertNotIn("delegate", agent._DELEGATE_TOOLS,
                         "底座不含 delegate（嵌套由 _delegate_allowed 按层级动态放行）")
        self.assertNotIn("enable_tools", agent._DELEGATE_TOOLS)

    def test_delegate_runs_subagent_in_thread(self):
        captured = {}

        def fake_run(task, **kw):
            captured.update(kw)
            captured["task"] = task
            return "结论" * 5000  # 10000 字符，超 2500 截断并落盘

        with mock.patch.object(agent, "run", side_effect=fake_run), \
                mock.patch.object(agent, "_write_delegate_report",
                                  return_value="shared/delegate/report-x.md") as wr:
            r = agent._ti_delegate({"task": "盘点脚本库", "max_rounds": 99})
        self.assertTrue(r["ok"], r)
        self.assertEqual(agent._DELEGATE_ANSWER_CHARS, len(r["answer"]))
        self.assertTrue(r["truncated"])
        self.assertEqual("shared/delegate/report-x.md", r["full_report"])
        self.assertIn("ws_read", r["note"])
        self.assertEqual("盘点脚本库", captured["task"])
        # 第 1 层（主 agent 发起）：只读底座 + delegate（可再委派一层）
        self.assertEqual(set(agent._DELEGATE_TOOLS) | {"delegate"}, set(captured["allowed_tools"]))
        self.assertEqual(8, captured["max_rounds"], "第 1 层 max_rounds 必须钳到 8")
        self.assertIsNone(captured.get("history"))

    def test_delegate_default_rounds_and_short_answer(self):
        with mock.patch.object(agent, "run", return_value="短结论"):
            r = agent._ti_delegate({"task": "看一眼"})
        self.assertTrue(r["ok"])
        self.assertEqual("短结论", r["answer"])
        self.assertFalse(r["truncated"])

    def test_delegate_error_path(self):
        with mock.patch.object(agent, "run", side_effect=RuntimeError("炸")):
            r = agent._ti_delegate({"task": "x"})
        self.assertFalse(r["ok"])
        self.assertIn("炸", r["error"])
        r2 = agent._ti_delegate({"task": "  "})
        self.assertFalse(r2["ok"])

    def test_nested_delegate_blocked_by_whitelist(self):
        r = agent._exec_tool("delegate", json.dumps({"task": "x"}),
                             allowed=set(agent._DELEGATE_TOOLS))
        self.assertFalse(r["ok"])
        self.assertIn("当前技能不允许", r["error"])
        self.assertFalse(r["recoverable"])

    def test_emit_ui_marks_delegate_events(self):
        agent._DELEGATE_TLS.active = True
        try:
            buf = io.StringIO()
            with redirect_stdout(buf):
                agent._emit_ui("step", kind="thought", text="子代理在想")
            ev = json.loads(buf.getvalue().strip()[len("__PA__"):])
            self.assertTrue(ev.get("delegate"))
        finally:
            del agent._DELEGATE_TLS.active
        buf2 = io.StringIO()
        with redirect_stdout(buf2):
            agent._emit_ui("step", kind="thought", text="主 agent 在想")
        ev2 = json.loads(buf2.getvalue().strip()[len("__PA__"):])
        self.assertNotIn("delegate", ev2)


class TestS2bToolSurface(unittest.TestCase):
    """S2b 项 3：双写口收窄——描述钉死本机/对端/旧形态/截尾方向；vdb_save space 必填。"""

    def _desc(self, name):
        t = next(t for t in agent.TOOLS if t["function"]["name"] == name)["function"]
        return t["description"], t.get("parameters") or {}

    def test_device_status_pins_local(self):
        desc, _p = self._desc("device_status")
        self.assertIn("本机", desc)
        self.assertIn("check_device", desc, "必须与 remote 组 check_device 划清")

    def test_create_webapp_marks_legacy_form(self):
        desc, _p = self._desc("create_webapp")
        self.assertIn("旧单文件形态", desc)
        self.assertIn("scaffold_webapp", desc)

    def test_read_webapp_file_tail_direction_documented(self):
        desc, params = self._desc("read_webapp_file")
        self.assertIn("尾部", desc, "截尾方向与 ws_read 顺序分页不同，必须写进描述")
        self.assertIn("超出取尾部", json.dumps(params, ensure_ascii=False))

    def test_download_file_marks_remote(self):
        desc, _p = self._desc("download_file")
        self.assertTrue(desc.startswith("从对端设备"), desc)

    def test_vdb_save_space_required(self):
        """S2b：space 缺省 agent 改为必填——缺省静默写私有空间是双写口，必填让落点显式。
        破坏性小于改缺省 shared:notes（会把反思等存量无头写入静默挪进共享库污染数据）。"""
        desc, params = self._desc("vdb_save")
        self.assertIn("必填", desc)
        self.assertIn("memory_save", desc)
        self.assertEqual(["content", "space"], params.get("required"))
        import pyassist
        fake = types.ModuleType("pyassist.vdb")
        fake.available = lambda: True
        fake.calls = []
        fake.remember = lambda content, kind="knowledge", meta=None, space=None, **kw: \
            fake.calls.append({"content": content, "space": space, "meta": meta}) or {"ok": True, "pk": "x"}
        old = getattr(pyassist, "vdb", None)
        pyassist.vdb = fake
        try:
            r = agent._ti_vdb_save({"content": "不写 space"})
            self.assertFalse(r["ok"])
            self.assertIn("space", r["error"])
            self.assertEqual([], fake.calls, "缺 space 不得触底层写入")
            r2 = agent._ti_vdb_save({"content": "显式空间", "space": "agent"})
            self.assertTrue(r2["ok"], r2)
            self.assertEqual("agent", fake.calls[0]["space"])
            self.assertEqual("agent", fake.calls[0]["meta"]["source"], "来源标记不回归")
        finally:
            if old is not None:
                pyassist.vdb = old
            else:
                del pyassist.vdb


if __name__ == "__main__":
    unittest.main()
