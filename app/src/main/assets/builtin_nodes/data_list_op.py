"""列表操作节点。"""

def run(inputs, config, ctx):
    lst = inputs.get("list", inputs.get("items", []))
    if not isinstance(lst, list):
        lst = [lst]
    op = config.get("op", "length")
    item = inputs.get("item")

    if op == "length":
        result = len(lst)
    elif op == "append":
        lst = lst + [item]
        result = lst
    elif op == "prepend":
        lst = [item] + lst
        result = lst
    elif op == "contains":
        result = item in lst
    elif op == "index":
        try:
            result = lst.index(item)
        except ValueError:
            result = -1
    elif op == "reverse":
        result = list(reversed(lst))
    elif op == "sort":
        try:
            result = sorted(lst)
        except TypeError:
            result = lst
    elif op == "unique":
        result = list(dict.fromkeys(lst))
    elif op == "join":
        sep = str(config.get("sep", ","))
        result = sep.join(str(x) for x in lst)
    elif op == "first":
        result = lst[0] if lst else None
    elif op == "last":
        result = lst[-1] if lst else None
    elif op == "slice":
        start = int(config.get("start", 0))
        end = int(config.get("end", len(lst)))
        result = lst[start:end]
    elif op == "flatten":
        result = []
        for x in lst:
            if isinstance(x, list):
                result.extend(x)
            else:
                result.append(x)
    elif op == "map_str":
        result = [str(x) for x in lst]
    elif op == "map_int":
        result = [int(x) for x in lst]
    else:
        result = lst

    return {"result": result, "length": len(result) if isinstance(result, list) else 1}
