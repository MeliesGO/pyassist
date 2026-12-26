"""读取屏幕文字节点（需无障碍权限）。"""
from pyassist import accessibility

def run(inputs, config, ctx):
    lines = accessibility.screen_text()
    if lines is None:
        return {"lines": [], "count": 0, "error": "无障碍未授权"}
    return {"lines": lines, "count": len(lines), "text": "\n".join(lines)}
