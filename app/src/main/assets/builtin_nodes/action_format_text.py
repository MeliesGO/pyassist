"""文本格式化节点（模板替换）。"""

def run(inputs, config, ctx):
    template = config.get("template", inputs.get("template", ""))
    if not template:
        template = str(inputs.get("text", ""))

    # 替换 {{key}} 占位符
    import re
    def replacer(m):
        key = m.group(1).strip()
        val = inputs.get(key)
        if val is None:
            val = ctx.get_var(key, m.group(0))
        return str(val) if val is not None else m.group(0)

    result = re.sub(r"\{\{(\w+)\}\}", replacer, template)
    return {"text": result}
