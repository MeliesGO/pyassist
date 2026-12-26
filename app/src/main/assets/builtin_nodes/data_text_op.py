"""文本操作节点：拼接/截取/替换/大小写。"""

def run(inputs, config, ctx):
    text = str(inputs.get("text", ""))
    op = config.get("op", "concat")
    arg = inputs.get("arg", config.get("arg", ""))

    if op == "concat":
        result = text + str(arg)
    elif op == "slice":
        start = int(config.get("start", 0))
        end = int(config.get("end", len(text)))
        result = text[start:end]
    elif op == "replace":
        old = str(config.get("old", ""))
        new = str(config.get("new", ""))
        result = text.replace(old, new)
    elif op == "upper":
        result = text.upper()
    elif op == "lower":
        result = text.lower()
    elif op == "strip":
        result = text.strip()
    elif op == "split":
        sep = str(config.get("sep", ","))
        result = text.split(sep)
    elif op == "len":
        result = len(text)
    elif op == "contains":
        result = str(arg) in text
    elif op == "startswith":
        result = text.startswith(str(arg))
    elif op == "endswith":
        result = text.endswith(str(arg))
    else:
        result = text

    return {"result": result, "length": len(str(result))}
