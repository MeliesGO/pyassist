# test_goal_daily_loop.py —— N3 目标自治闭环源码契约守卫。
# 背景：目标日循环 = 晨间 GoalScheduler（计划+晨间实事+经 job_enqueue 排「目标日推进」B3 任务）
# → 白天 B3 队列执行（DAY_TOOLS 白名单，成果写 goals.json 备注、不打扰）
# → 晚间 ReflectionScheduler（对照备注复盘、goal_update 钉明日第一步）。
# 三处契约一旦漂移即静默断链，故做源码级断言（Kotlin 实现 host 跑不了，
# 仿 test_headless_agent_config.py / test_headless_whitelist_gate.py 先例）：
# 1) agent 入队的 internal:* 任务 voice_config 必须服务端注入（Python 侧无法构造
#    assistantConfigJson，裸传/漏传回落失效端点 401——P0-5 同源缺陷，在 JobOpsService 桥上收口）；
# 2) 排队权限只在晨间白名单（自繁殖链总量闸：白天白名单/反思白名单一律不含 job_*）；
# 3) 白天白名单不含 notify（白天不打扰，晚间复盘看 goals.json 备注）。
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
GOAL_SCH = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "trigger", "reflect", "GoalScheduler.kt")
REFLECT_SCH = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                           "trigger", "reflect", "ReflectionScheduler.kt")
JOB_OPS = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "engine", "JobOpsService.kt")
AGENT_PY = os.path.join(ROOT, "app", "src", "main", "python", "pyext", "agent.py")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _list_literal(src, name):
    """解析 Kotlin `val NAME = listOf("a", "b", ...)` 字面量为元素列表（找不到返回 None）。"""
    m = re.search(r'val\s+%s\s*=\s*listOf\(([^)]*)\)' % name, src, re.S)
    if not m:
        return None
    return re.findall(r'"([^"]+)"', m.group(1))


class TestJobOpsHeadlessConfigInjection(unittest.TestCase):
    """agent 入队 internal:* 任务的引擎配置必须在 JobOpsService 桥上服务端注入。"""

    def test_injection_gated_on_internal_task(self):
        src = _read(JOB_OPS)
        self.assertIn('target.startsWith("internal:")', src,
                      "JobOpsService 必须按 internal: 目标门控注入（script/其他 task 不动）")
        self.assertIn('kind == "task"', src, "注入只对 kind=task 生效")

    def test_injection_uses_assistant_config_json(self):
        src = _read(JOB_OPS)
        self.assertIn("VoiceWakeService.assistantConfigJson(", src,
                      "注入值必须走 assistantConfigJson 唯一合法构造器（裸传 silent 回落失效端点）")
        self.assertIn("injectHeadlessExtras", src, "注入必须经纯函数（单测可覆盖）")
        self.assertIn("silent = true", src, "无头通道恒 silent")


class TestGoalMorningEnqueueGate(unittest.TestCase):
    """晨间入口：排队权限 + 白天地推契约。"""

    def test_goal_whitelist_holds_job_tools(self):
        src = _read(GOAL_SCH)
        tools = _list_literal(src, "GOAL_TOOLS")
        self.assertIsNotNone(tools, "GOAL_TOOLS 应为显式 listOf 字面量（守卫可解析）")
        for t in ("job_enqueue", "job_list", "job_cancel"):
            self.assertIn(t, tools, "晨间白名单必须持有排队面 %s（N3 白天地推入口）" % t)

    def test_day_tools_exclude_queue_and_notify(self):
        src = _read(GOAL_SCH)
        day = _list_literal(src, "DAY_TOOLS")
        self.assertIsNotNone(day, "DAY_TOOLS 应为显式 listOf 字面量（守卫可解析）")
        for t in ("job_enqueue", "job_list", "job_cancel"):
            self.assertNotIn(t, day, "白天白名单不得含 %s（自繁殖链总量闸：白天不得再排队）" % t)
        self.assertNotIn("notify", day, "白天白名单不得含 notify（白天不打扰，成果写 goals.json 备注）")

    def test_day_tools_subset_of_goal_tools(self):
        src = _read(GOAL_SCH)
        goal = _list_literal(src, "GOAL_TOOLS")
        day = _list_literal(src, "DAY_TOOLS")
        self.assertTrue(set(day).issubset(set(goal)), "白天白名单必须是晨间白名单真子集（能力不越权）")

    def test_morning_prompt_carries_daypush_contract(self):
        src = _read(GOAL_SCH)
        for token in ("白天地推", "goalpush:", "internal:assistant",
                      "skill_tools=$dayToolsJson", "≤3 单"):
            self.assertIn(token, src, "晨间 prompt 缺白天地推契约要素：%s" % token)

    def test_morning_prompt_carries_evidence_loop_contract(self):
        src = _read(GOAL_SCH)
        for token in ("验收标准", "acceptance", "evidence", "step_status=\"done\"",
                      "blocker", "next_action", "未过验收不得标 done",
                      "不准写空泛安慰备注", "细分任务", "tasks", "task_index", "due"):
            self.assertIn(token, src, "晨间 prompt 缺证据闭环/细分颗粒度契约要素：%s" % token)
        self.assertIn("timeline", src, "GoalScheduler.lastActivitySec 应读 timeline（与 pyext/goals 同构）")


