# test_headless_agent_config.py —— 无头 agent 调用引擎配置的源码契约守卫（P0-5）。
# 背景：定时技能（AlarmReceiver）与智能任务即跑（SmartTaskViewModel）曾只传 {"silent":true}
# 作为 voice_config——缺 llm 引擎字段，Python 侧回落已失效的内置 MiMo 缺省端点（401），
# 无头任务必败。正确先例 ReflectionScheduler/MemDistillScheduler/GoalScheduler/McpTools 等
# 统一走 VoiceWakeService.assistantConfigJson(ctx, silent=true)（voice_wake prefs 的用户端点）。
# Kotlin 实现 host 跑不了 Android，仿 test_net_auth.py 做源码级契约断言，漂移即红。
import glob
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
ALARM = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                     "trigger", "schedule", "AlarmReceiver.kt")
SMART_TASK = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                          "ui", "tools", "SmartTaskViewModel.kt")
DISPATCHER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                          "trigger", "voice", "VoiceCommandDispatcher.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestHeadlessAgentConfigContract(unittest.TestCase):
    """两处曾因裸传 silent 漏配引擎的调用点：必须走 assistantConfigJson，禁止回退。"""

    def test_alarm_receiver_uses_assistant_config(self):
        src = _read(ALARM)
        self.assertIn("VoiceWakeService.assistantConfigJson(appCtx, silent = true)", src,
                      "定时技能 voice_config 必须走 assistantConfigJson（裸传 silent 回落失效端点）")
        self.assertNotIn('put("silent", true)', src)

    def test_smart_task_viewmodel_uses_assistant_config(self):
        src = _read(SMART_TASK)
        self.assertIn("VoiceWakeService.assistantConfigJson(ctx, silent = true)", src,
                      "智能任务即跑 voice_config 必须走 assistantConfigJson（与 AlarmReceiver 同通道）")
        self.assertNotIn('put("silent", true)', src)


class TestDispatcherUsesAssistantConfigJson(unittest.TestCase):
    """交互通道也已收敛（2026-09-29 第三批⑥）：VoiceCommandDispatcher 曾内联 voice_config，
    漏 openai_vision_model 致视觉工具回落 openai_model——现全仓唯一构造器 = assistantConfigJson。"""

    def test_dispatcher_no_inline_voice_config(self):
        src = _read(DISPATCHER)
        self.assertIn("VoiceWakeService.assistantConfigJson", src,
                      "dispatcher 必须复用 assistantConfigJson 单构建器（配置漂移守卫）")
        self.assertNotIn('.put("silent"', src,
                         "dispatcher 不得再内联构造 silent 键（一律经 assistantConfigJson）")


class TestNoBareSilentVoiceConfigRepoWide(unittest.TestCase):
    """全仓守卫：任何 Kotlin 调用点不得用 JSONObject().put("silent", true) 自构 voice_config
    （assistantConfigJson 是唯一合法构造器，交互通道 VoiceCommandDispatcher 与无头通道同一入口）。"""

    def test_no_bare_silent_true_literal(self):
        offenders = []
        for p in glob.glob(os.path.join(ROOT, "app", "src", "main", "java", "**", "*.kt"),
                           recursive=True):
            if 'put("silent", true)' in _read(p):
                offenders.append(os.path.relpath(p, ROOT))
        self.assertEqual([], offenders,
                         "发现裸传 silent=true 的 voice_config 构造点，必须改走 assistantConfigJson")


if __name__ == "__main__":
    unittest.main()
