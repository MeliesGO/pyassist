"""全局操作节点：回桌面/最近任务/下拉通知栏/快捷设置/锁屏（Python→Kotlin，经 pyext.system）。
home/recents/notifications/quick_settings/lock_screen 依赖无障碍全局动作（需无障碍授权）。
"""


def run(inputs, config, ctx):
    """config.op: home / recents / notifications / quick_settings / lock_screen"""
    from pyext import system
    op = config.get("op", "home")
    ops = {
        "home": system.home,
        "recents": system.recents,
        "notifications": system.notifications,
        "quick_settings": system.quick_settings,
        "lock_screen": system.lock_screen,
    }
    fn = ops.get(op)
    if fn is None:
        ctx.log(f"未知全局操作: {op}，按 home 处理")
        fn = system.home
        op = "home"
    ok = fn()
    ctx.log(f"全局操作: {op} -> {ok}")
    return {"done": bool(ok), "op": op}
