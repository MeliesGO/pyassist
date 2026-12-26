"""拨打电话节点：直接拨出电话（Python→Kotlin，经 pyext.comm）。
需 CALL_PHONE 运行时权限（App 设置页「扩展权限」申请）。注意：直接拨号，慎用。
"""


def run(inputs, config, ctx):
    """inputs.phone 优先于 config.phone。返回 result="ok" 或错误/权限串。"""
    from pyext import comm
    phone = str(inputs.get("phone") or config.get("phone", "")).strip()
    if not phone:
        ctx.log("拨打电话: 号码为空，跳过")
        return {"called": False, "result": "empty"}
    result = comm.call(phone)
    ok = result == "ok"
    ctx.log(f"拨打电话 -> {phone}: {result}")
    return {"called": ok, "result": str(result)}
