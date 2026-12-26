"""震动节点。"""
from pyassist import device

def run(inputs, config, ctx):
    ms = int(inputs.get("ms", config.get("ms", 200)))
    device.vibrate(ms)
    return {"vibrated": ms}
