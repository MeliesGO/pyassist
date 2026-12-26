# 智能家居示例 · 灯控模拟：演示面板卡片绑定与状态回流
# 面板触发时 extras 带 action/value；pyassist.panel.set/get 读写状态快照供卡片回显
import pyassist

extras = pyassist.intent_extra()
action = extras.get("action", "toggle")
value = extras.get("value", "")

if action in ("toggle", "on", "off"):
    if value == "":
        # 非面板触发（无 binding 绝对值）兜底：按上次状态翻转
        cur = pyassist.panel.get("light_desk", "false")
        value = "false" if cur == "true" else "true"
    # 面板触发时 value 是 UI 算好的绝对值，直接应用（勿再翻转，否则双重取反）
    pyassist.panel.set("light_desk", value)
    pyassist.panel.log("台灯已%s" % ("打开" if value == "true" else "关闭"))
    print("[示例] 台灯 -> %s" % value)
elif action == "brightness":
    pyassist.panel.set("light_bright", value)
    pyassist.panel.log("亮度调整为 %s%%" % value)
    print("[示例] 亮度 -> %s%%" % value)
elif action == "mode":
    pyassist.panel.set("light_mode", value)
    pyassist.panel.log("色温切换为 %s" % value)
    print("[示例] 色温 -> %s" % value)
else:
    print("[示例] 未知 action:", action)
