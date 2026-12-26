"""滑动屏幕节点：按绝对像素坐标滑动（Python→Kotlin，经 pyext.gesture）。
需无障碍授权；未授权返回 False 不崩。
"""


def _int(v, default=0):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """config: x1,y1,x2,y2（屏幕绝对像素）, duration_ms。"""
    from pyext import gesture
    x1 = _int(config.get("x1", 540))
    y1 = _int(config.get("y1", 1500))
    x2 = _int(config.get("x2", 540))
    y2 = _int(config.get("y2", 600))
    duration = _int(config.get("duration_ms", 300), 300)
    ok = gesture.swipe(x1, y1, x2, y2, duration_ms=duration)
    ctx.log(f"滑动屏幕: ({x1},{y1})->({x2},{y2}) {duration}ms -> {ok}")
    return {"done": bool(ok)}
