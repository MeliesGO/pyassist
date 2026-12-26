# test_autonomy_ledger.py —— 自主账本 S4b 源码契约守卫（按 test_scene_api.py 先例，漂移即红）。
# 钉住：① skills 表 useCount/lastUsedAt 迁移（DB v25）② 三处技能计数埋点 + agent.py 桥
# ③ AutonomyLedger.DANGER_CONFIRM_TOOLS 与 agent.py _DANGER_LEVEL 名单一致（跨语言无共享常量）
# ④ 账本查询 DAO / 路由 / 工具页入口 ⑤ agent_sim FakeAgentApi 桩同步（AGENTS.md 桥对账纪律）。
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
MAIN = os.path.join(ROOT, "app", "src", "main")


def _read(rel):
    with open(os.path.join(MAIN, rel), encoding="utf-8") as f:
        return f.read()


DB = "java/com/pyassist/data/db/AppDatabase.kt"
SKILL_ENTITY = "java/com/pyassist/data/db/SkillEntity.kt"
DAOS = "java/com/pyassist/data/db/Daos.kt"
LEDGER = "java/com/pyassist/data/AutonomyLedger.kt"
MODULE = "java/com/pyassist/di/AppModule.kt"
AGENT_API = "java/com/pyassist/api/AgentApi.kt"
AGENT_PY = "python/pyext/agent.py"
DISPATCHER = "java/com/pyassist/trigger/voice/VoiceCommandDispatcher.kt"
ALARM = "java/com/pyassist/trigger/schedule/AlarmReceiver.kt"
WORK = "java/com/pyassist/trigger/schedule/WorkScheduler.kt"
NAV = "java/com/pyassist/ui/navigation/PyNavHost.kt"
TOOLS = "java/com/pyassist/ui/tools/ToolsScreen.kt"
SIMLIB = os.path.join(ROOT, "tools", "agent_sim", "simlib.py")


class TestSkillLedgerMigration(unittest.TestCase):
    """Room 契约：skills 表加 useCount/lastUsedAt（24→25）。"""

    def test_entity_fields(self):
        src = _read(SKILL_ENTITY)
        self.assertIn("val useCount: Int = 0", src)
        self.assertIn("val lastUsedAt: Long = 0", src)

    def test_migration_24_25(self):
        db = _read(DB)
        self.assertIn("version = 33", db)   # 32→33：chat_sessions.unread（AI 中枢微信式角标）；watches 表在 31→32
        m = re.search(r"MIGRATION_24_25.*?ALTER TABLE skills ADD COLUMN useCount INTEGER NOT NULL DEFAULT 0"
                      r".*?ALTER TABLE skills ADD COLUMN lastUsedAt INTEGER NOT NULL DEFAULT 0", db, re.S)
        self.assertIsNotNone(m, "MIGRATION_24_25 加列语句漂移")
        self.assertIn("MIGRATION_29_30", db)   # 29→30：jobs 表（B3 任务队列与可靠执行 substrate）
        self.assertIn("CREATE TABLE IF NOT EXISTS `jobs`", db)
        self.assertIn("MIGRATION_28_29", db)   # 28→29：chat_sessions.lastPreview（会话列表消息预览）
        self.assertIn("ALTER TABLE chat_sessions ADD COLUMN lastPreview TEXT NOT NULL DEFAULT ''", db)
        self.assertIn("AppDatabase.MIGRATION_24_25", _read(MODULE))
        self.assertIn("AppDatabase.MIGRATION_29_30", _read(MODULE))
        self.assertIn("AppDatabase.MIGRATION_28_29", _read(MODULE))

    def test_dao_record_use(self):
        src = _read(DAOS)
        self.assertIn("suspend fun recordUse(id: Long, at: Long)", src)
        self.assertIn("suspend fun recordUseByName(name: String, at: Long)", src)
        self.assertIn("UPDATE skills SET useCount = useCount + 1, lastUsedAt = :at", src)


