"""MiMo TTS 语音合成节点。
使用小米 MiMo V2.5 TTS API 合成语音并播放。
音色: 冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean
"""

def run(inputs, config, ctx):
    text = inputs.get("text", "")
    if not text:
        ctx.log("MiMo TTS: 文本为空，跳过")
        return {"spoken": False, "error": "文本为空"}

    voice = config.get("voice", "冰糖")
    style = config.get("style", "")
    api_key = config.get("api_key", "")

    ctx.log(f"MiMo TTS: 合成 {len(text)} 字符，音色={voice}")

    try:
        from pyext.mimo_tts import speak
        ok = speak(text, api_key=api_key or None, voice=voice, style=style)
        ctx.log(f"MiMo TTS: {'成功' if ok else '失败'}")
        return {"spoken": ok}
    except Exception as e:
        ctx.log(f"MiMo TTS 异常: {e}")
        return {"spoken": False, "error": str(e)}
