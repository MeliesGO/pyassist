"""读取剪贴板节点。"""
from pyassist import clipboard

def run(inputs, config, ctx):
    text = clipboard.get()
    return {"text": text or ""}
