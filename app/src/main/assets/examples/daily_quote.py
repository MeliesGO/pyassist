# daily_quote.py —— 每日一句：早 9 点推送一言（数据源：hitokoto.cn 免费接口）
# 建议 cron：0 9 * * *
import requests
from pyassist import notify
from pyext import dstore
import datetime

r = requests.get("https://v1.hitokoto.cn/", timeout=10)
j = r.json()
author = j.get("from_who") or j.get("from") or ""
text = f"{j['hitokoto']} ——{author}"
notify(title="每日一句", text=text, id=3003)
# 数据页保留历史，随时回翻
dstore.append("每日一句", {"date": f"{datetime.date.today():%m-%d}", "text": text})
