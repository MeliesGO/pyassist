"""TTS 播报节点：使用系统 TTS 引擎朗读文本。"""
from pyassist import tts


def run(inputs, config, ctx):
    text = inputs.get("text", "")
    if not text:
        return {"spoken": False}
    ok = tts.speak(text)
    return {"spoken": bool(ok)}
