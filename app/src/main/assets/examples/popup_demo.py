# popup_demo.py —— 全局弹窗示例：脚本在任何 App 上方弹卡片展示信息
# 需要悬浮窗权限（设置页"悬浮球"行可开）
from pyext import popup

ok = popup.show(
    "PyAssist 提醒",
    "这是一条来自脚本的全局弹窗\n6 秒后自动关闭，点卡片也可立即关闭",
    timeout=6
)
print("弹窗已展示" if ok else "没有悬浮窗权限，去设置页开一下")
