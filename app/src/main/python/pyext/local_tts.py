# local_tts.py —— sherpa-ONNX 本地 TTS（vits-melo-tts-zh_en，完全离线，零网络）。
# 调用方向：Python → Kotlin LocalTtsApi（:py 进程内合成 wav）→ Kotlin SoundApi（播放）。
#
# 模型不打进 APK：设置页「语音助手」里下载（约 159MB，filesDir/models/tts/）。
#
# 用法：
#   from pyext import local_tts
#   if local_tts.is_ready():
#       local_tts.speak("你好，我是离线语音")
# 试听（设置页「本地模型」按钮 → internal:local_tts，extras.text 可定制试听语）。
import os
import tempfile


def is_ready():
    """本地 TTS 模型是否已下载就绪。"""
    try:
        from pyassist import _bridge
        return bool(_bridge.get_bridge().localTts.isReady())
    except Exception:
        return False


def synthesize(text):
    """合成文本到临时 wav 文件。

    Returns:
        wav 文件路径；模型未就绪/合成失败返回 None
    """
    text = (text or "").strip()
    if not text:
        return None
    try:
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        if not bridge.localTts.isReady():
            print("[local_tts] 模型未下载（设置页 → 语音助手 → 离线模型）")
            return None
        fd, path = tempfile.mkstemp(suffix=".wav", dir=tempfile.gettempdir())
        os.close(fd)
        if bridge.localTts.synthesize(text, path):
            return path
        try:
            os.unlink(path)
        except Exception:
            pass
        return None
    except Exception as e:
        print("[local_tts] 合成异常: %s" % e)
        return None


def speak(text):
    """合成并播放（阻塞，播完才返回）。True 成功；False 失败。"""
    path = synthesize(text)
    if not path:
        return False
    try:
        from pyassist import _bridge
        _bridge.get_bridge().sound.play(path)
        return True
    except Exception as e:
        print("[local_tts] 播放失败: %s" % e)
        return False
    finally:
        try:
            os.unlink(path)
        except Exception:
            pass


def main():
    """internal: 通道入口（设置页「本地模型」TTS 试听按钮）：用本地引擎播一句。

    试听语取 extras.text，缺省「你好，我是诺诺」。
    """
    try:
        from pyassist import _bridge
        text = (_bridge.extras().get("text") or "").strip() or "你好，我是诺诺"
    except Exception:
        text = "你好，我是诺诺"
    if not speak(text):
        print("[local_tts] 试听失败：本地模型未就绪或合成/播放异常")
