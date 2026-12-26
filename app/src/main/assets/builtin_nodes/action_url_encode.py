"""URL 编码/解码节点。"""
import urllib.parse

def run(inputs, config, ctx):
    text = str(inputs.get("text", ""))
    op = config.get("op", "encode")

    if op == "encode":
        result = urllib.parse.quote(text, safe="")
    elif op == "decode":
        result = urllib.parse.unquote(text)
    elif op == "encode_plus":
        result = urllib.parse.quote_plus(text)
    elif op == "decode_plus":
        result = urllib.parse.unquote_plus(text)
    else:
        result = text

    return {"result": result}
