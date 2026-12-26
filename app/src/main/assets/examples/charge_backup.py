# charge_backup.py —— 充电时把收集箱备份上传到 WebDAV（如坚果云）
# 触发方式：事件 power_connected；需先在包管理页安装 webdav3
from pyassist import intent_extra, notify
from pyext import dstore
import datetime

if intent_extra().get("event") != "power_connected":
    raise SystemExit

from webdav3.client import Client
options = {
    "webdav_hostname": "https://你的坚果云地址/dav/",
    "webdav_login": "账号", "webdav_password": "应用密码",
}
client = Client(options)

# 把数据页「收集箱」的内容导出上传
items = dstore.get("收集箱", [])
if items:
    lines = [f"[{it.get('time','')}] {it.get('text','')}" for it in items]
    with open("inbox_export.txt", "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    client.upload_sync(remote_path="pyassist/inbox_export.txt", local_path="inbox_export.txt")
    dstore.set("最近备份", {"time": f"{datetime.datetime.now():%m-%d %H:%M}", "count": len(items)})
    notify(title="备份完成", text=f"{len(items)} 条收集已上传")
else:
    print("收集箱为空，跳过备份")
