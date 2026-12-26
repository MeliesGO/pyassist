"""数据变量节点：设置/获取工作流变量。"""


def run(inputs, config, ctx):
    """变量操作节点。

    config:
        action: "set" | "get" | "json_parse" | "regex_extract"
        var_name: 变量名（set/get 时使用）
        pattern: 正则表达式（regex_extract 时使用）
    inputs:
        value: 设置的值（set 时使用）
        text: 待处理的文本（json_parse/regex_extract 时使用）
    """
    action = config.get("action", "set")

    if action == "set":
        var_name = config.get("var_name", "var")
        value = inputs.get("value", config.get("value"))
        ctx.set_var(var_name, value)
        return {"var_name": var_name, "value": value, "action": "set"}

    elif action == "get":
        var_name = config.get("var_name", "var")
        value = ctx.get_var(var_name)
        return {"var_name": var_name, "value": value, "action": "get"}

    elif action == "json_parse":
        import json
        text = inputs.get("text", "{}")
        try:
            parsed = json.loads(text) if isinstance(text, str) else text
            return {"parsed": parsed, "action": "json_parse"}
        except json.JSONDecodeError as e:
            return {"error": str(e), "action": "json_parse"}

    elif action == "regex_extract":
        import re
        text = inputs.get("text", "")
        pattern = config.get("pattern", "")
        try:
            match = re.search(pattern, text)
            if match:
                return {"match": match.group(0), "groups": list(match.groups()), "action": "regex_extract"}
            else:
                return {"match": None, "groups": [], "action": "regex_extract"}
        except re.error as e:
            return {"error": str(e), "action": "regex_extract"}

    return {"action": action, "inputs": inputs}
