"""字典操作节点。"""

def run(inputs, config, ctx):
    d = inputs.get("dict", inputs.get("obj", {}))
    if not isinstance(d, dict):
        d = {}
    op = config.get("op", "get")
    key = inputs.get("key", config.get("key", ""))
    value = inputs.get("value")

    if op == "get":
        result = d.get(key, config.get("default"))
    elif op == "set":
        d[key] = value
        result = d
    elif op == "delete":
        d.pop(key, None)
        result = d
    elif op == "keys":
        result = list(d.keys())
    elif op == "values":
        result = list(d.values())
    elif op == "items":
        result = [[k, v] for k, v in d.items()]
    elif op == "merge":
        other = inputs.get("other", {})
        if isinstance(other, dict):
            result = {**d, **other}
        else:
            result = d
    elif op == "has_key":
        result = key in d
    elif op == "length":
        result = len(d)
    elif op == "to_json":
        import json
        result = json.dumps(d, ensure_ascii=False)
    else:
        result = d

    return {"result": result, "dict": d}
