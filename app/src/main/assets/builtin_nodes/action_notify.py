"""发送系统通知节点。"""
from pyassist import notify as _notify

def run(inputs, config, ctx):
    title = inputs.get("title", "PyAssist")
    text = inputs.get("text", "")
    nid = int(config.get("notify_id", 1001))
    _notify(title=title, text=text, id=nid)
    return {"sent": True}
