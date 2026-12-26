"""Base64 编码/解码节点。"""
import base64

def run(inputs, config, ctx):
    text = inputs.get("text", "")
    op = config.get("op", "encode")

    if op == "encode":
        if isinstance(text, str):
            text = text.encode("utf-8")
        result = base64.b64encode(text).decode("ascii")
    elif op == "decode":
        result = base64.b64decode(text).decode("utf-8")
    else:
        result = text

    return {"result": result}
