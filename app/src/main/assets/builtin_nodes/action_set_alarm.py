"""设置闹钟节点：创建系统闹钟（Python→Kotlin，经 pyext.system）。"""


def _int(v, default=0):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.hour/minute/label 优先于 config；hour 0-23，minute 0-59。"""
    from pyext import system
    hour = _int(inputs.get("hour", config.get("hour", 8)))
    minute = _int(inputs.get("minute", config.get("minute", 0)))
    label = str(inputs.get("label") or config.get("label", ""))
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        ctx.log(f"设置闹钟: 时间非法 {hour}:{minute}，跳过")
        return {"done": False}
    ok = system.set_alarm(hour, minute, label)
    ctx.log(f"设置闹钟: {hour:02d}:{minute:02d} {label} -> {ok}")
    return {"done": bool(ok), "hour": hour, "minute": minute}
