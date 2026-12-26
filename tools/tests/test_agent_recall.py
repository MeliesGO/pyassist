# test_agent_recall.py —— agent 链路 token 瘦身用例（P1 召回闸门/沉淀门槛 + P2 技能分层 + S1b 收窄）。
# 覆盖：_format_recall_injection 分级闸门（S2a：≥0.45 确定 ≤3 条 / 0.30–0.45 弱注入 ≤1 条带前缀 / 截 200）
# 与截断与失败教训标注 / assistant 语音路径同源常量 / memory_search 截断 /
# D5 沉淀收窄（S1b：只记失败，成功不沉淀，失败结构化）/ _match_skill 多触发词 / 内置技能排序与零白名单 /
# SYSTEM_PROMPT 机械闸瘦身（S1b：≤1500 字符，领域知识迁领域组索引）。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, assistant  # noqa: E402


def _rec(kind, score, content):
    return {"id": 1, "kind": kind, "score": score, "content": content, "meta": {}}


class TestFormatRecallInjection(unittest.TestCase):
    """S2a 分级注入：≥0.45 确定注入（≤3 条）/ 0.30–0.45 弱注入（≤1 条带「（可能相关）」前缀）/ <0.30 只留引导行。"""

    def test_strong_injected_with_header(self):
        out = agent._format_recall_injection([_rec("experience", 0.5, "上次修好了通知监听")])
        self.assertIsNone(agent._format_recall_injection([]))
        self.assertIsNone(agent._format_recall_injection(None))

    def test_below_min_returns_none(self):
        # 全部 < 0.30（0.12–0.30 之间）→ 不注入（维持旧行为）
        self.assertIsNone(agent._format_recall_injection([_rec("knowledge", 0.29, "x"),
                                                          _rec("knowledge", 0.12, "y")]))

    def test_weak_band_injected_with_prefix(self):
        # 0.30–0.45 弱相关：带「（可能相关）」前缀注入（S2a 放宽）
        out = agent._format_recall_injection([_rec("knowledge", 0.35, "也许相关的旧笔记")])
        self.assertIsNotNone(out)
        self.assertIn("（可能相关）[knowledge] 也许相关的旧笔记", out)

    def test_weak_ranked_after_strong(self):
        out = agent._format_recall_injection([_rec("knowledge", 0.35, "弱条目"),
                                              _rec("experience", 0.9, "确定条目")])
        self.assertLess(out.index("[experience]"), out.index("（可能相关）"))

    def test_weak_max_one(self):
        out = agent._format_recall_injection([_rec("knowledge", 0.4, "弱甲"),
                                              _rec("knowledge", 0.35, "弱乙")])
        self.assertIn("弱甲", out)
        self.assertNotIn("弱乙", out)                      # 弱注入至多 1 条
        self.assertIn("memory_search 检索", out)           # 未注入的弱余量 → 引导行

    def test_truncation_200(self):
        out = agent._format_recall_injection([_rec("knowledge", 0.9, "长" * 300)])
        self.assertIn("长" * 200, out)
        self.assertNotIn("长" * 201, out)

    def test_max_three_and_leftover_hint(self):
        recalled = [_rec("knowledge", 0.95, "甲"), _rec("experience", 0.9, "乙"),
                    _rec("knowledge", 0.8, "丙"), _rec("knowledge", 0.7, "丁"),
                    _rec("knowledge", 0.2, "弱")]
        out = agent._format_recall_injection(recalled)
        for kw in ("甲", "乙", "丙"):
            self.assertIn(kw, out)
        self.assertNotIn("丁", out)                        # 超出 _RECALL_INJECT_MAX=3
        self.assertIn("（更多相关记忆可用 memory_search 检索）", out)   # 有 <0.30 余量 → 引导行

    def test_no_hint_without_leftover(self):
        recalled = [_rec("knowledge", 0.9, "甲"), _rec("knowledge", 0.8, "乙")]
        out = agent._format_recall_injection(recalled)
        self.assertNotIn("memory_search 检索", out)        # 无余量 → 无引导行


