"""分享触发节点（画布入口标记）。
工作流由系统分享菜单唤起（在 App 内把脚本/工作流加入分享入口）。
输出分享内容（type=text 时 text 为分享文本；type=image 时 path 为图片路径，引擎注入，脚本不执行）。
"""


def run(inputs, config, ctx):
    """引擎对 type=trigger 节点直接短路输出，本函数仅为契约占位。"""
    extras = ctx.get_var("_trigger_extras", {})
    if isinstance(extras, dict):
        return {
            "trigger": True,
            "extras": extras,
            "type": extras.get("type", ""),
            "text": extras.get("text", ""),
            "path": extras.get("path", ""),
        }
    return {"trigger": True, "extras": {}, "type": "", "text": "", "path": ""}
