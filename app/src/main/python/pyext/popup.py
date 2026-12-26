# popup.py —— 全局弹窗：脚本在任何 App 上方弹卡片展示信息（需悬浮窗权限，设置页"悬浮球"行可开）
#
# 用法：
#   from pyext import popup
#   popup.show("标题", "正文内容", timeout=5)   # 5 秒自动关；0=常驻直到点卡片关闭
#   popup.show("📦 取件码", "A1234", timeout=0,
#              buttons=[("复制", "copy", "A1234"), ("关闭", "dismiss", "")])
#   popup.dismiss()                              # 立即关闭
#
# 按钮动作（点击后弹窗自动关闭）：
#   ("显示文本", "copy", "要复制的文本")             → 复制到剪贴板并 Toast 确认
#   ("显示文本", "run",   "脚本id"[, {参数dict}])   → 后台运行该脚本（extras 带 trigger=popup + 参数）
#   ("显示文本", "dismiss", "")                     → 仅关闭弹窗
import json

from pyassist import _bridge


def show(title, text, timeout=5, buttons=None):
    """
    弹一张全局卡片（屏幕上缘居中，不抢下层 App 的焦点）。
    buttons：可选，(label, action, arg) 或 (label, "run", arg, extras) 三元/四元组列表。
    无悬浮窗权限返回 False。
    """
    actions = json.dumps(
        [
            {
                "label": b[0],
                "action": b[1],
                "arg": str(b[2]),
                "extras": b[3] if len(b) > 3 else {},
            }
            for b in (buttons or [])
        ],
        ensure_ascii=False,
    )
    return bool(_bridge.get_bridge().popup.show(str(title), str(text), int(timeout), actions))


def ask(title, hint="", default="", timeout=60, numeric=False):
    """
    弹输入框并阻塞等待用户输入。numeric=True 弹数字键盘（金额/分钟等场景）。
    返回用户输入的文本；用户点取消或超时返回 None。脚本因此能在运行中和用户双向交互。
    """
    return _bridge.get_bridge().popup.ask(str(title), str(hint), str(default), int(timeout), bool(numeric))


def confirm(title, text, timeout=30, ok="确定", cancel="取消"):
    """
    弹确认框并阻塞等待。返回 True（确定）/ False（取消）/ None（超时或无权限）。
    """
    r = _bridge.get_bridge().popup.confirm(str(title), str(text), int(timeout), str(ok), str(cancel))
    if r is None:
        return None
    return r == "ok"


def confirm_allow_all(title, text, timeout=30, ok="允许一次", ok_all="本次任务都允许", cancel="拒绝"):
    """
    三态确认框（agent mid 级危险工具用）并阻塞等待。
    返回原始态字符串："ok"（允许一次）/ "ok_all"（本次任务都允许）/ "cancel"（拒绝）/
    None（超时或无权限）。
    旧桥没有 confirmAllowAll 方法时回落两态 confirm（永不返回 "ok_all"）。
    """
    p = _bridge.get_bridge().popup
    fn = getattr(p, "confirmAllowAll", None)
    if fn is None:
        r = p.confirm(str(title), str(text), int(timeout), str(ok), str(cancel))
        if r is None:
            return None
        return "ok" if r == "ok" else "cancel"
    return fn(str(title), str(text), int(timeout), str(ok), str(ok_all), str(cancel))


def choose(title, options, timeout=60):
    """
    弹单选列表并阻塞等待。options 是字符串列表。
    返回选中项的下标（0 起）；取消/超时/无权限返回 -1。
    """
    return int(_bridge.get_bridge().popup.choose(str(title), json.dumps([str(o) for o in options], ensure_ascii=False), int(timeout)))


def update(title="", text=""):
    """原位更新当前展示中的卡片（空串表示不更新该项）；无卡片在显示时无效果。"""
    _bridge.get_bridge().popup.update(str(title), str(text))


def dismiss():
    """立即关闭当前弹窗（同一时间只有一张卡片，再次 show 也会替换旧的）。"""
    _bridge.get_bridge().popup.dismiss()
