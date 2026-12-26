"""微信语音播报节点。
收到微信通知时，判断蓝牙耳机是否连接，然后用 MiMo TTS 播报消息内容。
支持：私聊消息、群聊消息、语音/视频通话（只播报一次）。
"""
import json
import sys
import time
import types

# 语音通话关键词（只播报一次）
CALL_KEYWORDS = ["语音通话", "视频通话", "通话中", "通话结束", "正在呼叫", "对方已挂断", "未接来电"]
# 群聊标识
GROUP_KEYWORDS = ["群", "群聊"]


def _call_dedup_store():
    """跨运行共享的通话防重存储（{}→{call_key: 播报时间戳}）。
    节点脚本每次执行都被 importlib 重新加载，模块级变量会被重置；
    :py 进程常驻、sys.modules 全局共享，挂一个状态模块进去实现跨运行防重。"""
    mod = sys.modules.get("_wechat_voice_state")
    if mod is None:
        mod = types.ModuleType("_wechat_voice_state")
        mod.last_call = {}
        sys.modules["_wechat_voice_state"] = mod
    return mod.last_call


def _bool(v, default=False):
    """配置布尔兼容：画布属性面板写字符串 "true"/"false"，模板/API 写真布尔。"""
    if v is None:
        return default
    if isinstance(v, bool):
        return v
    return str(v).strip().lower() in ("true", "1", "yes", "on")


def _resolve_extras(inputs, ctx):
    """解析触发上下文，兼容三种数据来源：
    1. inputs["extras"]：上游「获取触发上下文」节点连线传入（dict 或 JSON 字符串）
    2. inputs 顶层展开字段：节点无入边时，workflow_runner 把触发器 extras 展开成
       title/text/package/postTime 直接放在 inputs 顶层
    3. ctx.get_var("_trigger_extras")：工作流变量兜底（JSON 字符串）
    """
    raw = inputs.get("extras")
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except Exception:
            raw = None
    if isinstance(raw, dict) and raw:
        return raw

    if "title" in inputs or "text" in inputs or "package" in inputs:
        return {
            "title": inputs.get("title", "") or "",
            "text": inputs.get("text", "") or "",
            "package": inputs.get("package", "") or "",
            "postTime": inputs.get("postTime", "") or "",
        }

    try:
        raw = ctx.get_var("_trigger_extras")
        if isinstance(raw, str):
            raw = json.loads(raw)
        if isinstance(raw, dict):
            return raw
    except Exception:
        pass
    return {}


def _is_connected_bt():
    """检查蓝牙音频设备（A2DP/HEADSET）是否已连接（Python→Kotlin，经 pyext.bt）。
    无蓝牙权限/读取异常时按未连接处理（宁可不播，不在耳机断开时外放）。"""
    try:
        from pyext import bt
        devices = bt.connected()  # [{"name","mac","profile","battery"}]
        return any(d.get("profile") in ("A2DP", "HEADSET") for d in devices)
    except Exception:
        return False


def _is_call_notification(text):
    """判断是否为语音/视频通话通知。"""
    for kw in CALL_KEYWORDS:
        if kw in text:
            return True
    return False


def _is_group_message(title, text):
    """判断是否为群聊消息。
    群聊特征：标题含"群/群聊"，或正文为 "发送者：内容" 且发送者≠标题
    （微信群通知：标题=群名（不一定含"群"字），正文=「成员：内容」；私聊：标题=联系人，正文=内容）。
    """
    for kw in GROUP_KEYWORDS:
        if kw in title:
            return True
    for sep in ("：", ":"):
        if sep in text:
            sender = text.split(sep, 1)[0].strip()
            # 排除时间格式误判（如 "12:30"）
            if sender and sender != title and not sender.replace(" ", "").isdigit():
                return True
    return False


def _parse_group_message(title, text):
    """解析群聊消息，返回 (群名, 发送者, 内容)。"""
    # 格式1: 标题是群名，文本是 "发送者：内容" 或 "发送者:内容"
    if "：" in text:
        parts = text.split("：", 1)
        if len(parts) == 2:
            sender = parts[0].strip()
            content = parts[1].strip()
            return title, sender, content
    if ":" in text:
        parts = text.split(":", 1)
        if len(parts) == 2:
            sender = parts[0].strip()
            content = parts[1].strip()
            # 避免误判时间格式（如 "12:30"）
            if not sender.replace(" ", "").isdigit():
                return title, sender, content

    # 格式2: 标题本身就是 "群名(n)" 格式
    return title, "", text


