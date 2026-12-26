# test_agent_skill_gate.py —— create_skill 质量门用例（评审 E2 修复，P1 批 2）。
# 覆盖：① cron 合法性全量校验（cron_helper.validate = croniter + 农历表），非法直接报错且
# bridge 不落库；② create_skill 入 _DANGER_LEVEL mid（任务内一次确认）+ _JOURNAL_TOOLS 留痕；
# ③ Kotlin 侧 AgentApi.createSkill 质量门（同名转 update / 触发词黑名单 / lunar 段数豁免）
# 按 test_headless_agent_config.py 先例做源码级契约断言，漂移即红。
import io
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import cron_helper  # noqa: E402
from pyext import agent  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
AGENT_API = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "api", "AgentApi.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestCreateSkillCronGate(unittest.TestCase):
    """Python 侧 cron 校验：非法表达式在 bridge 调用前拦截（不落库）。"""

    def _call(self, cron):
        with mock.patch.object(agent, "_bridge_tool") as br:
            br.return_value = {"ok": True, "id": 1}
            r = agent._ti_create_skill({
                "name": "早报", "prompt_template": "汇总今日日程",
                "schedule_cron": cron})
        return r, br

    def test_invalid_cron_rejected_before_bridge(self):
        # 乱文本（非 lunar）：croniter 判非法（host 无 croniter 时 _try 兜底也判非法）
        r, br = self._call("不是 cron")
        self.assertFalse(r["ok"], r)
        self.assertIn("schedule_cron 非法", r["error"])
        br.assert_not_called()

    def test_invalid_lunar_rejected_before_bridge(self):
        # 农历越界（13 月/40 日）：lunar_helper.validate 判非法
        r, br = self._call("lunar:13-40 09:00")
        self.assertFalse(r["ok"], r)
        self.assertIn("schedule_cron 非法", r["error"])
        br.assert_not_called()

    def test_valid_cron_passes_to_bridge(self):
        with mock.patch.object(cron_helper, "validate", return_value=True):
            r, br = self._call("0 9 * * 1")
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("createSkill", "早报", "", "", "汇总今日日程", "0 9 * * 1")

    def test_empty_cron_skips_validation(self):
        with mock.patch.object(agent, "_bridge_tool") as br:
            br.return_value = {"ok": True, "id": 1}
            r = agent._ti_create_skill({"name": "早报", "prompt_template": "汇总今日日程"})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("createSkill", "早报", "", "", "汇总今日日程", "")


class TestCreateSkillConfirmLevel(unittest.TestCase):
    """E2：create_skill 不再是免确认 low——入 mid（任务内一次确认）+ 留痕。"""

    def test_danger_level_mid(self):
        self.assertEqual("mid", agent._DANGER_LEVEL["create_skill"])

    def test_journaled(self):
        self.assertIn("create_skill", agent._JOURNAL_TOOLS)

    def test_tool_description_mentions_update_semantics(self):
        desc = next(t["function"]["description"] for t in agent.TOOLS
                    if t["function"]["name"] == "create_skill")
        self.assertIn("更新", desc, "同名转 update 语义必须写进工具描述（模型据此预期 updated=true）")


class TestCreateSkillTriggerConflict(unittest.TestCase):
    """E2b：同触发词已存在且非同一技能 → 默认拒绝（报错带现有技能名），
    overwrite=true 显式覆盖才放行；同名同触发词=更新自己照常放行。"""

    _SKILLS = [
        {"name": "早报", "triggerPhrase": "晨报", "promptTemplate": "汇总日程"},
        {"name": "记忆检索", "triggerPhrase": "上次|之前", "promptTemplate": "先检索记忆", "builtin": True},
    ]

    def _call(self, args):
        calls = []
        with mock.patch.object(agent, "_load_skills",
                               return_value=[dict(s) for s in self._SKILLS]), \
                mock.patch.object(agent, "_bridge_tool",
                                  side_effect=lambda *a: calls.append(a) or {"ok": True, "id": 1}):
            r = agent._ti_create_skill(args)
        return r, calls

    def test_conflict_rejected_with_existing_name(self):
        r, calls = self._call({"name": "新闻晨报", "prompt_template": "抓新闻", "trigger_phrase": "晨报"})
        self.assertFalse(r["ok"], r)
        self.assertIn("已被技能「早报」占用", r["error"])
        self.assertIn("overwrite=true", r["error"])
        self.assertEqual([], calls, "冲突必须在 bridge 调用前拦截（不落库）")

    def test_conflict_builtin_trigger_rejected(self):
        r, calls = self._call({"name": "回忆助手", "prompt_template": "帮回忆", "trigger_phrase": "上次|之前"})
        self.assertFalse(r["ok"], r)
        self.assertIn("已被技能「记忆检索」占用", r["error"])
        self.assertEqual([], calls)

    def test_overwrite_true_passes(self):
        r, calls = self._call({"name": "新闻晨报", "prompt_template": "抓新闻",
                               "trigger_phrase": "晨报", "overwrite": True})
        self.assertTrue(r["ok"], r)
        self.assertEqual(1, len(calls), "overwrite=true 必须透传 bridge upsert 覆盖")

    def test_same_name_same_trigger_is_self_update(self):
        r, calls = self._call({"name": "早报", "prompt_template": "汇总日程（修订版）",
                               "trigger_phrase": "晨报"})
        self.assertTrue(r["ok"], r)
        self.assertEqual(1, len(calls), "同名同触发词=更新自己，不算劫持")

    def test_different_trigger_passes(self):
        r, calls = self._call({"name": "晚报", "prompt_template": "汇总晚间", "trigger_phrase": "晚报"})
        self.assertTrue(r["ok"], r)
        self.assertEqual(1, len(calls))

    def test_empty_trigger_skips_check(self):
        r, calls = self._call({"name": "无触发词", "prompt_template": "面板点按复用"})
        self.assertTrue(r["ok"], r)
        self.assertEqual(1, len(calls))

    def test_skills_list_unavailable_does_not_block(self):
        # 清单读不到（bridge 异常）→ 不拦，交 bridge 侧 upsert 兜底（best-effort 不炸工具）
        calls = []
        with mock.patch.object(agent, "_load_skills", side_effect=RuntimeError("bridge 挂")), \
                mock.patch.object(agent, "_bridge_tool",
                                  side_effect=lambda *a: calls.append(a) or {"ok": True, "id": 1}):
            r = agent._ti_create_skill({"name": "x", "prompt_template": "y", "trigger_phrase": "晨报"})
        self.assertTrue(r["ok"], r)
        self.assertEqual(1, len(calls), "清单读不到必须放行到 bridge（不炸工具）")

    def test_pure_helper_semantics(self):
        s = self._SKILLS
        self.assertEqual("早报", agent._skill_trigger_conflict("新闻晨报", "晨报", s))
        self.assertIsNone(agent._skill_trigger_conflict("早报", "晨报", s), "同名=更新自己")
        self.assertIsNone(agent._skill_trigger_conflict("晚报", "晚报", s))
        self.assertIsNone(agent._skill_trigger_conflict("x", "", s), "空触发词不查")
        self.assertIsNone(agent._skill_trigger_conflict("x", "晨报", []), "清单空=无冲突")

    def test_tool_schema_has_overwrite_param(self):
        t = next(t for t in agent.TOOLS if t["function"]["name"] == "create_skill")
        self.assertIn("overwrite", (t["function"].get("parameters") or {}).get("properties") or {})


