# headset_music.py —— 戴上耳机自动续播音乐（有线 + 蓝牙耳机都支持）
# 触发器配置：事件类型选「耳机插入（有线）」或「蓝牙设备连接」（建议两个都配上）
# 原理：向最近的媒体会话（QQ音乐/网易云等）发播放键
from pyassist import intent_extra, toast
from pyext import media

args = intent_extra()
event = args.get("event")

# 蓝牙通道会带设备名/MAC，建议改成你自己耳机的 MAC 过滤（手环连上也会触发！）
# if event == "bt_device_connected" and args.get("mac") != "40:72:18:D1:E8:63":
#     raise SystemExit   # 不是你的耳机，直接退出

if event in ("headset_plug", "bt_device_connected"):
    print(f"耳机接入：{args.get('name', '有线耳机')}")
    ok = media.play_pause()
    toast("已为你续播 🎵" if ok else "没有可控制的媒体会话")