def _parse_private_message(title, text):
    """解析私聊消息，返回 (发送者, 内容)。"""
    return title, text


def run(inputs, config, ctx):
    """微信语音播报节点。

    inputs:
        extras: 触发器 extras（包含 title, text, package 等）；也兼容顶层展开字段
    config:
        check_bt: 是否检查蓝牙连接（默认 true）
        announce_call: 是否播报通话通知（默认 true）
        voice: MiMo 音色（默认 冰糖）
        style: MiMo 风格指令（默认空）
    """
    extras = _resolve_extras(inputs, ctx)

    title = str(extras.get("title", "") or "").strip()
    text = str(extras.get("text", "") or "").strip()
    package = str(extras.get("package", "") or "")

    # 只处理微信通知
    if package and package != "com.tencent.mm":
        ctx.log(f"跳过非微信通知: {package}")
        return {"spoken": False, "reason": "非微信通知"}

    if not text and not title:
        return {"spoken": False, "reason": "通知内容为空"}

    # 检查蓝牙连接
    check_bt = _bool(config.get("check_bt"), True)
    if check_bt and not _is_connected_bt():
        ctx.log("蓝牙耳机未连接，跳过播报")
        return {"spoken": False, "reason": "蓝牙未连接"}

    # 处理语音/视频通话
    if _is_call_notification(title + text):
        # 防重复：同一通话只播报一次（存储跨运行共享，见 _call_dedup_store）
        last_call = _call_dedup_store()
        call_key = title + text[:20]
        now = time.time()
        if call_key in last_call and now - last_call[call_key] < 30:
            ctx.log(f"通话通知重复，跳过: {title}")
            return {"spoken": False, "reason": "通话通知重复播报"}
        last_call[call_key] = now

        announce_call = _bool(config.get("announce_call"), True)
        if not announce_call:
            return {"spoken": False, "reason": "通话播报已关闭"}

        # 播报通话通知
        if "未接来电" in text or "未接来电" in title:
            speak_text = f"来自微信，{title}有未接来电"
        elif "语音通话" in text or "语音通话" in title:
            speak_text = f"来自微信，{title}发起语音通话"
        elif "视频通话" in text or "视频通话" in title:
            speak_text = f"来自微信，{title}发起视频通话"
        else:
            speak_text = f"来自微信，{title}{text}"

        ctx.log(f"播报通话: {speak_text}")
        _do_speak(speak_text, config, ctx)
        return {"spoken": True, "text": speak_text, "type": "call"}

    # 处理普通消息
    if _is_group_message(title, text):
        # 群聊消息
        group_name, sender, content = _parse_group_message(title, text)
        if sender:
            speak_text = f"来自{group_name}，{sender}说：{content}"
        else:
            speak_text = f"来自{group_name}，{content}"
    else:
        # 私聊消息
        sender, content = _parse_private_message(title, text)
        speak_text = f"来自微信，{sender}说：{content}"

    # 截断过长的文本
    if len(speak_text) > 200:
        speak_text = speak_text[:197] + "..."

    ctx.log(f"播报消息: {speak_text}")
    _do_speak(speak_text, config, ctx)
    return {"spoken": True, "text": speak_text, "type": "message"}


def _do_speak(text, config, ctx):
    """使用 MiMo TTS 播报。优先使用 voicedesign（自定义音色），降级到预置音色。"""
    voice_prompt = config.get("voice_prompt", "").strip()
    try:
        from pyext import mimo_tts
        if voice_prompt:
            # 使用 voicedesign 模型（文本描述设计音色）
            ctx.log(f"使用 voicedesign 合成: {voice_prompt[:50]}...")
            ok = mimo_tts.speak_voicedesign(text, voice_prompt)
        else:
            # 使用预置音色
            voice = config.get("voice", "冰糖")
            style = config.get("style", "")
            ok = mimo_tts.speak(text, voice=voice, style=style)
        if not ok:
            ctx.log("MiMo TTS 播报失败，尝试系统 TTS 降级")
            _fallback_speak(text, ctx)
    except Exception as e:
        ctx.log(f"MiMo TTS 异常: {e}，尝试系统 TTS 降级")
        _fallback_speak(text, ctx)


def _fallback_speak(text, ctx):
    """降级使用系统 TTS。"""
    try:
        from pyassist import tts
        tts.speak(text)
    except Exception as e:
        ctx.log(f"系统 TTS 也失败: {e}")
