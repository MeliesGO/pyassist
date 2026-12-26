"""写入剪贴板节点。"""
from pyassist import clipboard

def run(inputs, config, ctx):
    text = inputs.get("text", "")
    clipboard.set(str(text))
    return {"set": True}
