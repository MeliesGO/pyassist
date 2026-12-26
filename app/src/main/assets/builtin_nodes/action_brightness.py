"""设置亮度节点（Python→Kotlin，经 pyext.dev）。
需要「写入系统设置」权限（App 设置页可跳转授权）；无权限时底层静默不生效。
"""


def _int(v, default=128):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.level 优先，否则 config.level；范围 0-255。"""
    from pyext import dev
    level = _int(inputs.get("level", config.get("level", 128)))
    level = max(0, min(255, level))
    dev.set_brightness(level)
    cur = dev.brightness()
    ctx.log(f"设置亮度: {level}（当前 {cur}）")
    return {"done": True, "brightness": cur}
