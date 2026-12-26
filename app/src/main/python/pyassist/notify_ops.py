# pyassist/notify_ops.py —— 通知内联回复/操作（脚本公开 API 面，与 voice.py/vdb.py 同级）。
# 调用方向：Python → Kotlin（AgentApi 桥 → 主进程 NotifyOpsService → NotifyActions/通知监听实例）。
#
# 典型场景：通知触发脚本（如微信消息播报）内直接回复当前这条通知——
#   from pyassist import intent_extra, notify_ops
#   args = intent_extra() or {}
#   key = args.get("key")                  # 本通知唯一身份（到达通道注入，移除通道没有）
#   reply_index = int(args.get("replyIndex") or -1)   # 第一个「回复」型动作索引，无则 -1
#   if reply_index >= 0:
#       notify_ops.reply(key, reply_index, "收到")
#
# 纪律：回复发出收不回（对方 App 真实发消息），发前请确认内容；通知监听未授权时返回 ok=False。
import json

from . import _bridge


def _ops():
    return _bridge.get_bridge().agent


def list_active():
    """列当前活动通知（本应用自身的已排除）。
    返回 list[dict]：{key, pkg, title, text, postTime, ongoing, clearable,
    actions:[{index,label,kind}]}，kind=reply（可内联回复）/button（按钮）。
    监听未连接/异常返回 []（脚本不崩）。"""
    try:
        r = json.loads(_ops().notifyListActive())
        return r.get("items") or []
    except Exception:
        return []


def reply(key, action_index, text):
    """内联回复一条通知（微信/QQ 不打开 App 直接回；发出收不回）。
    返回 {"ok":bool, "error":str?}；key 失效/动作非 reply 型/发送失败均 ok=False。"""
    try:
        return json.loads(_ops().notifyReply(str(key), int(action_index), str(text)))
    except Exception as e:
        return {"ok": False, "error": "回复通道异常: %s" % e}


def trigger_action(key, action_index):
    """触发通知的按钮型动作（归档/标已读等；reply 型会被拒，引导用 reply()）。"""
    try:
        return json.loads(_ops().notifyAction(str(key), int(action_index)))
    except Exception as e:
        return {"ok": False, "error": "动作通道异常: %s" % e}


def dismiss(key):
    """清除一条通知。ongoing 常驻通知系统不允许清除（ok=False 如实返回）。"""
    try:
        return json.loads(_ops().notifyDismiss(str(key)))
    except Exception as e:
        return {"ok": False, "error": "清除通道异常: %s" % e}
