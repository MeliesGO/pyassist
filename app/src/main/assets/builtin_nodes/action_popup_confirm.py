"""弹窗确认节点：弹确认框阻塞等待（Python→Kotlin，经 pyext.popup）。
返回 confirmed=True/False/None（超时或无权限）。需悬浮窗权限。
"""


def _int(v, default=30):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.title/text 优先于 config；输出 confirmed/answered（False=超时未应答）。"""
    from pyext import popup
    title = str(inputs.get("title") or config.get("title", "确认"))
    text = str(inputs.get("text") or config.get("text", ""))
    timeout = _int(config.get("timeout", 30), 30)
    r = popup.confirm(title, text, timeout=timeout)
    ctx.log(f"弹窗确认: {r}")
    return {"confirmed": bool(r), "answered": r is not None}
