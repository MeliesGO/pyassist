"""正则提取节点。"""
import re

def run(inputs, config, ctx):
    text = str(inputs.get("text", ""))
    pattern = config.get("pattern", inputs.get("pattern", ""))
    if not pattern:
        return {"match": None, "groups": [], "error": "未指定正则表达式"}
    try:
        m = re.search(pattern, text)
        if m:
            return {"match": m.group(0), "groups": list(m.groups()), "found": True}
        return {"match": None, "groups": [], "found": False}
    except re.error as e:
        return {"match": None, "groups": [], "error": str(e)}
