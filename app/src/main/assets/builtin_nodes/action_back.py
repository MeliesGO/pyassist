"""返回键节点（需无障碍权限）。"""
from pyassist import accessibility

def run(inputs, config, ctx):
    accessibility.back()
    return {"pressed": True}
