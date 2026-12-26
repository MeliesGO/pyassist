"""铃声模式节点：静音/震动/响铃（Python→Kotlin，经 pyext.dev）。"""


def _int(v, default=2):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """config.mode: 0=静音 1=震动 2=响铃（下拉 select 存的是字符串，做数字归一）。"""
    from pyext import dev
    mode = _int(config.get("mode", 2), 2)
    if mode not in (0, 1, 2):
        mode = 2
    dev.set_ringer_mode(mode)
    cur = dev.ringer_mode()
    label = {0: "静音", 1: "震动", 2: "响铃"}.get(cur, str(cur))
    ctx.log(f"铃声模式: {label}")
    return {"done": True, "mode": cur, "label": label}
