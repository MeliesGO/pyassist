"""并行开始节点（标记并行分支起点）。"""

def run(inputs, config, ctx):
    return {"trigger": True, "parallel": True}
