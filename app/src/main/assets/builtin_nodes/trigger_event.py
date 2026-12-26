"""事件触发节点（画布入口标记）。
工作流由「触发器面板」里绑定的系统事件触发器唤起（充电/屏幕/耳机/网络等）。
输出触发上下文（event/transport 等由引擎从 _trigger_extras 注入，脚本不执行）。
"""


def run(inputs, config, ctx):
    """引擎对 type=trigger 节点直接短路输出，本函数仅为契约占位。"""
    extras = ctx.get_var("_trigger_extras", {})
    if isinstance(extras, dict):
        return {
            "trigger": True,
            "extras": extras,
            "event": extras.get("event", ""),
            "transport": extras.get("transport", ""),
        }
    return {"trigger": True, "extras": {}, "event": "", "transport": ""}
