"""JSON 序列化节点。"""
import json

def run(inputs, config, ctx):
    obj = inputs.get("value", inputs.get("obj"))
    indent = config.get("indent", 0)
    try:
        text = json.dumps(obj, ensure_ascii=False, indent=indent or None)
        return {"text": text, "ok": True}
    except Exception as e:
        return {"text": "", "ok": False, "error": str(e)}
