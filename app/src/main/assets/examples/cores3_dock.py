# cores3_dock.py —— CoreS3 桌面搭子联动：BLE 对时 + 通知转发到板子屏幕
#
# 配套固件：firmware/cores3_deskpet（时钟/桌面宠物小P/番茄钟/通知卡片）
#
# 用法：
#   1. 对时：挂 cron 触发器（建议 */30 * * * *），或手动运行一次
#   2. 通知转发：挂「通知监听」触发器，应用选微信（com.tencent.mm），来消息即上板子屏幕
#
# BLE 协议（NUS 风格）：T|<epoch> 对时；N|<标题>|<正文> 通知卡片
import time

from pyassist import intent_extra
from pyext import bt

SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
DOCK_NAME = "CoreS3-Dock"
DOCK_MAC = "24:EC:4A:36:E3:51"   # 广播里没找到名字时的兜底地址（换成你的板子 MAC）


def _find_dock():
    """先按广播名扫，扫不到用兜底 MAC 直连。"""
    for d in bt.scan(timeout=6):
        if d.get("name") == DOCK_NAME:
            return d.get("mac")
    return DOCK_MAC


def _send(line, mac):
    """带一次重试的分包写入（长文本自动拆 '#i/n|' 帧；BLE 偶发连接失败属正常现象）。"""
    if bt.write_chunked(mac, SVC, RX, line):
        return True
    time.sleep(1)
    return bt.write_chunked(mac, SVC, RX, line)


def _clean(s, limit):
    """协议消毒：| 是分隔符要换掉，换行压平，超长截断。"""
    s = (s or "").replace("|", "/").replace("\n", " ").strip()
    return s[:limit]


def main():
    extras = intent_extra() or {}
    title = _clean(extras.get("title"), 30)
    text = _clean(extras.get("text"), 120)   # 长文本走分包，板子侧显示时再截断
    pkg = extras.get("package") or ""
    mac = _find_dock()
    print("dock mac:", mac)

    if title or text:
        # 通知分支：标题加应用来源前缀（微信·张三）
        app = "微信" if pkg == "com.tencent.mm" else ""
        if app and not title.startswith(app):
            title = app + "·" + title
        ok = _send("N|%s|%s" % (title, text), mac)
        print("通知转发", "成功" if ok else "失败", ":", title)
    else:
        # 对时分支
        ok = _send("T|%d" % int(time.time()), mac)
        print("对时", "成功" if ok else "失败")


main()
