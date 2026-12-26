"""读取变量节点。"""

def run(inputs, config, ctx):
    name = config.get("var_name", inputs.get("name", "var"))
    value = ctx.get_var(name)
    return {"var_name": name, "value": value}
