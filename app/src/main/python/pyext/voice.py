# voice.py —— 语音合成发声：百度翻译 TTS 公共接口合成 mp3 + 本地 MediaPlayer 播放。
# 不依赖系统 TTS 引擎（本机没有也能发声）；需要联网（首次合成，分段结果有本地缓存）。
#
# 用法：
#   from pyext import voice
#   ok = voice.say("你好，我是 PyAssist")
import hashlib
import os
import re

import requests
from pyassist import _bridge

_TTS_URL = "https://fanyi.baidu.com/gettts"
_MAX_CHARS = 180          # 接口单段长度上限（留余量）
_MIN_MP3_BYTES = 500      # 小于此视为合成失败的错误页/空响应


def _split(text):
    """按句读标点把长文本切成 <= _MAX_CHARS 的段；单段仍超长则硬切。"""
    out, cur = [], ""
    for p in re.split(r"(?<=[。！？!?；;])", text):
        if cur and len(cur) + len(p) > _MAX_CHARS:
            out.append(cur)
            cur = p
        else:
            cur += p
    if cur:
        out.append(cur)
    final = []
    for o in out:
        while len(o) > _MAX_CHARS:
            final.append(o[:_MAX_CHARS])
            o = o[_MAX_CHARS:]
        if o:
            final.append(o)
    return [f for f in final if f.strip()]


def say(text, spd=5):
    """朗读 text（spd 1-9 语速，越大越慢）。全部播完返回 True；中途失败返回 False。"""
    text = (text or "").strip()
    if not text:
        return False
    cache_dir = os.path.join(os.environ.get("HOME", "."), "workspace", ".tts_cache")
    os.makedirs(cache_dir, exist_ok=True)
    sound = _bridge.get_bridge().sound
    for seg in _split(text):
        name = hashlib.md5((seg + str(spd)).encode("utf-8")).hexdigest() + ".mp3"
        path = os.path.join(cache_dir, name)
        if not os.path.exists(path):
            try:
                r = requests.get(
                    _TTS_URL,
                    params={"lan": "zh", "spd": spd, "source": "web", "text": seg},
                    timeout=10,
                )
                if r.status_code != 200 or len(r.content) < _MIN_MP3_BYTES:
                    return False
                with open(path, "wb") as f:
                    f.write(r.content)
            except Exception:
                return False
        if not sound.play(path):
            return False
    return True
