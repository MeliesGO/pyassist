"""当前前台应用节点：读取前台 App 包名（Python→Kotlin，经 pyext.system）。
依赖无障碍授权，未授权返回空串。
"""


def run(inputs, config, ctx):
    """无输入；输出 package（前台包名，空串=未授权/读不到）。"""
    from pyext import system
    pkg = system.current_app() or ""
    ctx.log(f"当前前台应用: {pkg or '（未知）'}")
    return {"package": pkg, "found": bool(pkg)}
