"""设置变量节点。"""

def run(inputs, config, ctx):
    name = config.get("var_name", inputs.get("name", "var"))
    value = inputs.get("value")
    ctx.set_var(name, value)
    ctx.log(f"设置变量 {name} = {value}")
    return {"var_name": name, "value": value}
