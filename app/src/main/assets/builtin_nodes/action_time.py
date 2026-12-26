"""获取当前时间节点。"""
import time
import datetime

def run(inputs, config, ctx):
    fmt = config.get("format", "%Y-%m-%d %H:%M:%S")
    now = datetime.datetime.now()
    return {
        "timestamp": int(time.time() * 1000),
        "datetime": now.strftime(fmt),
        "year": now.year,
        "month": now.month,
        "day": now.day,
        "hour": now.hour,
        "minute": now.minute,
        "second": now.second,
        "weekday": now.weekday()
    }