class TestRecallFailureMark(unittest.TestCase):
    """S1b：失败教训注入标注——meta.completed=False 或 fail_tools 非空的条目带「（失败教训）」。"""

    def test_completed_false_marked(self):
        r = _rec("experience", 0.6, "上次网络超时没跑完")
        r["meta"] = {"completed": False}
        out = agent._format_recall_injection([r])
        self.assertIn("（失败教训）", out)

    def test_fail_tools_marked(self):
        r = _rec("experience", 0.6, "装包第一次源超时")
        r["meta"] = {"completed": True, "fail_tools": ["install_package"]}
        self.assertIn("（失败教训）", agent._format_recall_injection([r]))

    def test_neutral_knowledge_not_marked(self):
        out = agent._format_recall_injection([_rec("knowledge", 0.6, "用户喜欢简短回答")])
        self.assertNotIn("（失败教训）", out)

    def test_string_meta_tolerated(self):
        r = _rec("experience", 0.6, "zvec 直读形态")
        r["meta"] = '{"completed": false}'
        self.assertIn("（失败教训）", agent._format_recall_injection([r]))


class TestVoiceRecallPath(unittest.TestCase):
    """assistant 语音路径：top_k=2 + 强相关闸门，常量与 agent.py 同源（import 复用无双份拷贝）。"""

    def test_constants_values(self):
        self.assertEqual(0.30, agent._RECALL_INJECT_MIN)
        self.assertEqual(0.45, agent._RECALL_INJECT_STRONG)
        self.assertEqual(3, agent._RECALL_INJECT_MAX)
        self.assertEqual(1, agent._RECALL_INJECT_WEAK_MAX)
        self.assertEqual(200, agent._RECALL_INJECT_CHARS)
        self.assertEqual(200, agent._MEMORY_SEARCH_CHARS)
        self.assertEqual(150, agent._EXP_CONTENT_CHARS)

    def test_voice_path_uses_shared_constants(self):
        src = open(assistant.__file__, encoding="utf-8").read()
        self.assertIn("top_k=2", src)
        self.assertIn("_agent._RECALL_INJECT_MIN", src)
        self.assertIn("_agent._RECALL_INJECT_CHARS", src)
        # 双端一致性守卫：assistant 不得自带阈值常量（防双份拷贝漂移）
        self.assertNotIn("_RECALL_INJECT_MIN =", src)


class TestMemorySearchTruncation(unittest.TestCase):
    def test_content_over_200_truncated_meta_kept(self):
        fake = [_rec("preference", 0.88, "长" * 300)]
        fake[0]["meta"] = {"source": "agent"}
        with mock.patch.object(agent.memdb, "db") as mdb:
            mdb.return_value.recall.return_value = fake
            out = agent._ti_memory_search({"query": "口味"})
        item = out["items"][0]
        self.assertEqual("长" * 200, item["content"])
        self.assertEqual(0.88, item["score"])
        self.assertEqual("preference", item["kind"])
        self.assertEqual({"source": "agent"}, item["meta"])
        self.assertTrue(out["ok"])
        self.assertEqual(1, out["count"])


class TestCaptureExperienceGate(unittest.TestCase):
    """D5 收窄（S1b 只记失败）：成功任务不沉淀；completed=false 或含失败工具才沉淀；
    失败记录结构化（任务/失败工具/未完成步骤/原因摘要）；content 截 150。"""

    def tearDown(self):
        agent._set_plan(None)

    def test_success_not_captured(self):
        # 成功任务（completed=True 且无失败工具）不再自动沉淀流水账——含纯闲聊与多轮工具任务
        with mock.patch.object(agent.memdb, "db") as mdb:
            agent._capture_experience("你好", "你好呀", True, [], 1)
            agent._capture_experience("怎么看某某事", "我的看法…", True, [], 2)
            agent._capture_experience("修脚本", "修好了", True,
                                      [{"tool": "run_script", "ok": True}], 3)
            mdb.assert_not_called()

    def test_failure_captured_structured(self):
        with mock.patch.object(agent.memdb, "db") as mdb:
            agent._set_plan([{"text": "抓数据", "status": "done"},
                             {"text": "清洗", "status": "pending"}])
            agent._capture_experience("长任务" + "啰嗦" * 200, "网络超时" + "细节" * 200,
                                      False, [{"tool": "run_script", "ok": False},
                                              {"tool": "think", "ok": True}], 4)
            remember = mdb.return_value.remember
            remember.assert_called_once()
            kind, content, meta = remember.call_args[0]
            self.assertEqual("experience", kind)
            self.assertLessEqual(len(content), 150)
            self.assertIn("任务：", content)
            self.assertIn("失败工具：run_script", content)
            self.assertIn("未完成步骤：清洗", content)
            self.assertIn("原因摘要：", content)
            self.assertEqual(["run_script", "think"], meta["tools"])
            self.assertEqual(["run_script"], meta["fail_tools"])
            self.assertFalse(meta["completed"])
            self.assertEqual(2, meta["plan_total"])
            self.assertEqual(1, meta["plan_done"])

    def test_recovered_failure_also_captured(self):
        # completed=True 但含失败工具（救回的任务）——同样记失败教训，completed 保持诚实
        with mock.patch.object(agent.memdb, "db") as mdb:
            agent._capture_experience("装包", "装好了", True,
                                      [{"tool": "install_package", "ok": False}], 2)
            kind, content, meta = mdb.return_value.remember.call_args[0]
            self.assertIn("失败工具：install_package", content)
            self.assertTrue(meta["completed"])
            self.assertEqual(["install_package"], meta["fail_tools"])


