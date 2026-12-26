# test_skill_trigger_sentinel.py —— 技能定时触发器哨兵直挂的源码契约守卫（评审 E1/E3/E4）。
# 背景：技能定时触发器曾借「语音助手（内置）」脚本当宿主（SkillRepository.findAssistantScriptId），
# 双重矛盾：① 宿主脚本被 legacy 清理删掉时找不到宿主 → 新建技能 cron 静默不落触发器；
# ② 删脚本级联 triggerDao.deleteForScript → 存量技能定时触发器被静默连带删除。
# 修复契约：触发器 scriptId=0 哨兵直挂 internal:assistant（与 AgentTaskDispatcher 同族），
# dispatch 按 configJson.skill_template 识别；legacy 清理豁免被触发器引用的脚本；
# setEnabled/delete/rollback 生命周期与触发器同步。Kotlin 实现 host 跑不了 Android，
# 仿 test_headless_agent_config.py 做源码级契约断言，漂移即红。
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
MAIN = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist")
SKILL_REPO = os.path.join(MAIN, "data", "SkillRepository.kt")
SYNC_CORE = os.path.join(MAIN, "data", "SkillTriggerSync.kt")
ALARM = os.path.join(MAIN, "trigger", "schedule", "AlarmReceiver.kt")
WORK_SCHEDULER = os.path.join(MAIN, "trigger", "schedule", "WorkScheduler.kt")
DISPATCHER = os.path.join(MAIN, "trigger", "voice", "VoiceCommandDispatcher.kt")
SMART_TASK = os.path.join(MAIN, "ui", "tools", "SmartTaskViewModel.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestSentinelDirectAttach(unittest.TestCase):
    """E1：技能定时触发器 scriptId=0 哨兵直挂 internal:assistant，不再借宿主脚本。"""

    def test_sync_core_sentinel_insert(self):
        src = _read(SYNC_CORE)
        self.assertIn("scriptId = 0L", src, "新建技能触发器必须挂 scriptId=0 哨兵（不借宿主脚本）")
        self.assertIn("legacyMigrations", src, "存量迁移纯函数缺失")

    def test_skill_repo_no_host_script_lookup(self):
        src = _read(SKILL_REPO)
        self.assertNotIn("findAssistantScriptId", src,
                         "宿主脚本查找必须移除（找不到宿主 = 新技能 cron 静默不落触发器）")
        self.assertNotIn("ASSISTANT_SCRIPT_NAME", src)
        self.assertIn("migrateLegacyHostTriggers", src, "存量迁移入口缺失")
        self.assertIn("SkillTriggerSync.planSync", src)

    def test_alarm_receiver_internal_dispatch(self):
        src = _read(ALARM)
        self.assertIn('"internal:assistant"', src,
                      "skill 定时必须直挂 internal:assistant 哨兵通道")
        self.assertIn("startExecutionWithPath(", src)
        # P0-5 契约不动：无头 agent 配置仍走 assistantConfigJson
        self.assertIn("VoiceWakeService.assistantConfigJson(appCtx, silent = true)", src)
        self.assertNotIn('put("silent", true)', src)

    def test_work_scheduler_same_channel(self):
        src = _read(WORK_SCHEDULER)
        self.assertIn('"internal:assistant"', src, "省电通道 skill 分支必须与闹钟通道同路")
        self.assertIn("assistantConfigJson(applicationContext, silent = true)", src)


class TestLegacyCleanupExemption(unittest.TestCase):
    """E1 配套：legacy 清理豁免被任何触发器引用的脚本（防级联删触发器）。"""

    def test_cleanup_checks_trigger_reference(self):
        src = _read(DISPATCHER)
        self.assertIn("cleanupLegacyAssistantScript", src)
        self.assertIn("triggerDao", src, "清理前必须查触发器引用")
        self.assertIn("仍被触发器引用", src, "豁免分支缺失（被引用脚本不得删除）")


class TestLifecycleSync(unittest.TestCase):
    """E3/E4：技能生命周期与触发器同步（启停/删除/回滚）。"""

    def test_set_enabled_syncs_trigger(self):
        src = _read(SKILL_REPO)
        self.assertIn("syncTrigger(updated)", src, "setEnabled 必须同步触发器启停（E3）")

    def test_rollback_syncs_snapshot(self):
        src = _read(SKILL_REPO)
        self.assertIn("syncTrigger(restored)", src, "rollback 必须刷新触发器模板快照（E4）")

    def test_smart_task_run_now_direct_attach(self):
        src = _read(SMART_TASK)
        self.assertIn('"internal:assistant"', src, "立即运行必须直挂哨兵通道")
        self.assertNotIn("assistantScriptId.takeIf { it > 0 }", src,
                         "旧的宿主脚本闸门必须移除（哨兵 scriptId=0 会被它误拦）")
        self.assertIn("VoiceWakeService.assistantConfigJson(ctx, silent = true)", src)


if __name__ == "__main__":
    unittest.main()
