# lunar_helper.py —— 农历日期 → 公历换算与农历定时下次触发计算（纯标准库，host 可测）。
# 由 cron_helper 在 cron 表达式带 "lunar:" 前缀时分流调用（Kotlin→Python 经 MSG_CRON_EVAL，
# 协议零改动：cron 字符串原样传递）。
#
# 表达式语法（cron 字段）：lunar:<月>-<日>[ HH:MM]，如 lunar:8-15 09:00（八月十五早上九点）。
# 月份一律按"平月"编号（闰月年份时，八月十五仍指平八月十五）——⚠️ 文档外决策：忽略闰月重号，
# 日常表达（生日/传统节日）均指平月；缺省时间 09:00。
#
# LUNAR_INFO 为 1900-2100 年农历压缩表（公开经典数据，每年 16bit：
# bit15..bit4 = 月1..12 大小（1=30天）；bit0..3 = 闰月月号（0=无）；bit16 = 闰月大小）。
# 准确性由 tools/tests/test_lunar.py 的官方日历锚点守护（春节/端午/中秋多组）。

LUNAR_INFO = [
    0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2,  # 1900-1909
    0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977,  # 1910-1919
    0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970,  # 1920-1929
    0x06566, 0x0d4a0, 0x0ea50, 0x06e95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950,  # 1930-1939
    0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557,  # 1940-1949
    0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0,  # 1950-1959
    0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0,  # 1960-1969
    0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6,  # 1970-1979
    0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570,  # 1980-1989
    0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x055c0, 0x0ab60, 0x096d5, 0x092e0,  # 1990-1999
    0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5,  # 2000-2009
    0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930,  # 2010-2019
    0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530,  # 2020-2029
    0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45,  # 2030-2039
    0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0,  # 2040-2049
    0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06b20, 0x1a6c4, 0x0aae0,  # 2050-2059
    0x0a2e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4,  # 2060-2069
    0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0,  # 2070-2079
    0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160,  # 2080-2089
    0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252,  # 2090-2099
    0x0d520,  # 2100
]

import re
import time

_EPOCH_BASE = (1900, 1, 31)  # 农历 1900 年正月初一对应的公历日
EXPR_RE = re.compile(r"^(\d{1,2})-(\d{1,2})(?:\s+(\d{1,2}):(\d{2}))?$")


def leap_month(year):
    """该年闰月月号（0=无闰月）。"""
    return LUNAR_INFO[year - 1900] & 0xF


def month_days(year, month):
    """农历 year 年平 month 月的天数（29/30）。"""
    return 30 if LUNAR_INFO[year - 1900] & (0x10000 >> month) else 29


def _leap_days(year):
    """闰月天数（无闰月为 0）。"""
    if leap_month(year) == 0:
        return 0
    return 30 if LUNAR_INFO[year - 1900] & 0x10000 else 29


def lunar_to_solar(year, month, day):
    """农历(平月编号) → 公历 (y, m, d)。月/日无对应（如八月只有 29 天却传 30）返回 None。"""
    if not (1900 <= year <= 2100) or not (1 <= month <= 12) or not (1 <= day <= 30):
        return None
    if day > month_days(year, month):
        return None
    import datetime
    # 与基准日（农历 1900 年正月初一 = 公历 1900-01-31）的天数差
    offset = 0
    for y in range(1900, year):
        days = sum(month_days(y, m) for m in range(1, 13)) + _leap_days(y)
        offset += days
    for m in range(1, month):
        offset += month_days(year, m)
        if m == leap_month(year):
            offset += _leap_days(year)  # 闰月在目标月之前：平月编号下需额外跨过闰月
    base = datetime.date(*_EPOCH_BASE)
    return (base + datetime.timedelta(days=offset + day - 1)).timetuple()[:3]


def parse_expr(expr):
    """解析 "M-D[ HH:MM]"；非法返回 None。缺省时间 09:00。"""
    m = EXPR_RE.match((expr or "").strip())
    if not m:
        return None
    month, day = int(m.group(1)), int(m.group(2))
    hh = int(m.group(3)) if m.group(3) else 9
    mm = int(m.group(4)) if m.group(4) else 0
    if not (1 <= month <= 12 and 1 <= day <= 30 and 0 <= hh <= 23 and 0 <= mm <= 59):
        return None
    return month, day, hh, mm


def next_run(expr, from_ts=None, tz_offset_sec=None):
    """下一个农历月日时刻的 epoch 毫秒；不存在（表内无此月日组合的年份顺延）。

    tz_offset_sec：设备本地时区偏移秒（东八区=28800），语义与必要性同 cron_helper.next_run
    （进程内 localtime/mktime 恒按 UTC，不传则东八区偏晚 8 小时）。
    """
    parsed = parse_expr(expr)
    if not parsed:
        return -1
    month, day, hh, mm = parsed
    base = from_ts or time.time()
    if tz_offset_sec is None:
        lt = time.localtime(base)
        for yy in (lt.tm_year, lt.tm_year + 1, lt.tm_year + 2):
            solar = lunar_to_solar(yy, month, day)
            if solar is None:
                continue  # 该年无此日（小月无三十等）：顺延下一年
            target = time.mktime((solar[0], solar[1], solar[2], hh, mm, 0, 0, 0, -1))
            if target > base:
                return int(target * 1000)
        return -1
    import datetime
    tz = datetime.timezone(datetime.timedelta(seconds=int(tz_offset_sec)))
    cur_year = datetime.datetime.fromtimestamp(base, tz=tz).year
    for yy in (cur_year, cur_year + 1, cur_year + 2):
        solar = lunar_to_solar(yy, month, day)
        if solar is None:
            continue
        target = datetime.datetime(solar[0], solar[1], solar[2], hh, mm, tzinfo=tz).timestamp()
        if target > base:
            return int(target * 1000)
    return -1


def validate(expr):
    """lunar: 后缀表达式的合法性（范围校验，不查表）。"""
    return parse_expr(expr) is not None
