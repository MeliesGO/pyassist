# pyassist/voice.py —— 语音播报公开 API（MiMo TTS 合成 + 本地播放）。
# 调用方向：Python → MiMo API（HTTPS 合成）→ Kotlin SoundApi（播放）。
#
# 用法：
#   from pyassist import voice
#   voice.speak("专注时间结束，休息五分钟", voice="茉莉", style="温柔、平静的语气")
from pyext import mimo_tts

# 可选音色（MiMo V2.5 TTS 预置）
VOICES = list(mimo_tts.VOICES.keys())


def speak(text, voice="冰糖", style="", engine="mimo"):
    """用 TTS 播报文本（合成后本地播放，播完才返回）。

    Args:
        text: 要朗读的文本
        voice: 音色（冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean，仅 mimo 引擎有效）
        style: 风格指令（如「东北话」「新闻播报」），空串用默认语气（仅 mimo 引擎有效）
        engine: mimo=云端 MiMo（联网）；local=sherpa 本地合成（离线，需已在设置页下载模型，
            模型未就绪时自动回退 mimo）

    Returns:
        True 合成并播放完成；False 失败（网络/接口/播放异常）
    """
    if engine == "local":
        from pyext import local_tts
        if local_tts.is_ready():
            return local_tts.speak(text)
        print("[voice] 本地 TTS 模型未就绪，回退云端 MiMo")
    return mimo_tts.speak(text, voice=voice, style=style)


def ask(question, timeout=15, voice="冰糖", style=""):
    """播报问题并等待用户语音回答（需语音唤醒服务在运行）。

    链路：本函数先 TTS 播问题 → 打印 [VOICE_ASK] 行 → VoiceWakeService 收到后进入
    应答捕获模式，把下一句识别文本写入 filesDir/voice_answers/<token>.txt，本函数轮询取回。

    Returns:
        {"text": "用户说的文本", "answered": True/False（超时未回答为 False）}
    """
    if question:
        speak(question, voice=voice, style=style)
    return listen(timeout=timeout, _question=question)


def listen(timeout=8, _question=""):
    """不播报，直接捕获一句语音回答（需语音唤醒服务在运行）。返回值同 ask。"""
    import json as _json
    import os as _os
    import time as _time

    token = "%d" % (_time.time() * 1000)
    # 调用方向：Python → Kotlin（输出行协议，主进程 VoiceWakeService 订阅）
    print("[VOICE_ASK]" + _json.dumps({"token": token, "question": _question or ""}, ensure_ascii=False), flush=True)
    path = _os.path.join(_os.environ.get("HOME", "."), "voice_answers", token + ".txt")
    deadline = _time.time() + timeout
    while _time.time() < deadline:
        if _os.path.exists(path):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    text = f.read().strip()
            except Exception:
                text = ""
            try:
                _os.unlink(path)
            except Exception:
                pass
            return {"text": text, "answered": bool(text)}
        _time.sleep(0.2)
    return {"text": "", "answered": False}
