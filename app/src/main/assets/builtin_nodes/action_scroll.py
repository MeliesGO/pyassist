"""滚动翻页节点：屏幕中央上/下滑动一屏（Python→Kotlin，经 pyext.gesture）。
需无障碍授权；未授权返回 False 不崩。
"""


def run(inputs, config, ctx):
    """config.direction: down（向上翻，看下方内容）/ up（向下翻）。"""
    from pyext import gesture
    direction = config.get("direction", "down")
    if direction == "up":
        ok = gesture.scroll_up()
    else:
        ok = gesture.scroll_down()
        direction = "down"
    ctx.log(f"滚动翻页({direction}) -> {ok}")
    return {"done": bool(ok), "direction": direction}
