# pickup_code.py —— 快递通知里提取取件码，弹窗展示并可一键复制
import re
from pyassist import intent_extra, notify
from pyext import dstore, popup

args = intent_extra()
text = f"{args.get('title','')} {args.get('text','')}"
m = re.search(r"(?:取件码|提货码|取货码)[:：]?\s*([A-Za-z0-9-]{4,12})", text)
if m:
    code = m.group(1)
    dstore.append("取件记录", {"code": code, "from": args.get("package", "")})   # 数据页可查历史
    # 常驻弹窗 + 一键复制（取完件点一下）；无悬浮窗权限时降级为通知
    ok = popup.show("📦 取件码", code, timeout=0,
                    buttons=[("复制", "copy", code), ("关闭", "dismiss", "")])
    if not ok:
        notify(title="📦 取件码", text=code, id=2001)
