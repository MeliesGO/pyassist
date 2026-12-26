"""音量调节节点：调高/调低/设定音量（Python→Kotlin，经 pyext.media）。"""


def _int(v, default=0):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """config.op: up / down / set；config.value: set 时的目标音量（缺省用 inputs.value）。"""
    from pyext import media
    op = config.get("op", "up")
    if op == "down":
        media.volume_down()
    elif op == "set":
        target = _int(inputs.get("value", config.get("value", 0)))
        media.set_volume(target)
    else:
        media.volume_up()
        op = "up"
    cur = media.get_volume()
    mx = media.get_max_volume()
    ctx.log(f"音量调节({op}): 当前 {cur}/{mx}")
    return {"done": True, "op": op, "volume": cur, "max_volume": mx}
