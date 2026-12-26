# test_foresight.py —— 预见 + 破窗（主动形态②）契约测试。
# 前瞻项管理 / 分层提醒 / 破窗标记 / 每日破窗上限。
import os
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestForesight(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="foresight_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("foresight", "proactive", "persona_voice", "situation")):
                del sys.modules[m]
        from pyext import foresight
        self.fs = foresight

    def test_add_item(self):
        t = 1000.0
        r = self.fs.add_item("meeting", "周会", at_ts=t + 3600, now=t)
        self.assertTrue(r["ok"])
        self.assertEqual("added", r["action"])

    def test_not_due_yet(self):
        t = 1000.0
        self.fs.add_item("meeting", "周会", at_ts=t + 3 * 3600, now=t)  # 3 小时后
        due = self.fs.check_upcoming(now=t + 60)  # 1 分钟后
        self.assertEqual(0, len(due))

    def test_normal_reminder_1h(self):
        t = 1000.0
        self.fs.add_item("meeting", "周会", at_ts=t + 3600, now=t)  # 1 小时后
        due = self.fs.check_upcoming(now=t + 600)  # 10 分钟后 → 还有 50 分钟，在 1h 窗口
        self.assertEqual(1, len(due))
        self.assertEqual("normal", due[0]["level"])

    def test_urgent_breaks_window_15min(self):
        t = 1000.0
        self.fs.add_item("meeting", "周会", at_ts=t + 900, now=t)  # 15 分钟后
        due = self.fs.check_upcoming(now=t + 60)  # 现在离开始 14 分钟
        self.assertEqual(1, len(due))
        self.assertEqual("urgent", due[0]["level"])

    def test_notified_not_repeated(self):
        t = 1000.0
        self.fs.add_item("meeting", "周会", at_ts=t + 900, now=t)
        due = self.fs.check_upcoming(now=t + 60)
        self.assertEqual(1, len(due))
        self.fs.mark_notified("周会", "urgent", now=t)
        due2 = self.fs.check_upcoming(now=t + 60)
        self.assertEqual(0, len(due2), "已提醒不应重复")

    def test_done_not_checked(self):
        t = 1000.0
        self.fs.add_item("meeting", "已结束", at_ts=t + 600, now=t)
        self.fs.mark_done("已结束")
        self.assertEqual(0, len(self.fs.check_upcoming(now=t + 61)))

    def test_promise_lead_30min(self):
        t = 1000.0
        self.fs.add_item("promise", "交报告", at_ts=t + 1800, now=t)  # 30 分钟后
        due = self.fs.check_upcoming(now=t + 60)  # 29 分钟后
        self.assertEqual(1, len(due))

    def test_add_dedup(self):
        t = 1000.0
        self.fs.add_item("meeting", "同一个", at_ts=t + 3600, now=t)
        r = self.fs.add_item("meeting", "同一个", at_ts=t + 3600, now=t)
        self.assertEqual("exists", r["action"])


class TestAlertBreakWindow(unittest.TestCase):
    """破窗（主动形态研究 §二维度1「重」）：真紧急走悬浮通知。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="alert_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("proactive", "persona_voice", "situation")):
                del sys.modules[m]
        from pyext import proactive
        self.pr = proactive

    def _fake_module(self, bridge):
        """属性级校验桩：模块上只有 get_bridge()/extras()；直访 _bridge.notify 等必须
        AttributeError（防回归——真桥对象只能经 get_bridge() 拿）。"""
        fake_mod = mock.Mock(spec=["get_bridge", "extras"])
        fake_mod.get_bridge.return_value = bridge
        fake_mod.extras.return_value = {}
        return fake_mod

    def test_alert_sends_high(self):
        fake = mock.MagicMock()
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r = self.pr.alert("电量告急", "只剩 10%")
        self.assertTrue(r["ok"])
        self.assertFalse(r.get("silent"))
        fake.notify.notifyHigh.assert_called_once()

    def test_alert_daily_cap(self):
        t = time.time()
        fake = mock.MagicMock()
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            for i in range(3):
                r = self.pr.alert("提醒%d" % i, "正文%d" % i, now=t)
                self.assertFalse(r.get("silent"))
            # 第 4 次降级
            r4 = self.pr.alert("提醒4", "正文4", now=t)
            self.assertTrue(r4.get("silent"))

    def test_alert_scene_detection(self):
        self.assertTrue(self.pr.is_alert_scene("battery_alert"))
        self.assertTrue(self.pr.is_alert_scene("meeting_soon"))
        self.assertTrue(self.pr.is_alert_scene("security"))
        self.assertFalse(self.pr.is_alert_scene("morning"))
        self.assertFalse(self.pr.is_alert_scene("got_package"))

    def test_empty_text_safe(self):
        r = self.pr.alert("标题", "")
        self.assertFalse(r["ok"])


if __name__ == "__main__":
    unittest.main()


class TestCalendarSync(unittest.TestCase):
    """日历集成（预见数据源）：日历事件 → 前瞻项。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="cal_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("foresight", "proactive", "persona_voice", "situation")):
                del sys.modules[m]
        from pyext import foresight
        self.fs = foresight

    def _fake_module(self, bridge):
        """属性级校验桩：模块上只有 get_bridge()/extras()；直访 _bridge.calendar 等必须
        AttributeError（防回归——真桥对象只能经 get_bridge() 拿）。"""
        fake_mod = mock.Mock(spec=["get_bridge", "extras"])
        fake_mod.get_bridge.return_value = bridge
        fake_mod.extras.return_value = {}
        return fake_mod

    def test_sync_adds_events(self):
        import json as _json
        t = time.time()
        events = [
            {"id": 1, "title": "周会", "dtstart": int((t + 3600) * 1000), "dtend": int((t + 5400) * 1000), "location": "会议室"},
            {"id": 2, "title": "1对1", "dtstart": int((t + 7200) * 1000), "dtend": int((t + 7800) * 1000), "location": ""},
        ]
        fake = mock.MagicMock()
        fake.calendar.imminentEvents.return_value = _json.dumps(events)
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r = self.fs.sync_calendar(now=t, hours=24)
        self.assertTrue(r["ok"])
        self.assertEqual(2, r["added"])
        # 两个前瞻项已建
        self.assertEqual(2, len(self.fs.load()["items"]))

    def test_sync_dedup(self):
        import json as _json
        t = time.time()
        events = [{"id": 1, "title": "周会", "dtstart": int((t + 3600) * 1000), "dtend": 0}]
        fake = mock.MagicMock()
        fake.calendar.imminentEvents.return_value = _json.dumps(events)
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r1 = self.fs.sync_calendar(now=t)
            r2 = self.fs.sync_calendar(now=t)  # 第二次同步
        self.assertEqual(1, r1["added"])
        self.assertEqual(0, r2["added"], "重复事件不重复建")

    def test_sync_skips_all_day(self):
        # imminentEvents 已过滤全天事件；这里验证空结果
        fake = mock.MagicMock()
        fake.calendar.imminentEvents.return_value = "[]"
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r = self.fs.sync_calendar(now=time.time())
        self.assertTrue(r["ok"])
        self.assertEqual(0, r["added"])

    def test_sync_empty_safe(self):
        fake = mock.MagicMock()
        fake.calendar.imminentEvents.return_value = "not json"
        with mock.patch("pyassist._bridge", self._fake_module(fake)):
            r = self.fs.sync_calendar(now=time.time())
        self.assertTrue(r["ok"])
        self.assertEqual(0, r["added"])
