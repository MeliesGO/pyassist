# cron_helper.py —— cron 表达式校验与下次触发时间计算（Kotlin 侧 NextRunCalculator 经 :py 进程调用）
# "lunar:" 前缀 = 农历定时（lunar_helper），协议零改动（cron 字符串原样过 MSG_CRON_EVAL）。
try:  # host 测试环境可能无 croniter；设备 Chaquopy 必有——只影响 host 跑非 lunar 分支
    from croniter import croniter
except ImportError:  # pragma: no cover
    croniter = None

import time


def next_run(cron_expr, from_ts=None, tz_offset_sec=None):
    """Kotlin→Python：返回下次触发的 epoch 毫秒。from_ts 为秒级 epoch，缺省/0 表示当前时间。

    tz_offset_sec：设备本地时区相对 UTC 的偏移秒数（东八区=28800）。
    ⚠️ Android 容器内 Python 进程本地时区恒为 UTC（无 TZ 环境变量），不传此参时 croniter 按
    UTC 墙钟计算，东八区用户会整体偏晚 8 小时（真机事故 2026-09：早 8 点任务 16 点才触发）。
    Kotlin 侧自 2026-09 起恒传设备偏移（TimeZone.getDefault()）；None 仅兼容旧调用/host 测试。
    """
    if cron_expr.startswith("lunar:"):
        import lunar_helper
        return lunar_helper.next_run(cron_expr[len("lunar:"):], from_ts, tz_offset_sec)
    base = from_ts or time.time()
    if tz_offset_sec is None:
        return int(croniter(cron_expr, base).get_next() * 1000)
    from datetime import datetime, timezone, timedelta
    tz = timezone(timedelta(seconds=int(tz_offset_sec)))
    base_dt = datetime.fromtimestamp(base, tz=tz)
    # tz-aware base：croniter 保留时区计算墙钟，.timestamp() 还原真实 epoch
    return int(croniter(cron_expr, base_dt).get_next(datetime).timestamp() * 1000)


def validate(cron_expr):
    """Kotlin→Python：校验 cron 表达式是否合法。"""
    if cron_expr.startswith("lunar:"):
        import lunar_helper
        return lunar_helper.validate(cron_expr[len("lunar:"):])
    return croniter.is_valid(cron_expr) if hasattr(croniter, "is_valid") else _try(cron_expr)


def _try(expr):
    try:
        croniter(expr)
        return True
    except Exception:
        return False
