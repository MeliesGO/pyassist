# 7 日天气取数（Open-Meteo 免 API Key）→ panel.set 写容器状态（页面经状态推送实时上屏）
# 演示分工：Python 负责网络取数（容器逻辑层 Python 侧）
# 沙箱惯例：import json 要写成 from pyassist import json（codecheck 规则）
import urllib.request

from pyassist import intent_extra, json, panel

# 默认北京（天安门）；runScript 传参可覆盖：PyAssist.runScript('py/weather.py', {lat:'31.23', lon:'121.47'})
extras = intent_extra()
lat = extras.get("lat") or "39.9042"
lon = extras.get("lon") or "116.4074"

url = ("https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s"
       "&daily=weathercode,temperature_2m_max,temperature_2m_min"
       "&timezone=auto&forecast_days=7") % (lat, lon)

with urllib.request.urlopen(url, timeout=20) as resp:
    data = json.load(resp)

daily = data["daily"]
days = []
for i, date in enumerate(daily["time"]):
    days.append({
        "date": date,
        "code": daily["weathercode"][i],
        "max": daily["temperature_2m_max"][i],
        "min": daily["temperature_2m_min"][i],
    })

panel.set("weather_raw", json.dumps({"days": days}, ensure_ascii=False))
print("已拉取 %d 天天气（%s, %s）" % (len(days), lat, lon))
