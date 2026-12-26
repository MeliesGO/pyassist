# device_report.py —— 设备状态日报：电池/Wi-Fi/音量/亮度快照（建议 cron：0 8 * * *）
# 数据页「设备状态」里随时能看到最近一次快照
from pyassist import device, notify
from pyext import dev, media, dstore
import datetime

b = device.battery()
w, h = dev.screen_size()
report = {
    "time": datetime.datetime.now().strftime("%m-%d %H:%M"),
    "battery": f"{b['level']}%" + ("（充电中）" if b["charging"] else ""),
    "wifi": dev.wifi_ssid() or "未连接",
    "volume": f"{media.get_volume()}/{media.get_max_volume()}",
    "brightness": dev.brightness(),
    "screen": f"{w}x{h}",
}
dstore.set("设备状态", report)
notify(title="设备日报", text=f"电量 {report['battery']}，Wi-Fi {report['wifi']}", id=3006)
