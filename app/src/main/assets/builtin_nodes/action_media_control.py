"""媒体控制节点：播放/暂停、下一首、上一首（Python→Kotlin，经 pyext.media）。
注意：播放控制需要通知监听授权（读取媒体会话）。
"""


def run(inputs, config, ctx):
    """config.op: play_pause / next / previous"""
    op = config.get("op", "play_pause")
    from pyext import media
    if op == "next":
        media.next()
    elif op == "previous":
        media.previous()
    else:
        media.play_pause()
        op = "play_pause"
    ctx.log(f"媒体控制: {op}")
    return {"done": True, "op": op}
