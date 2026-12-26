"""日志输出节点。"""

def run(inputs, config, ctx):
    message = str(inputs.get("message", inputs.get("text", "")))
    level = config.get("level", "info")
    ctx.log(f"[{level.upper()}] {message}")
    return {"logged": True, "message": message}
