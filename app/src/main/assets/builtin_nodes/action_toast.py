"""显示 Toast 短提示节点。"""
from pyassist import toast as _toast

def run(inputs, config, ctx):
    text = inputs.get("text", "")
    _toast(text)
    return {"shown": True}
