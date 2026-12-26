# clip_collector.py —— 把分享来的内容追加到收集箱（数据页「收集箱」可查）
# 触发方式：系统分享菜单 → PyAssist → 选本脚本
from pyassist import intent_extra, toast
from pyext import dstore
import datetime

args = intent_extra()
text = args.get("text", "").strip()
if text:
    dstore.append("收集箱", {
        "time": f"{datetime.datetime.now():%m-%d %H:%M}",
        "text": text
    })
    toast("已存入收集箱")
else:
    toast("没有拿到内容")