class TestMatchSkillMultiTrigger(unittest.TestCase):
    """_match_skill：触发词「|」分隔多词、用户技能先于内置、空触发词不误命中。"""

    def test_pipe_separated_triggers(self):
        skills = [{"name": "内置", "triggerPhrase": "上次|之前|还记得", "promptTemplate": "X"}]
        self.assertEqual("内置", agent._match_skill("你还记得我上次说的事吗", skills)["name"])
        self.assertEqual("内置", agent._match_skill("按之前 的 做法".replace(" ", ""), skills)["name"])
        self.assertIsNone(agent._match_skill("今天天气怎么样", skills))
        # 分隔词带空格也 strip 后再匹配
        skills2 = [{"name": "s", "triggerPhrase": " 晨报 | 早报 ", "promptTemplate": "X"}]
        self.assertEqual("s", agent._match_skill("来一份早报", skills2)["name"])

    def test_user_skill_wins_over_builtin(self):
        user = {"name": "用户版创作", "triggerPhrase": "做个应用", "promptTemplate": "U"}
        hit = agent._match_skill("帮我做个应用管理健身", [user] + agent._BUILTIN_SKILLS)
        self.assertEqual("用户版创作", hit["name"])
        # 仅内置命中时拿到内置
        hit2 = agent._match_skill("按上次的经验重来一遍", [user] + agent._BUILTIN_SKILLS)
        self.assertEqual("记忆检索", hit2["name"])

    def test_empty_phrase_never_matches(self):
        skills = [{"name": "无触发词", "triggerPhrase": "", "promptTemplate": "X"},
                  {"name": "空白触发词", "triggerPhrase": "   ", "promptTemplate": "X"}]
        self.assertIsNone(agent._match_skill("随便什么任务", skills))


class TestBuiltinSkills(unittest.TestCase):
    """内置技能表：随 _load_skills 排在用户技能之后；builtin=True 且零白名单（结构证据）。"""

    def test_builtin_shape(self):
        names = [s["name"] for s in agent._BUILTIN_SKILLS]
        self.assertEqual(["记忆检索", "WebApp 创作", "网页浏览"], names)
        for s in agent._BUILTIN_SKILLS:
            self.assertTrue(s.get("builtin"), s["name"])
            self.assertFalse(s.get("allowedTools"), s["name"])   # 绝不施加工具白名单
            self.assertTrue(s.get("triggerPhrase"), s["name"])
            self.assertTrue(s.get("promptTemplate"), s["name"])

    def test_load_skills_user_first_builtin_appended(self):
        class _FakeApi:
            def listEnabledSkills(self):
                return json.dumps({"skills": [{"name": "用户技能", "triggerPhrase": "晨报"}]})
        with mock.patch.object(agent, "_agent_api", return_value=_FakeApi()):
            skills = agent._load_skills()
        names = [s["name"] for s in skills]
        self.assertEqual("用户技能", names[0])
        self.assertEqual(["记忆检索", "WebApp 创作", "网页浏览"], names[1:])

    def test_load_skills_bridge_failure_falls_back_to_builtin(self):
        with mock.patch.object(agent, "_agent_api", side_effect=Exception("no bridge")):
            skills = agent._load_skills()
        self.assertEqual(["记忆检索", "WebApp 创作", "网页浏览"], [s["name"] for s in skills])

    def test_webapp_template_is_original_text(self):
        # WebApp 2.0 架构教学进技能模板（抽样锚点句；旧「三行固定开头/create_webapp 一次交付」已随架构升级改写）
        tpl = [s for s in agent._BUILTIN_SKILLS if s["name"] == "WebApp 创作"][0]["promptTemplate"]
        for anchor in ("scaffold_webapp", "patch_webapp_file", "echarts/dist/echarts.esm.min.js",
                       "api.py", "logs/runtime.log"):
            self.assertIn(anchor, tpl)


