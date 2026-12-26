"""微信消息解析节点（通用）。
解析微信通知的格式，判断消息类型并提取关键信息。
支持：私聊、群聊、语音通话、视频通话、未接来电。
"""

# 通话关键词
CALL_KEYWORDS = ["语音通话", "视频通话", "通话中", "通话结束", "正在呼叫", "对方已挂断", "未接来电"]


def run(inputs, config, ctx):
    """解析微信消息。

    inputs:
        title: 通知标题
        text: 通知正文
    outputs:
        sender: 发送者（私聊=联系人名，群聊=群成员名）
        content: 消息内容
        is_group: 是否群聊
        group_name: 群名（仅群聊）
        is_call: 是否通话通知
        call_type: 通话类型（voice_video/missed/None）
        message_type: 消息类型（private/group/voice_call/video_call/missed_call）
    """
    title = inputs.get("title", "").strip()
    text = inputs.get("text", "").strip()

    # 判断是否通话通知
    full_text = title + text
    is_call = any(kw in full_text for kw in CALL_KEYWORDS)

    if is_call:
        if "未接来电" in full_text:
            return {
                "sender": title,
                "content": "未接来电",
                "is_group": False,
                "group_name": "",
                "is_call": True,
                "call_type": "missed",
                "message_type": "missed_call"
            }
        elif "语音通话" in full_text:
            return {
                "sender": title,
                "content": "语音通话",
                "is_group": False,
                "group_name": "",
                "is_call": True,
                "call_type": "voice",
                "message_type": "voice_call"
            }
        elif "视频通话" in full_text:
            return {
                "sender": title,
                "content": "视频通话",
                "is_group": False,
                "group_name": "",
                "is_call": True,
                "call_type": "video",
                "message_type": "video_call"
            }
        else:
            return {
                "sender": title,
                "content": text,
                "is_group": False,
                "group_name": "",
                "is_call": True,
                "call_type": "unknown",
                "message_type": "call"
            }

    # 判断是否群聊
    # 群聊特征：文本格式为 "发送者：内容" 或 "发送者:内容"
    is_group = False
    sender = title
    content = text
    group_name = ""

    # 尝试解析 "发送者：内容" 格式
    if "：" in text:
        parts = text.split("：", 1)
        if len(parts) == 2:
            potential_sender = parts[0].strip()
            # 群聊：标题是群名，文本是 "发送者：内容"
            # 私聊：标题是联系人名，文本也可能是 "发送者：内容"（但标题和发送者相同）
            if potential_sender != title:
                is_group = True
                group_name = title
                sender = potential_sender
                content = parts[1].strip()
    elif ":" in text:
        parts = text.split(":", 1)
        if len(parts) == 2:
            potential_sender = parts[0].strip()
            # 避免误判时间格式
            if not potential_sender.replace(" ", "").isdigit() and potential_sender != title:
                is_group = True
                group_name = title
                sender = potential_sender
                content = parts[1].strip()

    message_type = "group" if is_group else "private"

    return {
        "sender": sender,
        "content": content,
        "is_group": is_group,
        "group_name": group_name,
        "is_call": False,
        "call_type": None,
        "message_type": message_type
    }
