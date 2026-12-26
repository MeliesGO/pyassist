"""模拟点击节点（需无障碍权限）。"""
from pyassist import accessibility

def run(inputs, config, ctx):
    x = int(inputs.get("x", 0))
    y = int(inputs.get("y", 0))
    result = accessibility.click(x, y)
    return {"clicked": bool(result), "x": x, "y": y}
