"""ForEach 循环控制节点：遍历列表执行循环体。"""


def run(inputs, config, ctx):
    """ForEach 节点执行函数（由 workflow_runner.py 特殊处理）。

    inputs:
        items: 待遍历的列表
    config:
        items: 静态列表（可选，inputs.items 优先）
    返回:
        {"items_count": int, "results": list}
    """
    items = inputs.get("items", config.get("items", []))
    if not isinstance(items, list):
        items = [items]

    return {
        "items_count": len(items),
        "items": items
    }
