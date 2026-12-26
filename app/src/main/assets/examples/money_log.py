# money_log.py —— 极简记账：磁贴/快捷方式触发 → 输金额 → 选分类 → 确认 → 存数据页
# 演示弹窗交互全家桶：ask(numeric) + choose + confirm + dstore
from pyext import popup, dstore
import datetime

CATEGORIES = ["餐饮", "交通", "购物", "居家", "娱乐", "其他"]

amount = popup.ask("记一笔", "金额（元）", numeric=True, timeout=60)
if amount is None:
    raise SystemExit                          # 用户取消
try:
    amt = round(float(amount), 2)
except ValueError:
    popup.show("记一笔", f"「{amount}」不是数字", timeout=3)
    raise SystemExit

idx = popup.choose("选分类", CATEGORIES, timeout=60)
if idx < 0:
    raise SystemExit                          # 用户取消
cat = CATEGORIES[idx]

if popup.confirm("确认记账", f"{amt} 元 · {cat}？", timeout=30) is not True:
    raise SystemExit                          # 取消或超时

dstore.append("账单", {
    "time": datetime.datetime.now().strftime("%m-%d %H:%M"),
    "amount": amt,
    "cat": cat,
})
popup.show("已记", f"{amt} 元 · {cat}", timeout=2)
