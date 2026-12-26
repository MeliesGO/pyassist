# notify_forward_pc.py —— 手机通知转发到电脑桌面（人在电脑前不用看手机）
# 触发方式：通知监听 → packages 选要转发的 App（如微信）→ 目标脚本选本脚本
# 前置：设备管理里登记你的电脑（推荐「配对添加」），并把下面 PC_NAME 改成你的设备名
from pyassist import intent_extra
from pyext import remote

PC_NAME = "我的电脑"  # ← 改成设备管理里你电脑的名字

args = intent_extra()
if args.get("trigger") != "notification":
    raise SystemExit

title = (args.get("title") or "").strip()
text = (args.get("text") or "").strip()[:200]
if not title and not text:
    raise SystemExit

# 微信通知补上来源前缀，其他 App 原样转发
if args.get("package") == "com.tencent.mm":
    title = "微信·" + title

ok = remote.push_notify(PC_NAME, title or "PyAssist", text)
print("已转发到电脑" if ok else "转发失败（设备名不对？电脑不在线？）")
