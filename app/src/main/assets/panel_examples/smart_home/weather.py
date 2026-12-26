# 智能家居示例 · 天气模拟：custom 卡的状态规则/徽标/进度回流演示
# 真实场景可把 random 换成 wttr.in / 和风天气等请求
import random

import pyassist

weather = random.choice(["sunny", "cloudy", "rain"])
texts = {"sunny": "晴 26°C", "cloudy": "多云 22°C", "rain": "小雨 19°C"}
pyassist.panel.set("weather_state", weather)
pyassist.panel.set("weather_text", texts[weather])
pyassist.panel.set("pm25", "PM2.5 %d" % random.randint(15, 90))
pyassist.panel.set("battery", random.randint(20, 100))
pyassist.panel.log("天气已刷新：%s" % texts[weather])
print("[示例] 天气 -> %s" % texts[weather])
