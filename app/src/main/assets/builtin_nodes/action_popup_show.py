"""弹窗展示节点：在任何 App 上方弹卡片（Python→Kotlin，经 pyext.popup）。
需悬浮窗权限（App 设置页可开）；无权限返回 shown=False 不崩。
"""


def _int(v, default=5):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.title/text 优先于 config；config.timeout 秒自动关（0=常驻）。"""
    from pyext import popup
    title = str(inputs.get("title") or config.get("title", "PyAssist"))
    text = str(inputs.get("text") or config.get("text", ""))
    timeout = _int(config.get("timeout", 5), 5)
    ok = popup.show(title, text, timeout=timeout)
    ctx.log(f"弹窗展示: {title} / {text[:30]} -> {ok}")
    return {"shown": ok}
