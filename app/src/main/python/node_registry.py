"""节点注册系统：@node.register 装饰器 + 元数据自动推导。

用户用法：
    from pyassist import node

    @node.register(name="天气查询", category="网络")
    def fetch_weather(city: str) -> dict:
        ...

系统自动从函数签名推导输入/输出端口类型，生成完整 manifest JSON。
"""
import inspect
import json
import typing

_registry = {}

# Python 类型 → 端口类型字符串映射
_TYPE_MAP = {
    str: "string", int: "int", float: "float", bool: "boolean",
    dict: "dict", list: "list", bytes: "bytes", type(None): "any",
}


def _python_type_to_port(annotation):
    """把 Python 类型注解转成端口类型字符串。"""
    if annotation is inspect.Parameter.empty:
        return "any"
    origin = getattr(annotation, "__origin__", None)
    if origin is dict:
        return "dict"
    if origin is list:
        return "list"
    return _TYPE_MAP.get(annotation, "any")


def _infer_ports(func):
    """从函数签名推导输入端口列表。"""
    sig = inspect.signature(func)
    inputs = []
    for name, param in sig.parameters.items():
        port = {
            "id": name,
            "label": name,
            "type": _python_type_to_port(param.annotation),
            "required": param.default is inspect.Parameter.empty,
        }
        if param.default is not inspect.Parameter.empty:
            port["default"] = param.default
        inputs.append(port)
    return inputs


def _infer_outputs(func):
    """从返回类型注解推导输出端口（仅支持 dict 返回值的键级推导）。"""
    hints = typing.get_type_hints(func) if hasattr(func, "__annotations__") else {}
    ret = hints.get("return")
    if ret is None or ret is type(None):
        return [{"id": "result", "label": "结果", "type": "any"}]
    origin = getattr(ret, "__origin__", None)
    if origin is dict:
        return [{"id": "result", "label": "结果", "type": "dict"}]
    return [{"id": "result", "label": "结果", "type": _python_type_to_port(ret)}]


def register(name, category="通用", description="", node_type="action",
             permissions=None, dependencies=None, version="1.0.0", author="user",
             hide=None):
    """装饰器：注册一个节点函数。

    Args:
        name: 节点显示名
        category: 分类（如 "网络"、"AI/视觉"、"系统"）
        description: 描述（默认取函数 docstring）
        node_type: "action" | "trigger" | "control" | "data"
        permissions: 需要的权限列表
        dependencies: pip 依赖列表
        version: 版本号
        author: 作者
        hide: 要从输入端口隐藏的参数名列表

    Returns:
        装饰器函数
    """
    hide_set = set(hide or [])

    def decorator(func):
        inputs = [p for p in _infer_ports(func) if p["id"] not in hide_set]
        outputs = _infer_outputs(func)
        manifest = {
            "id": f"node_{func.__name__}",
            "name": name,
            "category": category,
            "description": description or (func.__doc__ or "").strip().split("\n")[0],
            "version": version,
            "author": author,
            "nodeType": node_type,
            "permissions": permissions or [],
            "dependencies": dependencies or [],
            "ports": {"inputs": inputs, "outputs": outputs},
            "config": {"fields": []},
        }
        _registry[func.__name__] = {
            "func": func,
            "manifest": manifest,
        }
        return func
    return decorator


def get_registry():
    """返回完整注册表（Kotlin 侧通过 Chaquopy 调用）。"""
    return _registry


def get_manifests_json():
    """返回所有注册节点的 manifest JSON 字符串（Kotlin 侧调用）。"""
    return json.dumps([v["manifest"] for v in _registry.values()], ensure_ascii=False)


def get_func(name):
    """按函数名获取已注册的节点函数。"""
    entry = _registry.get(name)
    return entry["func"] if entry else None
