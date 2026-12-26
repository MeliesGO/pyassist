"""持久化写入节点：全局 KV 存储，跨运行保留（pyext.store，存 workspace/pyext_store.json）。
与「设置变量」的区别：变量只在本次运行内有效，本节点写入后下次运行/下次开机仍在。
"""


def run(inputs, config, ctx):
    """inputs.key/value 优先于 config。value 需 JSON 可序列化。"""
    from pyext import store
    key = str(inputs.get("key") or config.get("key", "")).strip()
    if not key:
        ctx.log("持久化写入: key 为空，跳过")
        return {"saved": False}
    value = inputs.get("value", config.get("value"))
    store.set(key, value)
    ctx.log(f"持久化写入: {key} = {str(value)[:50]}")
    return {"saved": True, "key": key, "value": value}
