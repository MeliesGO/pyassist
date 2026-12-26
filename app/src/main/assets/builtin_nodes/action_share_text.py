"""分享文本节点：调起系统分享面板（Python→Kotlin，经 pyext.system）。"""


def run(inputs, config, ctx):
    """inputs.text 优先，否则 config.text（可用 transform 拼内容）。"""
    from pyext import system
    text = inputs.get("text") or config.get("text", "")
    if not text:
        ctx.log("分享文本: 内容为空，跳过")
        return {"done": False}
    ok = system.share_text(str(text))
    ctx.log(f"分享文本: {len(str(text))} 字符 -> {ok}")
    return {"done": bool(ok)}
