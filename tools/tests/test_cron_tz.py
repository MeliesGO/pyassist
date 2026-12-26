# test_cron_tz.py —— cron/lunar 下次触发计算的时区契约用例。
# 背景（真机事故 2026-09）：:py 进程本地时区恒 UTC（Android 容器无 TZ），croniter/mktime 按
# UTC 墙钟计算，东八区用户的定时任务整体偏晚 8 小时（早 8 点任务 16 点触发）。
# 修复 = Kotlin 侧恒传 tz_offset_sec（TimeZone.getDefault() 偏移），Python 用 tz-aware 计算。
# 本文件守护：传了 tz_offset_sec 时结果必须落在设备墙钟时刻，与进程时区无关。
import os
import sys
import tempfile
import unittest
from datetime import datetime, timezone, timedelta

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import cron_helper  # noqa: E402
import lunar_helper  # noqa: E402

CN8 = 8 * 3600  # 东八区偏移秒


def _wall(ms, offset_sec):
    """epoch 毫秒 → 指定偏移下的墙钟 datetime（断言用）。"""
    return datetime.fromtimestamp(ms / 1000, tz=timezone(timedelta(seconds=offset_sec)))


class TestCronTzOffset(unittest.TestCase):
    """cron_helper.next_run 第三参 tz_offset_sec（无 croniter 的 host 自动跳过）。"""

    def setUp(self):
        if cron_helper.croniter is None:
            self.skipTest("host 无 croniter（设备 Chaquopy 必有）")

    def test_daily_8am_lands_on_8am_cn(self):
        # 基准：2026-09-15 12:00 UTC（东八区 20:00）→ 下一个「0 8 * * *」应为东八区 2026-09-16 08:00
        base = datetime(2026, 9, 15, 12, 0, tzinfo=timezone.utc).timestamp()
        ms = cron_helper.next_run("0 8 * * *", base, CN8)
        wall = _wall(ms, CN8)
        self.assertEqual((2026, 9, 16, 8, 0), (wall.year, wall.month, wall.day, wall.hour, wall.minute))

    def test_late_night_cron_not_next_day(self):
        # 「0 22 * * *」：东八区 2026-09-15 21:00 → 当天 22:00（UTC 视角是 14:00，隔日错位即此坑）
        base = datetime(2026, 9, 15, 13, 0, tzinfo=timezone.utc).timestamp()  # 东八区 21:00
        ms = cron_helper.next_run("0 22 * * *", base, CN8)
        wall = _wall(ms, CN8)
        self.assertEqual((2026, 9, 15, 22, 0), (wall.year, wall.month, wall.day, wall.hour, wall.minute))

    def test_weekly_cron_keeps_weekday(self):
        # 「0 20 * * 0」周日 20:00：东八区 2026-09-15（周二）→ 2026-09-20 周日 20:00
        base = datetime(2026, 9, 15, 4, 0, tzinfo=timezone.utc).timestamp()  # 东八区 12:00
        ms = cron_helper.next_run("0 20 * * 0", base, CN8)
        wall = _wall(ms, CN8)
        self.assertEqual(6, wall.weekday())  # 周日
        self.assertEqual((20, 0), (wall.hour, wall.minute))

    def test_legacy_two_arg_path_unchanged(self):
        # 旧两参调用（不传时区）仍可用（进程时区语义，host=Asia/Shanghai 或 UTC 皆合法）
        ms = cron_helper.next_run("0 8 * * *", 0)
        self.assertGreater(ms, 0)


class TestLunarTzOffset(unittest.TestCase):
    """lunar_helper.next_run 时区修复（纯标准库，host 必跑）。"""

    def test_mid_autumn_9am_cn(self):
        # 中秋 2026 = 公历 2026-09-25；东八区 2026-09-01 00:00 → 2026-09-25 09:00（东八区墙钟）
        base = datetime(2026, 8, 31, 16, 0, tzinfo=timezone.utc).timestamp()  # 东八区 09-01 00:00
        ms = lunar_helper.next_run("8-15 09:00", base, CN8)
        wall = _wall(ms, CN8)
        self.assertEqual((2026, 9, 25, 9, 0), (wall.year, wall.month, wall.day, wall.hour, wall.minute))

    def test_default_9am_and_utc_process_independence(self):
        # 不传 HH:MM 缺省 09:00；同一 base 在不同进程时区下结果必须一致（时区无关性）
        base = datetime(2026, 8, 31, 16, 0, tzinfo=timezone.utc).timestamp()
        ms1 = lunar_helper.next_run("8-15", base, CN8)
        old_tz = os.environ.get("TZ")
        try:
            os.environ["TZ"] = "America/New_York"
            import time as _t
            _t.tzset()
            ms2 = lunar_helper.next_run("8-15", base, CN8)
        finally:
            if old_tz is None:
                os.environ.pop("TZ", None)
            else:
                os.environ["TZ"] = old_tz
            _t.tzset()
        self.assertEqual(ms1, ms2)
        self.assertEqual(9, _wall(ms1, CN8).hour)

    def test_lunar_via_cron_helper_dispatch(self):
        # cron_helper 的 lunar: 分流必须把 tz_offset_sec 透传下去
        base = datetime(2026, 8, 31, 16, 0, tzinfo=timezone.utc).timestamp()
        ms = cron_helper.next_run("lunar:8-15 09:00", base, CN8)
        wall = _wall(ms, CN8)
        self.assertEqual((2026, 9, 25, 9, 0), (wall.year, wall.month, wall.day, wall.hour, wall.minute))

    def test_legacy_path_still_works(self):
        # 旧两参调用不回崩（进程时区语义，host 可跑）
        self.assertGreater(lunar_helper.next_run("8-15 09:00", 0), 0)


if __name__ == "__main__":
    unittest.main()
