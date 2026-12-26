"""文本构建节点（通用）。"""

def run(inputs, config, ctx):
    # 收集所有输入
    data = {}
    for key, value in inputs.items():
        if value is not None:
            data[key] = value

    is_group = str(data.get("is_group", "false")).lower() in ("true", "1", "yes")
    is_call = str(data.get("is_call", "false")).lower() in ("true", "1", "yes")

    # 选择模板
    template = config.get("template", "")
    ctx.log(f"text_builder: template='{template}', is_group={is_group}, is_call={is_call}")
    ctx.log(f"text_builder: config keys={list(config.keys())}")
    ctx.log(f"text_builder: private_template='{config.get('private_template', '')}'")

    if is_call and config.get("call_template"):
        template = config["call_template"]
    elif is_group and config.get("group_template"):
        template = config["group_template"]
    elif not is_group and config.get("private_template"):
        template = config["private_template"]

    ctx.log(f"text_builder: selected template='{template}'")

    if not template:
        if is_call:
            template = "来自{app_name}，{sender}发起通话"
        elif is_group:
            template = "来自{group_name}，{sender}说：{content}"
        else:
            template = "来自{app_name}，{sender}说：{content}"
        ctx.log(f"text_builder: using default template='{template}'")

    try:
        text = template.format(**data)
        ctx.log(f"text_builder: result='{text}'")
    except KeyError as e:
        ctx.log(f"text_builder: KeyError {e}")
        text = template
    except Exception as e:
        ctx.log(f"text_builder: error {e}")
        text = template

    max_len = int(config.get("max_length", 200))
    if len(text) > max_len:
        text = text[:max_len - 3] + "..."

    return {"text": text, "length": len(text)}
