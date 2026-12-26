"""Switch 多路分支节点。"""

def run(inputs, config, ctx):
    value = inputs.get("value")
    cases = config.get("cases", {})
    default = config.get("default_branch", "default")

    # cases 格式: {"value1": "branch1", "value2": "branch2"}
    if isinstance(cases, str):
        import json
        try:
            cases = json.loads(cases)
        except Exception:
            cases = {}

    branch = cases.get(str(value), default)
    return {"value": value, "branch": branch, "matched": str(value) in cases}
