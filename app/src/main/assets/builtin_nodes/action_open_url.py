"""打开链接节点：调起系统浏览器打开 URL（Python→Kotlin，经 pyext.system）。"""


def run(inputs, config, ctx):
    """inputs.url 优先，否则 config.url；可用 transform 模板拼参数。"""
    from pyext import system
    url = (inputs.get("url") or config.get("url", "")).strip()
    if not url:
        ctx.log("打开链接: URL 为空，跳过")
        return {"done": False, "url": ""}
    ok = system.open_url(url)
    ctx.log(f"打开链接: {url} -> {ok}")
    return {"done": bool(ok), "url": url}
