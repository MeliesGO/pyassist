# test_headless_whitelist_gate.py —— P2-11 自主面回收闸源码契约守卫。
# 背景：两个每日无头 agent（每日反思 ReflectionScheduler / 目标推进 GoalScheduler）的
# skill_tools 白名单曾含 create_trigger——白名单命中 = 预授权免确认（agent.py
# _confirm_dangerous 的 allowed 分支直接放行，high 级也不弹窗），无头 agent 可自主建触发器、
# 触发器再驱动更多 agent 任务（自繁殖，无总量闸无审计）。收闸：白名单移除 create_trigger
# （保留 list_triggers 观察面与 submit_proposal 提案面——建/改触发器一律走机主批复的建议收件箱，
# AiChatScreen ProposalInboxDialog 采纳后 task 作为聊天指令在主人在场通道执行）。
# 另钉住 GoalScheduler 每日精选与 pyext/goals.daily_pick 的双端同构常量（漂移即红）。
# Kotlin 实现 host 跑不了 Android，仿 test_headless_agent_config.py 做源码级契约断言。
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
GOAL_SCH = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "trigger", "reflect", "GoalScheduler.kt")
REFLECT_SCH = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                           "trigger", "reflect", "ReflectionScheduler.kt")
GOALS_PY = os.path.join(ROOT, "app", "src", "main", "python", "pyext", "goals.py")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestHeadlessTriggerGate(unittest.TestCase):
    """无头白名单：create_trigger 已收闸（带引号精确匹配，避免误伤注释说明文字）。"""

    def test_goal_scheduler_whitelist_has_no_create_trigger(self):
        src = _read(GOAL_SCH)
        self.assertNotIn('"create_trigger"', src,
                         "目标推进白名单不得含 create_trigger（白名单=预授权免确认）")
        self.assertNotIn('"create_agent_trigger"', src)

    def test_reflection_scheduler_whitelist_has_no_create_trigger(self):
        src = _read(REFLECT_SCH)
        self.assertNotIn('"create_trigger"', src,
                         "每日反思白名单不得含 create_trigger（白名单=预授权免确认）")
        self.assertNotIn('"create_agent_trigger"', src)

    def test_whitelists_keep_proposal_channel(self):
        for path in (GOAL_SCH, REFLECT_SCH):
            src = _read(path)
            self.assertIn('"submit_proposal"', src,
                          "无头 agent 的建触发器出口 = submit_proposal 提案批复通道，不得移除")
            self.assertIn('"list_triggers"', src, "触发器观察面（只读）保留")


class TestDailyPickMirror(unittest.TestCase):
    """每日推进精选双端同构漂移守卫（Kotlin GoalScheduler.selectDaily ↔ pyext/goals.daily_pick）。"""

    def test_constants_aligned(self):
        kt = _read(GOAL_SCH)
        py = _read(GOALS_PY)
        for token in ("DAILY_PICK_CAP = 6", "STALE_DAYS = 14"):
            self.assertIn(token, kt, "GoalScheduler 缺精选常量 %s" % token)
            self.assertIn(token, py, "pyext/goals 缺精选常量 %s" % token)

    def test_throttle_day_aligned(self):
        self.assertIn("Calendar.MONDAY", _read(GOAL_SCH), "Kotlin 降频日 = 周一")
        self.assertIn("tm_wday == 0", _read(GOALS_PY), "Python 降频日 = 周一")

    def test_active_cap_constant(self):
        self.assertIn("ACTIVE_CAP = 10", _read(GOALS_PY), "活跃目标硬上限常量漂移")


if __name__ == "__main__":
    unittest.main()
