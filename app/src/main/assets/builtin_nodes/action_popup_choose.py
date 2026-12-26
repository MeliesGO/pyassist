"""弹窗选择节点：弹单选列表阻塞等待（Python→Kotlin，经 pyext.popup）。
取消/超时返回 index=-1。需悬浮窗权限。
"""


def _int(v, default=60):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """选项来源：inputs.options（list 或逗号分隔字符串）优先，否则 config.options（逗号分隔）。
    输出 index（0 起，-1=取消）/text（选中项文本）/cancelled。"""
    from pyext import popup
    raw = inputs.get("options", config.get("options", ""))
    if isinstance(raw, str):
        options = [s.strip() for s in raw.split(",") if s.strip()]
    else:
        options = [str(o) for o in (raw or [])]
    if not options:
        ctx.log("弹窗选择: 选项为空，跳过")
        return {"index": -1, "text": "", "cancelled": True}
    title = str(config.get("title", "请选择"))
    timeout = _int(config.get("timeout", 60), 60)
    idx = popup.choose(title, options, timeout=timeout)
    ctx.log(f"弹窗选择: index={idx}")
    return {
        "index": idx,
        "text": options[idx] if 0 <= idx < len(options) else "",
        "cancelled": idx < 0,
    }