class TestReflectionEveningReviewGate(unittest.TestCase):
    """晚间入口：目标复盘写面 + 不持排队面。"""

    def test_reflect_whitelist_has_goal_write_tools(self):
        src = _read(REFLECT_SCH)
        tools = _list_literal(src, "REFLECT_TOOLS")
        self.assertIsNotNone(tools, "REFLECT_TOOLS 应为显式 listOf 字面量（守卫可解析）")
        for t in ("goal_list", "goal_update", "goal_archive"):
            self.assertIn(t, tools, "反思白名单缺目标复盘写面 %s（N3 晚间复盘）" % t)

    def test_reflect_whitelist_has_no_job_tools(self):
        src = _read(REFLECT_SCH)
        tools = _list_literal(src, "REFLECT_TOOLS")
        for t in ("job_enqueue", "job_list", "job_cancel"):
            self.assertNotIn(t, tools, "反思白名单不得持有排队面 %s（排队权限仅晨间入口）" % t)

    def test_reflect_prompt_carries_review_contract(self):
        src = _read(REFLECT_SCH)
        for token in ("对目标复盘", "目标日推进", "明日第一步"):
            self.assertIn(token, src, "反思 prompt 缺目标复盘契约要素：%s" % token)

    def test_reflect_prompt_reviews_by_evidence_and_blockers(self):
        src = _read(REFLECT_SCH)
        for token in ("acceptance", "evidence", "blocker", "next_action",
                      "按证据说话", "不要写空泛安慰备注", "无证据不算进展",
                      "细分任务", "tasks", "task_index"):
            self.assertIn(token, src, "反思 prompt 缺证据复盘/细分颗粒度契约要素：%s" % token)


class TestLoopUnderlyingToolsExist(unittest.TestCase):
    """闭环依赖的底层工具（B3 队列 / 目标引擎）真实存在，防止上游改名断链。"""

    def test_agent_job_tools_exist(self):
        src = _read(AGENT_PY)
        for t in ('"job_enqueue"', '"job_list"', '"job_cancel"'):
            self.assertIn(t, src, "agent.py 缺 B3 队列工具 %s" % t)

    def test_agent_goal_tools_exist(self):
        src = _read(AGENT_PY)
        for t in ('"goal_list"', '"goal_update"', '"goal_archive"'):
            self.assertIn(t, src, "agent.py 缺目标引擎工具 %s" % t)

    def test_agent_goal_tool_schema_exposes_evidence_fields(self):
        src = _read(AGENT_PY)
        for token in ('"acceptance"', '"evidence"', '"blocker"', '"clear_blocker"', '"next_action"',
                      '"task_index"', '"tasks"', '"add_tasks"'):
            self.assertIn(token, src, "agent.py goal_* 工具 schema 缺 2.0/2.1 字段 %s" % token)


if __name__ == "__main__":
    unittest.main()
