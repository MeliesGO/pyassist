# 每日简报 · 手机端（PyAssist Android）
# 链路：cron/手动触发 → 收集本机数据（天气+电量）→ remote.call_file 调电脑生成 PNG 简报卡
#       → 产物自动落「设备管理 → 收件箱」→ 语音播报 + 系统通知
# 建议 cron：0 21 * * *（每晚 9 点）
# @param city str label=城市 default=北京

import time
import requests
from pyassist import intent_extra, notify, device, tts
from pyext import remote, voice, dstore

DEVICE = "My-PC"   # ⚠️ 改成你「设备管理」页里电脑的名字（如 My-PC）

# 触发校验：cron 或手动才干活（也允许 HTTP 调试用）
tr = intent_extra().get("trigger", "")
if tr not in ("schedule", "manual_run", "http"):
    raise SystemExit

city = intent_extra().get("city", "北京")

# ── 1) 收集本机数据 ──
r = requests.get(f"https://wttr.in/{city}?format=j1&lang=zh", timeout=10)
cur = r.json()["current_condition"][0]
temp = cur["temp_C"]
desc = cur.get("lang_zh", [{}])[0].get("value") or cur["weatherDesc"][0]["value"]
batt = device.battery()
data = {
    "city": city,
    "temp": temp,
    "desc": desc,
    "battery": batt["level"],
    "date": time.strftime("%Y-%m-%d %A"),
}
print("本机数据：", data)

# ── 2) 调电脑生成简报卡（产物自动落收件箱 inbox/<设备名>/） ──
resp, files = remote.call_file(
    DEVICE, "daily_brief", f"inbox/{DEVICE}",
    wait=True, timeout=60,
    **{k: str(v) for k, v in data.items()},
)
if resp is None:
    notify(title="每日简报", text=f"「{DEVICE}」不在线，简报生成失败", id=2101)
    raise SystemExit

summary = resp.get("result_text") or f"{city}现在{temp}度，{desc}"
print("电脑响应 status=%s，产物 %d 个：%s" % (resp.get("status"), len(files), files))

# ── 3) 触达：语音播报 + 通知 + 数据页留痕 ──
notify(title="每日简报", text=summary, id=2101)
if not tts.speak(summary):      # 系统 TTS 不可用走网络合成兜底
    voice.say(summary)
dstore.set("最近简报", {"time": time.strftime("%m-%d %H:%M"), "summary": summary, "files": len(files)})
