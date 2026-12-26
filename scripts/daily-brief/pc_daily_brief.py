# 每日简报 · 电脑端（PyAssist-Desktop）
# 被手机 remote.call_file 调用：收手机传来的天气/电量数据 → Pillow 生成 PNG 简报卡
# → result.image 登记产物（随响应回传手机，≤256KB 内联 base64）+ result.text 给播报文案
# 部署要求：① 包管理安装 pillow  ② 「对外暴露」别名设为 daily_brief
# @param city str label=城市 required
# @param temp str label=温度 required
# @param desc str label=天气描述 required
# @param battery str label=手机电量 required
# @param date str label=日期

import time
from pyassist import intent_extra, result

ex = intent_extra()
city = ex.get("city", "未知城市")
temp = ex.get("temp", "-")
desc = ex.get("desc", "-")
battery = ex.get("battery", "-")
date = ex.get("date", time.strftime("%Y-%m-%d"))

from PIL import Image, ImageDraw, ImageFont

W, H = 800, 480
BG = (24, 26, 32)


def load_font(size):
    """依次尝试 Linux 常见中文字体，找不到回退 PIL 默认字体（中文会变方块，仅兜底）。"""
    for p in (
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
        "/usr/share/fonts/truetype/arphic/uming.ttc",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    ):
        try:
            return ImageFont.truetype(p, size)
        except Exception:
            continue
    return ImageFont.load_default()


f_date = load_font(30)
f_big = load_font(110)
f_title = load_font(46)
f_small = load_font(28)

img = Image.new("RGB", (W, H), BG)
d = ImageDraw.Draw(img)
# 顶部点缀条
d.rectangle([0, 0, W, 6], fill=(255, 200, 90))

d.text((40, 36), f"{city} · {date}", fill=(170, 180, 195), font=f_date)
d.text((40, 90), f"{temp}°", fill=(255, 200, 90), font=f_big)
d.text((300, 150), desc, fill=(235, 235, 235), font=f_title)
d.line([(40, 260), (W - 40, 260)], fill=(60, 64, 72), width=2)
d.text((40, 290), f"手机电量 {battery}%", fill=(120, 200, 255), font=f_small)
d.text((40, 350), "PyAssist 双端每日简报", fill=(110, 115, 125), font=f_small)
d.text((40, 400), "手机采集 → 电脑生成 → 回传播报", fill=(80, 84, 92), font=f_small)

out = "daily_brief.png"
img.save(out)

summary = f"{city}现在{temp}度，{desc}；手机电量{battery}%。"
result.image(out)      # 产物回传：手机侧 remote.call_file 自动落收件箱
result.text(summary)   # 响应 result_text：手机侧直接拿去语音播报
print("简报卡已生成:", out)