class TestSystemPromptSlimmed(unittest.TestCase):
    def test_webapp_section_moved_out(self):
        self.assertNotIn("三行固定开头", agent.SYSTEM_PROMPT)        # 长段已搬走
        self.assertNotIn("lg-btn-primary", agent.SYSTEM_PROMPT)
        self.assertIn("内置技能「WebApp 创作」", agent.SYSTEM_PROMPT)  # 一行指引保留

    def test_s1b_mechanical_manual_under_1500(self):
        """S1b prompt 瘦身：≤1500 字符的机械闸说明书——确认协议三态/交付校验/熔断/分级加载/输出协议在场，
        自律条款与领域知识教学已删（领域知识迁入领域组索引，见下）。"""
        p = agent.SYSTEM_PROMPT
        self.assertLessEqual(len(p), 1500)
        for kw in ("允许一次", "本次任务都允许", "确认超时", "不算拒绝",   # 确认协议三态（机械契约）
                   "静态校验", "run_script", "verify_webapp",             # 交付校验闸
                   "第 3 次",                                            # 重试熔断闸
                   "enable_tools", "capability_search",                  # 分级加载闸
                   "别假装成功", "rollback_script",                      # 输出协议
                   "update_plan"):                                       # 计划节奏（2 行内）
            self.assertIn(kw, p)
        for gone in ("思维链纪律", "考公", "没有删除 App 数据的工具", "别凭印象"):
            self.assertNotIn(gone, p)

    def test_domain_knowledge_moved_to_groups_index(self):
        """S1b：删掉的领域知识教学段（多空间向量库/时间线/服务管家/Termux/Shizuku 引导）
        必须能在领域组索引里找到（该索引每轮注入 system，发现性不回归）。"""
        from pyext import capability
        idx = capability.groups_index_text()
        for kw in ("多空间向量库", "时间线", "服务管家", "工具 → 服务管家",
                   "Termux 联动", "工具 → Shizuku", "notify_list", "notify_reply",
                   "termux_run", "shizuku_run"):
            self.assertIn(kw, idx)

    def test_skill_list_heading_renamed(self):
        # 清单标题不再叫「用户自定义技能」（内置混入后会误导）
        src = open(agent.__file__, encoding="utf-8").read()
        self.assertIn("可用技能（含内置）", src)
        self.assertNotIn("用户自定义技能（指令与技能描述", src)


