"""JSON 解析节点。"""
import json

def run(inputs, config, ctx):
    text = inputs.get("text", "{}")
    try:
        parsed = json.loads(text) if isinstance(text, str) else text
        return {"parsed": parsed, "ok": True}
    except json.JSONDecodeError as e:
        return {"parsed": None, "ok": False, "error": str(e)}