class TestForcedSkillSkipsAutoMatch(unittest.TestCase):
    """强制技能通道（extras skill_name / source 透传）：_match_skill 自动匹配必须跳过——
    任务文本里的「上次」不再劫持内置「记忆检索」；普通通道（source=None）照旧命中。"""

    def _run_seen(self, task, **run_kwargs):
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw):
            seen.append([dict(m) for m in messages])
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
                final = agent.run(task, **run_kwargs)
        sys_text = "\n".join(str(m.get("content")) for m in seen[0] if m.get("role") == "system")
        return final, sys_text

    def test_normal_channel_still_matches(self):
        final, sys_text = self._run_seen("上次的备份放哪了")
        self.assertIn("命中技能「记忆检索」", sys_text, "普通通道触发词命中不得回归")

    def test_forced_channel_skips_match_via_source(self):
        # 生产形态：extras 线程本地读不到，assistant 主线程经 source=skill_name 透传
        final, sys_text = self._run_seen("上次的备份放哪了", source="每日反思")
        self.assertNotIn("命中技能「记忆检索」", sys_text, "强制通道不得再被任务文本触发词劫持")

    def test_forced_channel_skips_match_via_intent_extra(self):
        from pyassist import _bridge
        _bridge.set_extras({"skill_name": "每日反思"})
        try:
            final, sys_text = self._run_seen("上次的备份放哪了")
        finally:
            _bridge.set_extras({})
        self.assertNotIn("命中技能「记忆检索」", sys_text)

    def test_delegate_source_still_matches(self):
        # 子代理 source 是执行标注「子代理(...)」而非强制技能，自动匹配保留
        final, sys_text = self._run_seen("上次的备份放哪了", source="子代理(只读·第1层)")
        self.assertIn("命中技能「记忆检索」", sys_text)


class TestAgentApiSkillGateContract(unittest.TestCase):
    """Kotlin 侧质量门（Room 面最后一道）：源码级契约断言。"""

    def setUp(self):
        self.src = _read(AGENT_API)

    def test_trigger_blacklist_present(self):
        self.assertIn("TRIGGER_PHRASE_BLACKLIST", self.src, "触发词黑名单常量缺失")
        for w in ("脚本", "任务", "提醒"):
            self.assertIn('"%s"' % w, self.src, "黑名单缺通用词 %s" % w)

    def test_trigger_min_length_check(self):
        self.assertIn("trigger.length < 2", self.src, "触发词 ≥2 字符校验缺失")

    def test_same_name_turns_update(self):
        # 同名（或同触发词）查重 → save(existing.copy(...)) → updated=true
        self.assertIn("all.firstOrNull { it.name == name.trim() }", self.src, "同名查重缺失")
        self.assertIn("it.triggerPhrase == trigger", self.src, "同触发词查重缺失")
        self.assertIn('put("updated", true)', self.src, "update 路径必须回执 updated=true")
        self.assertIn('put("updated", false)', self.src, "create 路径必须显式回执 updated=false")

    def test_lunar_cron_exempt_from_5field_check(self):
        # lunar:月-日 HH:MM 天然 2 段——段数兜底只对标准 cron（此前 lunar 被误拒，回归钉死）
        self.assertIn('!cron.startsWith("lunar:")', self.src, "lunar 表达式必须豁免 5 段检查")


if __name__ == "__main__":
    unittest.main()
