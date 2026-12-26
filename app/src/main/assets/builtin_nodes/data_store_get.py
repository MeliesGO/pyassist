"""持久化读取节点：读全局 KV 存储（pyext.store，跨运行保留）。"""


def run(inputs, config, ctx):
    """inputs.key 优先于 config.key；config.default 缺省值。输出 value/found。"""
    from pyext import store
    key = str(inputs.get("key") or config.get("key", "")).strip()
    if not key:
        ctx.log("持久化读取: key 为空，跳过")
        return {"value": None, "found": False}
    default = config.get("default")
    sentinel = object()
    value = store.get(key, sentinel)
    found = value is not sentinel
    if not found:
        value = default
    ctx.log(f"持久化读取: {key} -> {'命中' if found else '缺省'}")
    return {"value": value, "found": found}
