# 智能家居示例 · 语音播报：TTS 说话 + panel.log 回流到输出卡
import pyassist

text = pyassist.intent_extra().get("text", "你好")
pyassist.tts.speak(text)
pyassist.panel.log("已播报：%s" % text)
print("[示例] 已播报：%s" % text)
