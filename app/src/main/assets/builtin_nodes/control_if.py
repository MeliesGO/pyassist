"""IF 分支控制节点：根据条件走不同分支。"""


def run(inputs, config, ctx):
    """IF 节点执行函数。

    inputs:
        value: 待判断的值（可选，也可用 config.condition）
    config:
        condition: 条件表达式（字符串）或布尔值
    返回:
        {"condition": bool, "branch": "true" | "false"}
    """
    value = inputs.get("value")
    condition = config.get("condition")

    # 如果有 condition 配置，优先使用
    if condition is not None:
        if isinstance(condition, bool):
            result = condition
        elif isinstance(condition, str):
            # 简单条件求值
            try:
                safe_builtins = {"True": True, "False": False, "None": None, "bool": bool}
                result = bool(eval(condition, {"__builtins__": safe_builtins}, {"value": value}))
            except Exception:
                result = bool(value)
        else:
            result = bool(condition)
    else:
        result = bool(value)

    return {
        "condition": result,
        "branch": "true" if result else "false"
    }
