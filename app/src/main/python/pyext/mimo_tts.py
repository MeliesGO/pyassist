"""MiMo TTS 语音合成模块。

调用小米 MiMo V2.5 TTS API 合成语音并播放。
API 文档: https://mimo.mi.com/docs/zh-CN/quick-start/usage-guide/audio/speech-synthesis-v2.5

支持三种模型：
- mimo-v2.5-tts: 预置音色（冰糖/茉莉/苏打等）
- mimo-v2.5-tts-voicedesign: 文本描述设计音色（自定义音色）
- mimo-v2.5-tts-voiceclone: 音频样本复刻音色
"""
import json
import os
import tempfile
import urllib.request
import urllib.error
import base64

_PLAY_TIMEOUT = 300  # 单段播放上限（秒）：防 ROM 异常导致 isPlaying 恒真卡死脚本线程

MIMO_API_URL = "https://token-plan-cn.xiaomimimo.com/v1/chat/completions"


def _get_api_key(api_key=None):
    """获取 API Key：优先用户参数 → 桥接配置（设置页用户 Key，见 PyAssistBridge.getApiKey）。
    源码/APK 不内置 Key（P0 热修移除了构建期注入）。"""
    if api_key:
        return api_key
    try:
        from pyassist import _bridge
        user_key = _bridge.get_bridge().getApiKey()
        if user_key:
            return user_key
    except Exception:
        pass
    print("[mimo_tts] 无可用 API Key（请在设置页配置 MiMo API Key）")
    return ""

# 预置音色列表
VOICES = {
    "冰糖": "冰糖",
    "茉莉": "茉莉",
    "苏打": "苏打",
    "白桦": "白桦",
    "Mia": "Mia",
    "Chloe": "Chloe",
    "Milo": "Milo",
    "Dean": "Dean",
    "default": "mimo_default",
}


def synthesize(text, api_key=None, voice="冰糖", style=""):
    """调用 MiMo TTS API 合成语音（预置音色）。

    Args:
        text: 要合成的文本
        api_key: API 密钥
        voice: 音色名称（冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean）
        style: 风格指令（如 "温柔活泼"、"东北话"）

    Returns:
        音频文件路径（wav格式），失败返回 None
    """
    if not text or not text.strip():
        print("[mimo_tts] 文本为空，跳过")
        return None

    api_key = _get_api_key(api_key)
    voice_id = VOICES.get(voice, voice)
    print(f"[mimo_tts] 开始合成: text={text[:50]}..., voice={voice_id}")

    # 构建 messages
    messages = []
    if style:
        messages.append({"role": "user", "content": style})
    messages.append({"role": "assistant", "content": text[:4096]})

    # 构建请求体
    payload = json.dumps({
        "model": "mimo-v2.5-tts",
        "messages": messages,
        "audio": {
            "format": "wav",
            "voice": voice_id
        }
    }).encode("utf-8")

    return _request_tts(payload, api_key, "预置音色")


def synthesize_voicedesign(text, voice_prompt, api_key=None, optimize_text=False):
    """使用文本描述设计音色进行语音合成（mimo-v2.5-tts-voicedesign）。

    无需预置音色或音频样本，只需用自然语言描述想要的声音即可。

    Args:
        text: 要合成的文本
        voice_prompt: 音色描述（自然语言，如 "可爱小女孩，嗲嗲的，甜甜的"）
        api_key: API 密钥
        optimize_text: 是否对目标文本进行智能润色（True 时可省略部分标点）

    Returns:
        音频文件路径（wav格式），失败返回 None

    音色描述示例：
        - "可爱小女孩，嗲嗲的，甜甜的，活泼俏皮"
        - "磁性醇厚的深夜电台男主播，语速缓慢而沉稳"
        - "清亮甜美的女声，带着微微的鼻音，像夏天喝冰汽水的清爽感"
        - "Heavy Russian accent, gruff middle-aged male, blunt and matter-of-fact"
        - "Young female, extreme close-up with a binaural ASMR feel, audible breathing"
    """
    if not text or not text.strip():
        print("[mimo_tts] 文本为空，跳过")
        return None
    if not voice_prompt or not voice_prompt.strip():
        print("[mimo_tts] 音色描述为空，跳过")
        return None

    api_key = _get_api_key(api_key)
    print(f"[mimo_tts] voicedesign 合成: text={text[:50]}..., prompt={voice_prompt[:50]}...")

    # 构建 messages：user=音色描述（必填），assistant=合成文本
    messages = [
        {"role": "user", "content": voice_prompt.strip()},
        {"role": "assistant", "content": text[:4096]}
    ]

    audio_config = {
        "format": "wav",
        "optimize_text_preview": optimize_text
    }

    payload = json.dumps({
        "model": "mimo-v2.5-tts-voicedesign",
        "messages": messages,
        "audio": audio_config
    }).encode("utf-8")

    return _request_tts(payload, api_key, "voicedesign")


