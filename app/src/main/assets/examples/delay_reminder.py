# delay_reminder.py —— 一键延时提醒：磁贴/快捷方式/悬浮球触发，弹窗问你要几分钟后提醒
# 演示弹窗输入（popup.ask）的交互玩法：脚本运行中向用户要参数
# 注意：脚本最长运行 5 分钟，所以延时限 1-4 分钟
from pyext import popup, voice
import time

mins = popup.ask("延时提醒", "几分钟后提醒你？（1-4 分钟）", default="3", timeout=60)
if mins is None:
    raise SystemExit                      # 用户取消
try:
    m = max(1, min(4, int(float(mins))))
except ValueError:
    popup.show("延时提醒", f"没看懂「{mins}」，请输入数字", timeout=3)
    raise SystemExit

popup.show("已设定", f"{m} 分钟后提醒你", timeout=2)
time.sleep(m * 60)
voice.say(f"时间到，你设的 {m} 分钟到了")
popup.show("⏰ 时间到", f"你设的 {m} 分钟到了", timeout=0,
           buttons=[("知道了", "dismiss", "")])
