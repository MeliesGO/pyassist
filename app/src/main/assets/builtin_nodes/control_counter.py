"""计数器节点。"""

def run(inputs, config, ctx):
    var_name = config.get("var_name", "counter")
    op = config.get("op", "increment")
    step = int(inputs.get("step", config.get("step", 1)))
    limit = int(config.get("limit", 0))

    current = ctx.get_var(var_name, 0)
    if not isinstance(current, (int, float)):
        current = 0

    if op == "increment":
        current += step
    elif op == "decrement":
        current -= step
    elif op == "reset":
        current = 0
    elif op == "set":
        current = step

    ctx.set_var(var_name, current)

    reached = limit > 0 and current >= limit
    return {"value": current, "reached_limit": reached}
