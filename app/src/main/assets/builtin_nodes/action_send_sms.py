"""发送短信节点（Python→Kotlin，经 pyext.comm）。
需 SEND_SMS 运行时权限（App 设置页「扩展权限」申请）。
"""


def run(inputs, config, ctx):
    """inputs.phone/text 优先于 config。返回 result="ok" 或错误/权限串。"""
    from pyext import comm
    phone = str(inputs.get("phone") or config.get("phone", "")).strip()
    text = str(inputs.get("text") or config.get("text", ""))
    if not phone or not text:
        ctx.log("发送短信: 号码或内容为空，跳过")
        return {"sent": False, "result": "empty"}
    result = comm.send_sms(phone, text)
    ok = result == "ok"
    ctx.log(f"发送短信 -> {phone}: {result}")
    return {"sent": ok, "result": str(result)}