def speak(text, api_key=None, voice="冰糖", style=""):
    """合成并播放语音（预置音色）。

    Args:
        text: 要朗读的文本
        api_key: API 密钥
        voice: 音色名称
        style: 风格指令

    Returns:
        True 成功，False 失败
    """
    print(f"[mimo_tts] speak() called, text={text[:50]}...")
    audio_path = synthesize(text, api_key, voice, style)
    return _play_audio(audio_path)


def speak_voicedesign(text, voice_prompt, api_key=None, optimize_text=False):
    """使用自定义音色描述合成并播放语音。

    Args:
        text: 要朗读的文本
        voice_prompt: 音色描述（自然语言）
        api_key: API 密钥
        optimize_text: 是否对目标文本进行智能润色

    Returns:
        True 成功，False 失败

    用法示例：
        # 可爱小女孩风格
        mimo_tts.speak_voicedesign(
            "叮咚~ 你的快递到啦，快去拿哦~",
            "可爱小女孩，嗲嗲的，甜甜的，活泼俏皮，语气词要自然"
        )

        # 深夜电台主播
        mimo_tts.speak_voicedesign(
            "夜深了，城市还在呼吸。我是今晚陪你的人。",
            "磁性醇厚的深夜电台男主播，语速缓慢而沉稳，嗓音略带沙哑"
        )
    """
    print(f"[mimo_tts] speak_voicedesign() called, text={text[:50]}...")
    audio_path = synthesize_voicedesign(text, voice_prompt, api_key, optimize_text)
    return _play_audio(audio_path)


def _request_tts(payload, api_key, label):
    """通用 TTS API 请求。"""
    headers = {
        "Content-Type": "application/json",
        "api-key": api_key
    }
    req = urllib.request.Request(MIMO_API_URL, data=payload, headers=headers, method="POST")

    try:
        print(f"[mimo_tts] 请求 API ({label}): {MIMO_API_URL}")
        with urllib.request.urlopen(req, timeout=60) as resp:
            result = json.loads(resp.read().decode("utf-8"))

        # 提取音频数据
        audio_b64 = result["choices"][0]["message"]["audio"]["data"]
        audio_bytes = base64.b64decode(audio_b64)
        print(f"[mimo_tts] 合成成功: {len(audio_bytes)} 字节")

        # 写入临时文件
        fd, path = tempfile.mkstemp(suffix=".wav", dir=tempfile.gettempdir())
        with os.fdopen(fd, "wb") as f:
            f.write(audio_bytes)
        print(f"[mimo_tts] 音频文件: {path}")

        return path

    except urllib.error.HTTPError as e:
        body = ""
        try:
            body = e.read().decode("utf-8", errors="ignore")[:500]
        except Exception:
            pass
        print(f"[mimo_tts] HTTP {e.code}: {e.reason} | {body}")
        return None
    except Exception as e:
        print(f"[mimo_tts] 请求失败: {e}")
        return None


def _play_audio(audio_path):
    """播放音频文件。"""
    if not audio_path:
        print("[mimo_tts] 合成失败，返回 False")
        return False

    try:
        print(f"[mimo_tts] 开始播放: {audio_path}")
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        if hasattr(bridge, 'sound'):
            print("[mimo_tts] 使用 SoundApi 播放")
            bridge.sound.play(audio_path)
            print("[mimo_tts] 播放完成")
        else:
            print("[mimo_tts] SoundApi 不可用，使用 Android MediaPlayer")
            _play_android(audio_path)
        return True
    except Exception as e:
        print(f"[mimo_tts] 播放失败: {e}")
        # 降级尝试 Android MediaPlayer
        try:
            _play_android(audio_path)
            return True
        except Exception as e2:
            print(f"[mimo_tts] 降级播放也失败: {e2}")
            return False
    finally:
        try:
            os.unlink(audio_path)
        except Exception:
            pass


def _play_android(audio_path):
    """通过 Android MediaPlayer 播放音频。isPlaying 轮询让出 GIL（安全），但必须有上限：
    ROM 异常导致 isPlaying 恒真时会卡死脚本线程（池仅 3 线程，两个挂起即瘫痪）。"""
    from android.media import MediaPlayer
    from java.io import FileInputStream

    mp = MediaPlayer()
    fis = FileInputStream(audio_path)
    fd = fis.getFD()
    mp.setDataSource(fd)
    mp.prepare()
    mp.start()

    import time
    deadline = time.monotonic() + _PLAY_TIMEOUT
    while mp.isPlaying() and time.monotonic() < deadline:
        time.sleep(0.1)

    run = getattr(mp, "release", None)
    run and run()
    fis.close()
