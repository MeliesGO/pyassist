# test_agent_confirm_split.py —— 确认超时与拒绝分流用例（评审 #15 修复，P1 批 2）。
# 背景：popup.confirm 的 None（120s 超时/弹窗未弹出）曾与主动拒绝 False 走同一路径——
# 写 _task_auth denied（任务内死刑：同工具不再弹）+ 文案「用户拒绝了本次操作」，
# 用户其实没看见弹窗。修复后：超时不写 denied（下次同工具还会再弹）、文案标注「确认超时」；
# 拒绝保持现状（写 denied + 「用户拒绝」文案）。
# 第三波（项8）：mid 级确认通道改三态 popup.confirm_allow_all（"ok"/"ok_all"/"cancel"/None），
# 本文件 mid 用例同步 mock 三态通道；high 级仍走两态 popup.confirm（True/False/None）。
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent, popup  # noqa: E402


class _AuthReset(unittest.TestCase):
    """每个用例前清任务内授权缓存（线程本地，host 单线程测试复用同一线程）。"""

    def setUp(self):
        if getattr(agent._TASK_CONFIRM_TLS, "auth", None) is not None:
            agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False

    tearDown = setUp


class TestTimeoutNotDenied(_AuthReset):
    """None（超时/未弹出）≠ 拒绝：不写 denied 缓存、文案单独标注、下次同工具重新弹。"""

    def test_timeout_does_not_write_denied(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value=None) as pc:
            r = agent._confirm_dangerous("run_script", "{}")
        self.assertIsNotNone(r)
        self.assertFalse(r["ok"])
        self.assertIn("确认超时", r["error"])
        self.assertNotIn("用户拒绝", r["error"])
        self.assertIsNone(agent._task_auth("run_script"),
                          "超时不得写 denied 缓存（写了同工具本任务内就再也不弹）")

    def test_timeout_repops_next_call(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value=None) as pc:
            agent._confirm_dangerous("run_script", "{}")
            agent._confirm_dangerous("run_script", "{}")
        self.assertEqual(2, pc.call_count, "超时后同工具再次调用必须重新弹窗")

    def test_timeout_high_level_not_blocked_next(self):
        # high 工具超时后也不得落入「此前已拒绝」短路
        with mock.patch.object(popup, "confirm", return_value=None) as pc:
            agent._confirm_dangerous("create_trigger", "{}")
            r2 = agent._confirm_dangerous("create_trigger", "{}")
        self.assertEqual(2, pc.call_count)
        self.assertIn("确认超时", r2["error"])

    def test_timeout_error_is_unrecoverable(self):
        # G7 契约：「确认超时」在 _UNRECOVERABLE_PATTERNS——禁止立即同参数重试狂弹窗
        with mock.patch.object(popup, "confirm_allow_all", return_value=None):
            r = agent._with_recoverable(agent._confirm_dangerous("run_script", "{}"))
        self.assertIs(r["recoverable"], False)


class TestRejectKeepsDenied(_AuthReset):
    """「拒绝」（三态 "cancel"）保持现状：写 denied、任务内短路、文案「用户拒绝」。"""

    def test_reject_writes_denied(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="cancel"):
            r = agent._confirm_dangerous("run_script", "{}")
        self.assertFalse(r["ok"])
        self.assertIn("用户拒绝", r["error"])
        self.assertIs(agent._task_auth("run_script"), False)

    def test_reject_short_circuits_next_call(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="cancel") as pc:
            agent._confirm_dangerous("run_script", "{}")
            r2 = agent._confirm_dangerous("run_script", "{}")
        self.assertEqual(1, pc.call_count, "拒绝后同工具本任务内不再重复弹")
        self.assertIn("此前已拒绝", r2["error"])

    def test_reject_error_is_unrecoverable(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="cancel"):
            r = agent._with_recoverable(agent._confirm_dangerous("run_script", "{}"))
        self.assertIs(r["recoverable"], False)


class TestAllowCachingUnchanged(_AuthReset):
    """允许路径不回归：mid 任务内缓存一次（三态 "ok"=本工具免弹），high 每次确认。"""

    def test_mid_allow_cached_in_task(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
            self.assertIsNone(agent._confirm_dangerous("run_script", "{}"))
        self.assertEqual(1, pc.call_count)
        self.assertIs(agent._task_auth("run_script"), True)

    def test_high_allow_not_cached(self):
        with mock.patch.object(popup, "confirm", return_value=True) as pc:
            self.assertIsNone(agent._confirm_dangerous("create_trigger", "{}"))
            self.assertIsNone(agent._confirm_dangerous("create_trigger", "{}"))
        self.assertEqual(2, pc.call_count, "high 每次确认（只允许不缓存）")


class TestSystemPromptCalibrated(_AuthReset):
    """SYSTEM_PROMPT 同步校准：不再说「120 秒不操作视为拒绝」。"""

    def test_prompt_distinguishes_timeout_from_reject(self):
        self.assertIn("确认超时", agent.SYSTEM_PROMPT)
        self.assertIn("不算拒绝", agent.SYSTEM_PROMPT)
        self.assertNotIn("视为拒绝", agent.SYSTEM_PROMPT)


if __name__ == "__main__":
    unittest.main()
