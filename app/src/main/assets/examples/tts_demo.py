# tts_demo.py —— TTS 文本转语音最小示例：直接朗读一段文字
from pyassist import tts

ok = tts.speak("你好，我是 PyAssist，很高兴为你服务")
print("播放完成" if ok else "TTS 引擎不可用（去系统设置装一个语音引擎）")
