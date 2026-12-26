# 微信语音播报 + 语音内联回复（手机端通知触发示例模板）
# 部署：PyAssist 脚本页新建脚本 → 粘贴本文件全文 → 触发器：通知（包名 com.tencent.mm，
#       建议加条件：蓝牙已连接 或 耳机插入）→ 保存。需：通知监听已授权 + 语音唤醒服务在运行。
# 流程：通知到达 → 播报发送人与内容 → 有可回复动作则语音问「要回复吗」→ 说了内容 →
#       复述确认 → 说「发送/确认/嗯/好/对」即内联回复（不打开微信）→ 播报结果。
# 关键契约：通知到达的 extras 带 key（本通知身份）与 replyIndex（首个回复型动作索引，无=-1），
#       见 tools/tests/vectors/notify_event.json。
from pyassist import intent_extra
from pyassist import notify_ops, voice

# 确认词/否定词（复述确认环节；先判否定再判确认，防「不好」误判成「好」）
_NEG_WORDS = ("不", "别", "取消", "算了", "不用", "先别")
_CONFIRM_WORDS = ("发送", "确认", "嗯", "好", "对", "可以", "行", "发吧", "是的")


def _is_confirm(text):
    """语音确认词判定（纯函数，宿主单测直测）：空/含否定词 → False；含确认词 → True。"""
    t = (text or "").strip().strip("。！？，,.!?~ ")
    if not t:
        return False
    if any(w in t for w in _NEG_WORDS):
        return False
    return any(w in t for w in _CONFIRM_WORDS)


def _say(text):
    """播报兜底（TTS 挂了只留痕，不炸触发链）。"""
    try:
        voice.speak(text)
    except Exception as e:
        print("[wechat_reply] 播报失败（忽略）: %s" % e)


def main():
    args = intent_extra() or {}
    sender = (args.get("title") or "").strip() or "未知联系人"
    content = (args.get("text") or "").strip()
    if not content:
        return
    key = args.get("key") or ""
    try:
        reply_index = int(args.get("replyIndex") or -1)
    except (TypeError, ValueError):
        reply_index = -1

    # 1. 播报发送人与内容（截断防爆：长消息只播前 120 字）
    _say("%s 发来消息：%s" % (sender, content[:120]))
    if not key or reply_index < 0:
        return  # 无可回复动作（或旧版载荷无 key）——播完即收

    # 2. 问是否要回复
    try:
        r = voice.ask("要回复吗？直接说内容", timeout=12)
    except Exception as e:
        print("[wechat_reply] 语音问答异常（忽略）: %s" % e)
        return
    reply_text = (r.get("text") or "").strip()
    if not r.get("answered") or not reply_text:
        _say("好的")
        return

    # 3. 复述确认（发出去收不回，确认才发）
    try:
        c = voice.ask("回复 %s：%s。说发送确认" % (sender, reply_text[:60]), timeout=8)
    except Exception as e:
        print("[wechat_reply] 确认问答异常（忽略）: %s" % e)
        _say("已取消")
        return
    if not _is_confirm(c.get("text") or ""):
        _say("已取消")
        return

    # 4. 内联回复
    try:
        res = notify_ops.reply(key, reply_index, reply_text)
    except Exception as e:
        res = {"ok": False, "error": str(e)}
    if res.get("ok"):
        _say("已发送")
    else:
        _say("发送失败：%s" % (res.get("error") or "未知原因"))


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        # 全程兜底：任何一步挂了不炸触发链，print 留痕进运行日志
        print("[wechat_reply] 流程异常（已兜底）: %s" % e)
