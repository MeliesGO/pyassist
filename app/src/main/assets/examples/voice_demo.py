# voice_demo.py —— 语音发声示例：不依赖系统 TTS 引擎（网络合成 + 本地播放）
# 和 tts_demo 的区别：tts 走系统引擎（本机没有装引擎时用不了），voice 走网络合成，装上就能出声
from pyext import voice

ok = voice.say("你好，我是 PyAssist，很高兴为你服务")
print("播放完成" if ok else "语音合成失败（检查网络）")