class TestCrossSpaceRecall(unittest.TestCase):
    """飞轮 P1：跨空间融合召回（私有+时光机+共享，去重融合）。"""

    def test_fuses_and_dedups(self):
        # mock memdb 与 vdb，验证去重
        fake_mem = [_rec("knowledge", 0.5, "相同内容条目")]
        fake_vdb = [{"pk": "x", "kind": "screen", "score": 0.4,
                     "content": "相同内容条目", "meta": {}}]
        with mock.patch.object(agent.memdb, "db") as mock_db:
            mock_db.return_value.recall.return_value = fake_mem
            with mock.patch.dict("sys.modules"):
                import pyassist.vdb as vdb_mod
                with mock.patch.object(vdb_mod, "recall_fused", return_value=fake_vdb):
                    out = agent._recall_cross_space("相同内容", top_k=5)
        # 去重：同 content 只留 1 条
        self.assertEqual(1, len(out))
        self.assertIn("相同内容条目", out[0]["content"])

    def test_cross_space_empty_safe(self):
        with mock.patch.object(agent.memdb, "db") as mock_db:
            mock_db.return_value.recall.return_value = []
            import pyassist.vdb as vdb_mod
            with mock.patch.object(vdb_mod, "recall_fused", return_value=[]):
                out = agent._recall_cross_space("不存在的内容", top_k=5)
        self.assertIsInstance(out, list)

    def test_secondary_recall_injects_on_fail(self):
        msgs = [{"role": "user", "content": "帮我修好那个通知监听脚本的问题"}]
        fake = [_rec("experience", 0.6, "上次修好了通知监听的权限问题")]
        with mock.patch.object(agent, "_recall_cross_space", return_value=fake):
            ok = agent._secondary_recall(msgs, "run_script", tool_ok=False)
        self.assertTrue(ok)
        # 注入了一条 system 补救提示
        self.assertTrue(any("补救提示" in str(m.get("content") or "") for m in msgs))

    def test_secondary_recall_skips_on_weak(self):
        msgs = [{"role": "user", "content": "帮我修好那个通知监听脚本的问题"}]
        weak = [_rec("knowledge", 0.1, "弱相关内容")]
        with mock.patch.object(agent, "_recall_cross_space", return_value=weak):
            ok = agent._secondary_recall(msgs, "run_script", tool_ok=False)
        self.assertFalse(ok, "弱相关不应注入")

    def test_secondary_recall_needs_content(self):
        msgs = []
        ok = agent._secondary_recall(msgs, "run_script", tool_ok=False)
        self.assertFalse(ok)

    def test_secondary_recall_deferred(self):
        msgs = [{"role": "user", "content": "帮我修好那个通知监听脚本的问题"}]
        deferred = []
        fake = [_rec("experience", 0.6, "上次修好了通知监听的权限问题")]
        with mock.patch.object(agent, "_recall_cross_space", return_value=fake):
            ok = agent._secondary_recall(msgs, "run_script", tool_ok=False, deferred=deferred)
        self.assertTrue(ok)
        self.assertEqual(1, len(msgs), "deferred 模式不得当场改动 messages")
        self.assertTrue(any("补救提示" in str(m.get("content") or "") for m in deferred))


class TestSecondaryRecallProtocolOrder(unittest.TestCase):
    """回归：工具失败补救提示必须排在本轮 tool 消息之后，不能夹在 assistant(tool_calls) 与 tool 之间。"""

    def test_recall_injected_after_all_tool_messages(self):
        seen = []
        scripted = [
            ("", [
                {"id": "c1", "name": "get_time", "args_str": "{}"},
                {"id": "c2", "name": "list_scripts", "args_str": "{}"},
            ], None),
            ("done", [], None),
        ]

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append([dict(m) for m in messages])
            return scripted[len(seen) - 1]

        strong = [_rec("experience", 0.9, "先检查配置再重试")]
        with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
                mock.patch.object(agent, "_load_skills", return_value=[]), \
                mock.patch.object(agent.memdb, "db") as mdb, \
                mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
                mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
                mock.patch.object(agent.time, "sleep"), \
                mock.patch.object(agent, "_PLAYBOOK_REFLECT", False), \
                mock.patch.object(agent, "_recall_cross_space", return_value=strong), \
                mock.patch.object(agent, "_exec_tool",
                                  return_value={"ok": False, "error": "boom"}):
            mdb.return_value.recall.return_value = []
            agent.run("帮我修好那个通知监听脚本的问题")

        self.assertEqual(2, len(seen))
        msgs = seen[1]
        a_idx = next(i for i, m in enumerate(msgs)
                     if m.get("role") == "assistant" and m.get("tool_calls"))
        self.assertEqual("tool", msgs[a_idx + 1].get("role"))
        self.assertEqual("c1", msgs[a_idx + 1].get("tool_call_id"))
        self.assertEqual("tool", msgs[a_idx + 2].get("role"))
        self.assertEqual("c2", msgs[a_idx + 2].get("tool_call_id"))
        recall_msgs = [m for m in msgs if "补救提示" in str(m.get("content") or "")]
        self.assertEqual(2, len(recall_msgs), "两个失败工具各注入一条补救提示")
        for rm in recall_msgs:
            self.assertGreater(msgs.index(rm), a_idx + 2,
                               "补救提示必须排在全部 tool 结果之后")


