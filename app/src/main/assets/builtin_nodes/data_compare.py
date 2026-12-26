"""比较判断节点。"""

def run(inputs, config, ctx):
    a = inputs.get("a")
    b = inputs.get("b")
    op = config.get("op", "eq")

    try:
        if op == "eq":
            result = a == b
        elif op == "ne":
            result = a != b
        elif op == "gt":
            result = float(a) > float(b)
        elif op == "gte":
            result = float(a) >= float(b)
        elif op == "lt":
            result = float(a) < float(b)
        elif op == "lte":
            result = float(a) <= float(b)
        elif op == "contains":
            result = str(b) in str(a)
        elif op == "empty":
            result = not a or a == "" or a == [] or a == {}
        elif op == "not_empty":
            result = bool(a) and a != "" and a != [] and a != {}
        elif op == "is_true":
            result = bool(a)
        elif op == "is_false":
            result = not bool(a)
        elif op == "in":
            result = a in b if isinstance(b, (list, str, dict)) else False
        elif op == "not_in":
            result = a not in b if isinstance(b, (list, str, dict)) else True
        else:
            result = a == b
    except Exception:
        result = False

    return {"result": result}
