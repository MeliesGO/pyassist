"""读取电量节点。"""
from pyassist import device

def run(inputs, config, ctx):
    b = device.battery()
    return {"level": b.get("level", 0), "charging": b.get("charging", False)}
