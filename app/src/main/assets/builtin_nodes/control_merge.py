"""并行汇合节点（等待所有分支完成）。"""

def run(inputs, config, ctx):
    # 收集所有输入
    results = {}
    for k, v in inputs.items():
        results[k] = v
    return {"merged": results, "count": len(results)}
