"""输入文本节点：向当前焦点输入框注入文本（Python→Kotlin，经 pyext.gesture）。
需无障碍授权；一般先用「点击文本」节点点中输入框再调用本节点。
"""


def run(inputs, config, ctx):
    """inputs.text 优先于 config.text（可用 transform 拼内容）。"""
    from pyext import gesture
    text = str(inputs.get("text") or config.get("text", ""))
    if not text:
        ctx.log("输入文本: 内容为空，跳过")
        return {"done": False}
    ok = gesture.input_text(text)
    ctx.log(f"输入文本: {len(text)} 字符 -> {ok}")
    return {"done": bool(ok)}
