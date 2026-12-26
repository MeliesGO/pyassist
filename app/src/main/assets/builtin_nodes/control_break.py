"""循环中断节点。"""

def run(inputs, config, ctx):
    reason = inputs.get("reason", config.get("reason", "用户中断"))
    ctx.log(f"循环中断: {reason}")
    return {"break": True, "reason": reason}
