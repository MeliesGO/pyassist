# standup_reminder.py —— 久坐提醒：工作时间每小时提醒活动（建议 cron：0 9-19 * * *）
from pyassist import notify, tts
from pyext import dstore
import datetime

today = f"{datetime.date.today():%m-%d}"
rec = dstore.get("久坐提醒", {})
# 跨天重新计数
count = rec.get("count", 0) + 1 if rec.get("date") == today else 1
dstore.set("久坐提醒", {"date": today, "count": count})
notify(title="久坐提醒", text=f"第 {count} 次提醒：起来倒杯水，活动 5 分钟", id=3005)
if not tts.speak("起来活动一下"):   # 系统 TTS 引擎不可用时，走网络合成发声
    from pyext import voice
    voice.say("起来活动一下")
