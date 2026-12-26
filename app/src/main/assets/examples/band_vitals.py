# band_vitals.py —— 读取小米手环实时心率（标准 BLE 心率服务通道）
# 使用前提：
#   1. 手环已与本机蓝牙配对，且在手环/手机可连接范围内
#   2. 手环处于心率测量状态：手环上打开"心率"开始测量，或在小米运动健康里开启"连续心率监测"
#      ——手环不测量时 0x2A37 特征不会广播数据，脚本会等到超时退出
# 原理说明：小米手环的步数/睡眠等数据走厂商 fdab 加密通道（需小米私有鉴权，读不了）；
#           心率走蓝牙标准 Heart Rate Service（0x180D / 0x2A37），无需鉴权即可订阅。
from pyext import bt
from pyassist import notify, toast

BAND_MAC = "20:25:CC:7B:41:7E"     # 你的手环 MAC；留空 "" 则按 BAND_NAME 模糊搜索
BAND_NAME = "Smart Band 10 Pro"    # 配对列表/扫描结果里的名字片段
HR_SVC = "0000180d-0000-1000-8000-00805f9b34fb"   # Heart Rate Service（标准）
HR_CHAR = "00002a37-0000-1000-8000-00805f9b34fb"  # Heart Rate Measurement（标准，notify）


def find_band_mac():
    """优先用写死的 MAC；否则先从配对列表按名字找，找不到再扫 8 秒。"""
    if BAND_MAC:
        return BAND_MAC
    for d in bt.paired():
        if BAND_NAME in (d.get("name") or ""):
            return d.get("mac")
    for d in bt.scan(8):
        if BAND_NAME in (d.get("name") or ""):
            return d.get("mac")
    return None


def parse_hr(data):
    """解析 0x2A37 Heart Rate Measurement 报文，返回 bpm；数据非法返回 None。"""
    if not data or len(data) < 2:
        return None
    flags = data[0]
    # flags 第 0 位 = 0：心率为 uint8；= 1：uint16 小端
    return data[1] if not (flags & 1) else (data[1] | (data[2] << 8))


def main():
    mac = find_band_mac()
    if not mac:
        toast("没找到手环，确认已配对且在附近")
        return
    print("手环 MAC:", mac)
    raw = bt.wait_notify(mac, HR_SVC, HR_CHAR, timeout=40)
    hr = parse_hr(raw)
    if hr:
        print("心率:", hr, "bpm")
        notify(title="心率", text=f"当前心率 {hr} bpm", id=3001)
    else:
        print("超时未收到心率广播（手环是否在测量心率？）")
        toast("没等到心率数据，请在手环上开始心率测量后再试")


main()
