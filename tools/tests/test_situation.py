# test_situation.py —— 情境状态机（感官篇 S0）契约测试。
# 事件→标签变更 / 深夜窗口 / 快照 / context_line。
import json
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


def _setup(tmp):
    os.environ["HOME"] = tmp


class TestSituation(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="situation_")
        _setup(self.tmp)
        import importlib
        import sys
        # 独立加载，避免跨用例状态串味
        for m in list(sys.modules):
            if m.endswith("situation"):
                del sys.modules[m]
        from pyext import situation
        self.sit = situation

    def test_event_add_and_drop(self):
        r = self.sit.on_event("power_connected", now=1000.0)
        self.assertIn("charging", r["added"])
        self.assertTrue(self.sit.has("charging"))
        r2 = self.sit.on_event("power_disconnected", now=1100.0)
        self.assertIn("charging", r2["dropped"])
        self.assertFalse(self.sit.has("charging"))

    def test_geofence_home_drops_away(self):
        self.sit.on_event("geofence_away", now=1000.0)
        self.assertTrue(self.sit.has("away"))
        self.sit.on_event("geofence_home", now=2000.0)
        self.assertTrue(self.sit.has("at_home"))
        self.assertFalse(self.sit.has("away"))

    def test_battery_level_threshold(self):
        self.sit.on_event("battery_level", value="15", now=1000.0)
        self.assertTrue(self.sit.has("battery_low"))
        self.sit.on_event("battery_level", value="80", now=2000.0)
        self.assertFalse(self.sit.has("battery_low"))

    def test_transient_signal(self):
        self.sit.on_event("notify_package", value="取件码 123", now=1000.0)
        self.assertTrue(self.sit.has("got_package"))
        snap = self.sit.snapshot(now=1500.0)
        self.assertEqual("取件码 123", snap["got_package"]["signal"])

    def test_unknown_event_noop(self):
        r = self.sit.on_event("nonexistent_event", now=1000.0)
        self.assertEqual([], r["added"])
        self.assertEqual([], r["dropped"])

    def test_ensure_late_night_window(self):
        # 23:40 → 深夜
        t = time.mktime((2026, 9, 26, 23, 40, 0, 0, 0, 0))
        self.assertTrue(self.sit.ensure_late_night(now=t))
        self.assertTrue(self.sit.has("late_night"))
        # 14:00 → 非深夜
        t2 = time.mktime((2026, 9, 26, 14, 0, 0, 0, 0, 0))
        self.assertFalse(self.sit.ensure_late_night(now=t2))

    def test_snapshot_dur(self):
        self.sit.on_event("screen_on", now=1000.0)
        snap = self.sit.snapshot(now=1500.0)
        self.assertEqual(500, snap["screen_on"]["dur"])

    def test_context_line_prio(self):
        self.sit.on_event("geofence_home", now=1000.0)
        self.sit.on_event("power_connected", now=1000.0)
        line = self.sit.context_line(now=1100.0)
        self.assertIn("在家", line)
        self.assertIn("充电", line)

    def test_context_line_empty(self):
        self.assertEqual("", self.sit.context_line())

    def test_clear_transient(self):
        self.sit.on_event("notify_package", now=1000.0)
        self.assertTrue(self.sit.clear("got_package"))
        self.assertFalse(self.sit.has("got_package"))

    def test_state_persists(self):
        self.sit.on_event("screen_on", now=1000.0)
        # 重新 load 能读到
        self.assertIn("screen_on", self.sit.active_labels())


if __name__ == "__main__":
    unittest.main()