class TestSkillUseInstrumentation(unittest.TestCase):
    """三处技能计数埋点（触发词命中/定时 fire×2 通道/agent 语义命中）+ 防双计门控。"""

    def test_voice_dispatcher_counts_trigger_hit(self):
        src = _read(DISPATCHER)
        self.assertIn("skillDao.recordUse(skillHit.id", src)

    def test_schedule_channels_count_skill_fire(self):
        self.assertIn("skillDao().recordUse(skillId", _read(ALARM))
        self.assertIn("skillDao().recordUse(sid", _read(WORK))

    def test_agent_bridge_and_py_gate(self):
        api = _read(AGENT_API)
        self.assertIn("fun recordSkillUse(name: String)", api)
        self.assertIn("recordUseByName", api)
        py = _read(AGENT_PY)
        # agent.py 语义命中计数 + force_agent 通道（extras skill_name）跳过防双计——
        # 门控重构为 run() 前段统一算 _forced_skill（intent_extra 的 skill_name + source 透传兜底），
        # recordSkillUse 处复用：intent_extra→skill_name 必须先于 recordSkillUse 出现，且计数带
        # 「非强制通道」门（防双计语义不回归）
        self.assertIn("_agent_api().recordSkillUse(", py)
        gate = re.search(r'_forced_skill.*?intent_extra.*?skill_name.*?recordSkillUse', py, re.S)
        self.assertIsNotNone(gate, "agent.py 计数缺 extras.skill_name 防双计门控")
        self.assertIn("if not _forced_skill:", py, "recordSkillUse 必须由强制通道门控（防双计）")

    def test_simlib_fake_agent_api_in_sync(self):
        with open(SIMLIB, encoding="utf-8") as f:
            sim = f.read()
        self.assertIn("def recordSkillUse(self, name)", sim)


class TestDangerToolListParity(unittest.TestCase):
    """确认弹窗接受率口径：Kotlin DANGER_CONFIRM_TOOLS 必须与 agent.py _DANGER_LEVEL（mid+high）一致。"""

    def test_lists_match(self):
        kt = _read(LEDGER)
        m = re.search(r"DANGER_CONFIRM_TOOLS[^=]*=\s*listOf\((.*?)\)", kt, re.S)
        self.assertIsNotNone(m, "AutonomyLedger.DANGER_CONFIRM_TOOLS 未找到")
        kt_names = set(re.findall(r'"([a-z_]+)"', m.group(1)))
        py = _read(AGENT_PY)
        m2 = re.search(r"_DANGER_LEVEL\s*=\s*\{(.*?)\n\}", py, re.S)
        self.assertIsNotNone(m2, "agent.py _DANGER_LEVEL 未找到")
        py_names = set(re.findall(r'"([a-z_]+)":\s*"(?:mid|high)"', m2.group(1)))
        self.assertEqual(py_names, kt_names,
                         "确认工具名单漂移：py-only=%s kt-only=%s" % (py_names - kt_names, kt_names - py_names))


class TestLedgerQueriesAndRoutes(unittest.TestCase):
    """账本 DAO 查询 / 路由 / 工具页入口的代码证据。"""

    def test_dao_queries(self):
        src = _read(DAOS)
        self.assertIn("suspend fun getInternalRunsSince", src)
        self.assertIn("suspend fun internalCompletionSince", src)
        self.assertIn("suspend fun behaviorStatsSince", src)
        self.assertIn("suspend fun countByStatus(): List<ProposalStatusCount>", src)
        # 确认三态从 tool_done 摘要文本识别（与 agent.py _confirm_dangerous 文案同族）
        self.assertIn("%用户%拒绝%", src)
        self.assertIn("%确认超时%", src)

    def test_route_and_tools_entry(self):
        nav = _read(NAV)
        self.assertIn('AUTONOMY_LEDGER = "autonomy_ledger"', nav)
        self.assertIn("AutonomyLedgerScreen", nav)
        tools = _read(TOOLS)
        self.assertIn('"autonomy_ledger"', tools)
        self.assertIn('"自主账本"', tools)


if __name__ == "__main__":
    unittest.main()
