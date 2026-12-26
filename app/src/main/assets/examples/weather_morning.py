# weather_morning.py —— 早 7 点播报天气（数据源：wttr.in 免费接口）
# 建议 cron：0 7 * * *
import requests
from pyassist import tts, notify
from pyext import dstore

city = "Beijing"   # 改成你的城市
r = requests.get(f"https://wttr.in/{city}?format=j1", timeout=10)
cur = r.json()["current_condition"][0]
temp, desc = cur["temp_C"], cur["weatherDesc"][0]["value"]
msg = f"早上好，现在 {temp} 度，{desc}"
notify(title="早安播报", text=msg)
if not tts.speak(msg):        # 系统 TTS 引擎不可用时，走网络合成发声
    from pyext import voice
    voice.say(msg)
# 数据页「数据」tab 可随时查看最近一次天气
dstore.set("今日天气", {"city": city, "temp": temp, "desc": desc})
