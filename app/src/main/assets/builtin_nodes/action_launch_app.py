"""打开应用节点：按包名拉起 App（Python→Kotlin，经 pyext.system）。"""


def run(inputs, config, ctx):
    """inputs.package 优先，否则 config.package。如 微信=com.tencent.mm"""
    from pyext import system
    pkg = (inputs.get("package") or config.get("package", "")).strip()
    if not pkg:
        ctx.log("打开应用: 包名为空，跳过")
        return {"done": False, "package": ""}
    ok = system.launch(pkg)
    ctx.log(f"打开应用: {pkg} -> {ok}")
    return {"done": bool(ok), "package": pkg}
