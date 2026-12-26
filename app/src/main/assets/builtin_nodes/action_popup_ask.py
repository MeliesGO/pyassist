"""弹窗输入节点：弹输入框阻塞等待用户输入（Python→Kotlin，经 pyext.popup）。
取消/超时返回 cancelled=True。需悬浮窗权限。
"""


def _int(v, default=60):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def _bool(v, default=False):
    """配置布尔兼容：面板写字符串 "true"/"false"。"""
    if v is None:
        return default
    if isinstance(v, bool):
        return v
    return str(v).strip().lower() in ("true", "1", "yes", "on")


def run(inputs, config, ctx):
    """config: title/hint/default/timeout/numeric（数字键盘）。输出 answer/cancelled。"""
    from pyext import popup
    title = str(config.get("title", "请输入"))
    hint = str(config.get("hint", ""))
    default = str(config.get("default", ""))
    timeout = _int(config.get("timeout", 60), 60)
    numeric = _bool(config.get("numeric"), False)
    ans = popup.ask(title, hint=hint, default=default, timeout=timeout, numeric=numeric)
    ctx.log(f"弹窗输入: {'取消/超时' if ans is None else '获得输入'}")
    return {"answer": ans if ans is not None else "", "cancelled": ans is None}
