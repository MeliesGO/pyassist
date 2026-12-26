"""网络语音合成播报节点（Python→Kotlin 播放，经 pyext.voice）。
百度翻译 TTS 公共接口合成 + 本地播放，不需要系统 TTS 引擎；首次合成需联网，分段有缓存。
适合做系统 TTS / MiMo 语音都不可用时的兜底播报。
"""


def _int(v, default=5):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    """inputs.text；config.spd 语速 1-9（越大越慢）。"""
    from pyext import voice
    text = str(inputs.get("text") or config.get("text", ""))
    if not text:
        ctx.log("语音合成: 文本为空，跳过")
        return {"spoken": False}
    spd = _int(config.get("spd", 5), 5)
    spd = max(1, min(9, spd))
    ok = voice.say(text, spd=spd)
    ctx.log(f"语音合成播报: {len(text)} 字符 -> {ok}")
    return {"spoken": bool(ok)}