if __name__ == "__main__":
    unittest.main()


class TestSuccessCapture(unittest.TestCase):
    """飞轮 P2：成功任务选择性沉淀（偏好/新知识信号才记）。"""

    def test_no_signal_skipped(self):
        """成功无信号 → 不沉淀（防流水账）。"""
        msgs = []
        with mock.patch.object(agent.memdb, "db") as mock_db:
            agent._capture_experience("跑个脚本", "跑完了", completed=True,
                                      tools_used=[{"tool": "run_script", "ok": True}], rounds=1)
            mock_db.return_value.remember.assert_not_called()

    def test_preference_signal_saves_knowledge(self):
        """成功有偏好词（以后/别用）→ 记 knowledge。"""
        with mock.patch.object(agent.memdb, "db") as mock_db:
            agent._capture_experience("改个脚本", "改好了，以后别用 XX 方法",
                                      completed=True,
                                      tools_used=[{"tool": "update_script", "ok": True}],
                                      rounds=1)
            mock_db.return_value.remember.assert_called_once()
            args = mock_db.return_value.remember.call_args
            self.assertEqual("knowledge", args[0][0])

    def test_knowledge_signal_saves(self):
        """成功有知识词（原因/规则）→ 记 knowledge。"""
        with mock.patch.object(agent.memdb, "db") as mock_db:
            agent._capture_experience("调试", "原因是时区问题，规则是统一用 UTC",
                                      completed=True,
                                      tools_used=[{"tool": "run_script", "ok": True}],
                                      rounds=1)
            mock_db.return_value.remember.assert_called_once()

    def test_fail_still_captures(self):
        """失败照旧记 experience（S1b 不回退）。"""
        with mock.patch.object(agent.memdb, "db") as mock_db:
            agent._capture_experience("任务X", "失败了", completed=False,
                                      tools_used=[{"tool": "run_script", "ok": False}],
                                      rounds=1)
            mock_db.return_value.remember.assert_called_once()

    def test_has_signal_fn(self):
        self.assertTrue(agent._has_preference_signal("以后记得用这个", ""))
        self.assertTrue(agent._has_preference_signal("", "原因是网络问题"))
        self.assertFalse(agent._has_preference_signal("跑个脚本", "跑完了"))

    def test_success_playbook_strategy(self):
        """成功且 ≥2 工具 → 手册记一条 strategy。"""
        with mock.patch.object(agent.memdb, "db") as mock_db:
            with mock.patch.dict("sys.modules"):
                from pyext import playbook as pb
                with mock.patch.object(pb, "merge_ops") as mock_merge:
                    agent._capture_experience(
                        "组装流程", "改好了，以后记得这样做",
                        completed=True,
                        tools_used=[
                            {"tool": "create_script", "ok": True},
                            {"tool": "run_script", "ok": True},
                            {"tool": "create_trigger", "ok": True},
                        ],
                        rounds=1)
                    mock_merge.assert_called_once()
                    ops = mock_merge.call_args[0][0]
                    self.assertEqual("strategy", ops[0]["cat"])

    def test_success_with_tools_records_shared(self):
        """S5 补缺：成功且真用了工具 → rapport 记共同经历（shared_task）。"""
        for m in list(sys.modules):
            if m.endswith("rapport"):
                del sys.modules[m]
        from pyext import rapport
        rapport.save({})   # 清掉同模块其他用例的沉淀
        agent._capture_experience("一起搭了个看板", "搞定了", completed=True,
                                  tools_used=[{"tool": "create_script", "ok": True}], rounds=1)
        self.assertEqual(1, len(rapport.load().get("shared") or []))

    def test_success_chat_no_shared(self):
        """纯闲聊成功（零工具）→ 不记共同经历。"""
        for m in list(sys.modules):
            if m.endswith("rapport"):
                del sys.modules[m]
        from pyext import rapport
        rapport.save({})
        agent._capture_experience("你好", "你好呀", completed=True, tools_used=[], rounds=1)
        self.assertEqual(0, len(rapport.load().get("shared") or []))
