# test_lunar.py —— 农历定时（lunar_helper + cron_helper lunar: 分流）契约用例。
# 锚点取自官方公开日历（春节/端午/中秋为国务院放假通知与国家历法），守护 LUNAR_INFO 表数据：
# 表抄错一个 hex 就会撞红。host 纯标准库可跑。
import os
import sys
import tempfile
import unittest
from datetime import date

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import lunar_helper  # noqa: E402


class TestLunarToSolar(unittest.TestCase):
    """官方历法锚点：农历 → 公历。"""

    def test_spring_festival(self):
        # 正月初一（春节）
        self.assertEqual(date(2024, 2, 10), date(*lunar_helper.lunar_to_solar(2024, 1, 1)))
        self.assertEqual(date(2025, 1, 29), date(*lunar_helper.lunar_to_solar(2025, 1, 1)))
        self.assertEqual(date(2026, 2, 17), date(*lunar_helper.lunar_to_solar(2026, 1, 1)))
        self.assertEqual(date(2023, 1, 22), date(*lunar_helper.lunar_to_solar(2023, 1, 1)))

    def test_dragon_boat(self):
        # 五月初五（端午）
        self.assertEqual(date(2026, 6, 19), date(*lunar_helper.lunar_to_solar(2026, 5, 5)))
        self.assertEqual(date(2025, 5, 31), date(*lunar_helper.lunar_to_solar(2025, 5, 5)))
        self.assertEqual(date(2024, 6, 10), date(*lunar_helper.lunar_to_solar(2024, 5, 5)))

    def test_mid_autumn(self):
        # 八月十五（中秋）
        self.assertEqual(date(2026, 9, 25), date(*lunar_helper.lunar_to_solar(2026, 8, 15)))
        self.assertEqual(date(2025, 10, 6), date(*lunar_helper.lunar_to_solar(2025, 8, 15)))
        self.assertEqual(date(2023, 9, 29), date(*lunar_helper.lunar_to_solar(2023, 8, 15)))

    def test_chuxi_lunar_dec29(self):
        # 2026 年除夕为腊月廿九（2/16，官方通知口径）→ 2025 农历腊月是小月
        self.assertEqual(date(2026, 2, 16), date(*lunar_helper.lunar_to_solar(2025, 12, 29)))

    def test_lunar_eighth_day_of_twelfth(self):
        # 腊月初八（腊八节）2026-01-26（自洽锚点：腊月初一=2026-01-19，除夕 2/16=腊月廿九）
        self.assertEqual(date(2026, 1, 26), date(*lunar_helper.lunar_to_solar(2025, 12, 8)))

    def test_invalid_day_returns_none(self):
        # 2025 年农历腊月是小月（除夕 2/16 = 腊月廿九）→ 腊月三十不存在
        self.assertIsNone(lunar_helper.lunar_to_solar(2025, 12, 30))

    def test_out_of_range(self):
        self.assertIsNone(lunar_helper.lunar_to_solar(1899, 1, 1))
        self.assertIsNone(lunar_helper.lunar_to_solar(2026, 13, 1))


class TestExpr(unittest.TestCase):
    """表达式解析（lunar: 后缀部分）。"""

    def test_valid(self):
        self.assertEqual((8, 15, 9, 0), lunar_helper.parse_expr("8-15"))
        self.assertEqual((1, 1, 7, 30), lunar_helper.parse_expr("1-1 7:30"))
        self.assertEqual((12, 29, 23, 59), lunar_helper.parse_expr("12-29 23:59"))

    def test_invalid(self):
        for expr in ("", "abc", "13-1", "0-5", "8-31", "8-15 24:00", "8-15 9:60", "8-15 9"):
            self.assertIsNone(lunar_helper.parse_expr(expr), expr)

    def test_validate(self):
        self.assertTrue(lunar_helper.validate("8-15"))
        self.assertFalse(lunar_helper.validate("8-31"))


class TestNextRun(unittest.TestCase):
    """next_run 语义：本地时区下、基准之后的首个农历月日时刻。"""

    def test_future_same_year(self):
        # 2026 年内：下一个农历八月十五 = 2026-09-25 09:00 本地时区（UTC+8 → epoch 1790298000）
        base = 1767225600.0  # 2026-01-01 00:00 UTC
        got = lunar_helper.next_run("8-15 09:00", base)
        self.assertEqual(1790298000.0, float(got) / 1000.0)

    def test_rolls_to_next_year(self):
        # 2026-10-05 之后再看农历正月初一 → 2027 年春节当天 09:00
        base = 1780627200.0  # 2026-10-05 00:00 UTC
        got = lunar_helper.next_run("1-1 09:00", base)
        import time as _t
        lt = _t.localtime(float(got) / 1000.0)
        self.assertEqual(2027, lt.tm_year)
        self.assertEqual(9, lt.tm_hour)
        self.assertGreater(float(got) / 1000.0, base)

    def test_skips_missing_day(self):
        # 农历 1-30 在 2026 年不存在（正月小）：从 2026-02-20 起算 → 顺延 2027 年正月的 1-30 或下一年存在者
        got = lunar_helper.next_run("1-30 09:00", 1771641600.0)  # 2026-02-21
        self.assertGreater(got, 1771641600 * 1000)


class TestCronHelperDispatch(unittest.TestCase):
    """cron_helper 的 lunar: 前缀分流（host 无 croniter 也能跑 lunar 分支）。"""

    def test_validate_dispatch(self):
        import cron_helper
        self.assertTrue(cron_helper.validate("lunar:8-15"))
        self.assertFalse(cron_helper.validate("lunar:8-31"))
        self.assertFalse(cron_helper.validate("lunar: garbage"))

    def test_next_run_dispatch(self):
        import cron_helper
        base = 1767225600.0  # 2026-01-01
        got = cron_helper.next_run("lunar:8-15 09:00", base)
        self.assertEqual(1790298000.0, float(got) / 1000.0)


if __name__ == "__main__":
    unittest.main()
