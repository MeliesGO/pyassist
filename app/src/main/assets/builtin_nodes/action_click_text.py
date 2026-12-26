"""点击文本节点：按文本找界面节点并点其中心（Python→Kotlin，经 pyext.a11y）。
需无障碍授权；未授权 clicked=False 不崩。可选等待出现（config.timeout 秒）。
"""


def _int(v, default=0):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.text 优先于 config.text；config.timeout>0 时轮询等待文本出现再点。"""
    from pyext import a11y
    text = str(inputs.get("text") or config.get("text", "")).strip()
    if not text:
        ctx.log("点击文本: 文本为空，跳过")
        return {"clicked": False}
    timeout = _int(config.get("timeout", 0))
    if timeout > 0:
        node = a11y.wait_text(text, timeout=timeout)
        if node is None:
            ctx.log(f"点击文本: 等待 {timeout}s 未出现「{text}」")
            return {"clicked": False}
    ok = a11y.click_text(text)
    ctx.log(f"点击文本「{text}」-> {ok}")
    return {"clicked": bool(ok)}
