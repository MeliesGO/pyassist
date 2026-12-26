# charge_full_alarm.py —— 充电到 95% 提醒拔电（事件 power_connected 触发）
# 说明：脚本最长运行 5 分钟，到点没充满就静默退出（下次插上电再算）
import time
from pyassist import intent_extra, notify, device
from pyext import dstore

if intent_extra().get("event") != "power_connected":
    raise SystemExit

TARGET = 95
deadline = time.time() + 270   # 留 30s 余量，别撞 5 分钟超时
while time.time() < deadline:
    b = device.battery()
    if not b["charging"]:
        break                  # 中途拔电，直接结束
    if b["level"] >= TARGET:
        notify(title="🔋 电量已满", text=f"当前 {b['level']}%，可以拔充电器了", id=3004)
        dstore.set("最近充满", {"level": b["level"], "time": time.strftime("%m-%d %H:%M")})
        break
    time.sleep(30)
