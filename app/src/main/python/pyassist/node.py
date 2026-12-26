"""pyassist.node —— 节点注册装饰器。

用法：
    from pyassist import node

    @node.register(name="天气查询", category="网络")
    def fetch_weather(city: str) -> dict:
        ...
"""
from node_registry import register, get_registry, get_manifests_json, get_func
