# test_assistant_bg.py —— F2 后台任务用例（assistant._run_agent_maybe_bg + _handle_agent 接线）。
# 覆盖：快任务同步播报 / 慢任务转后台且完成时发悬浮通知 / 静默模式不转后台 / 后台异常也发通知。
import os
import sys
import tempfile
import time
import types
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyext  # noqa: E402
from pyassist import _bridge  # noqa: E402
from pyext import assistant  # noqa: E402


class _FakeNotify:
    def __init__(self):
        self.calls = []

    def notifyHigh(self, title, text, nid):
        self.calls.append((str(title), str(text), int(nid)))


class _FakeBridge:
    def __init__(self, notify):
        self._notify = notify

    def getNotify(self):
        return self._notify


def _make_fake_agent(delay, result="最终结果", raise_exc=None):
    """伪造 pyext.agent：run 睡 delay 秒后返回结果（或抛异常），模拟长任务。"""
    mod = types.ModuleType("pyext.agent")

    def run(task, **kw):
        if delay:
            time.sleep(delay)
        if raise_exc is not None:
            raise raise_exc
        return result

    mod.run = run
    return mod


class TestAgentBackground(unittest.TestCase):
    def setUp(self):
        self.notify = _FakeNotify()
        _bridge.set_bridge(_FakeBridge(self.notify))
        self.spoken = []
        self._real_speak = assistant._speak
        self._real_wait = assistant._AGENT_SYNC_WAIT_SEC
        self._real_bg = assistant._AGENT_BG_MAX_SEC
        assistant._speak = lambda text, *a, **kw: (self.spoken.append(text), True)[1]
        assistant._AGENT_SYNC_WAIT_SEC = 0.3
        self._real_agent = sys.modules.get("pyext.agent")
        self._real_attr = getattr(pyext, "agent", None)

    def tearDown(self):
        assistant._speak = self._real_speak
        assistant._AGENT_SYNC_WAIT_SEC = self._real_wait
        assistant._AGENT_BG_MAX_SEC = self._real_bg
        _bridge.set_bridge(None)
        if self._real_agent is not None:
            sys.modules["pyext.agent"] = self._real_agent
        else:
            sys.modules.pop("pyext.agent", None)
        if self._real_attr is not None:
            pyext.agent = self._real_attr

    def _install_agent(self, fake):
        sys.modules["pyext.agent"] = fake
        pyext.agent = fake

    def _run_handler(self, config=None):
        result = {"intent": "agent", "parameters": {"task": "查一下并整理"}, "response_text": "好的"}
        return assistant._handle_agent("查一下并整理", result, config or {},
                                       None, "冰糖", "", [], [])

    def test_fast_task_speaks_sync_no_notify(self):
        """快任务（0.05s < 0.3s 窗口）：同步播报最终结果，不发通知。"""
        self._install_agent(_make_fake_agent(0.05))
        self._run_handler()
        self.assertIn("最终结果", self.spoken)
        self.assertNotIn("转到后台", "；".join(self.spoken))
        self.assertEqual([], self.notify.calls)

    def test_slow_task_detaches_and_notifies(self):
        """慢任务（0.8s）：窗口内未完成的瞬间转后台，前台立即播报提示并返回；
        后台完成后发悬浮通知，正文含最终回答。"""
        self._install_agent(_make_fake_agent(0.8))
        start = time.monotonic()
        self._run_handler()
        elapsed = time.monotonic() - start
        self.assertLess(elapsed, 0.6, "转后台后前台应立即返回，不阻塞语音通道")
        self.assertTrue(any("转到后台" in s for s in self.spoken))
        self.assertEqual([], self.notify.calls)  # 尚未完成，不发通知
        time.sleep(0.8)  # 等后台线程收尾
        self.assertEqual(1, len(self.notify.calls))
        title, text, _ = self.notify.calls[0]
        self.assertIn("任务完成", title)
        self.assertIn("最终结果", text)

    def test_silent_mode_never_backgrounds(self):
        """静默模式（AI 聊天页）：即使超时也同步等完，不发通知——气泡要收尾文本。"""
        self._install_agent(_make_fake_agent(0.8))
        start = time.monotonic()
        self._run_handler(config={"silent": True})
        elapsed = time.monotonic() - start
        self.assertGreaterEqual(elapsed, 0.7, "静默模式必须同步等到任务完成")
        self.assertIn("最终结果", self.spoken)
        self.assertEqual([], self.notify.calls)

    def test_background_exception_still_notifies(self):
        """后台任务抛异常：通知照常发出，正文带错误说明（不静默吞掉）。"""
        self._install_agent(_make_fake_agent(0.5, raise_exc=RuntimeError("炸了")))
        self._run_handler()
        time.sleep(0.7)
        self.assertEqual(1, len(self.notify.calls))
        self.assertIn("出错", self.notify.calls[0][1])

    def test_bg_timeout_sends_notice_and_exits(self):
        """守护线程生命周期上限：agent.run 超过 _AGENT_BG_MAX_SEC → 到点发超时通知、
        agent-task 线程退出（内层 agent-run 因 daemon 残留运行，输出按无归属丢弃）。"""
        self._install_agent(_make_fake_agent(3.0))  # 远超上限，模拟永不完成
        assistant._AGENT_BG_MAX_SEC = 0.3
        self._run_handler()
        time.sleep(0.3 + 0.5)  # 前台 0.3s 转后台 + 上限 0.3s + 收尾余量
        self.assertEqual(1, len(self.notify.calls))
        title, text, _ = self.notify.calls[0]
        self.assertIn("任务完成", title)
        self.assertIn("超时未完成", text)
        self.assertNotIn("最终结果", text)
        import threading
        self.assertEqual([], [t for t in threading.enumerate() if t.name == "agent-task"],
                         "agent-task 守护线程到点必须退出，不得泄漏")

    def test_race_completion_at_window_edge(self):
        """竞态：任务恰好在窗口边沿完成后台线程先写 done → 同步播报，不重复发通知。"""
        self._install_agent(_make_fake_agent(0.3))  # ≈ 窗口时长
        self._run_handler()
        time.sleep(0.5)
        # 要么同步播报，要么后台通知，二者必居其一且不重复
        spoken_final = "最终结果" in self.spoken
        notified = len(self.notify.calls) == 1
        self.assertTrue(spoken_final or notified)
        self.assertLessEqual(len(self.notify.calls), 1)


if __name__ == "__main__":
    unittest.main()
