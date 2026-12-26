# wechat_voice.py —— 耳机连接时语音播报微信通知（类 AirPods 语音消息订阅）
# 配置方法（三步）：
#   1. 触发器页 → 通知监听：packages 只选微信（com.tencent.mm），关键词留空
#   2. 同一触发器 → 条件 → 添加「蓝牙耳机连接状态」= 已连接，
#      MAC 填你的耳机地址（留空则任意蓝牙音频设备都行）
#   3. 通知监听授权已开启（设置页可检查）
# 效果：耳机连着时微信来消息直接语音播报；耳机断开后微信消息不会触发本脚本。
from pyassist import intent_extra
from pyext import mimo_tts

args = intent_extra()
if args.get("trigger") != "notification":
    raise SystemExit

title = (args.get("title") or "").strip()
text = (args.get("text") or "").strip()
if not title and not text:
    raise SystemExit          # 空通知（如"微信正在运行"）直接忽略

# 群消息/服务号都可播报；太长的内容截断，避免念半天
body = text[:80] + ("……" if len(text) > 80 else "")

# 可爱小女孩风格播报（使用 voicedesign 模型，音色更自然）
import random
cute_prefixes = ["叮咚~ ", "嘿呀~ ", "哎呀~ ", "哇哦~ ", ""]
prefix = random.choice(cute_prefixes)

speak_text = f"{prefix}来自微信的{title}说：{body}哦~"

# voicedesign 音色描述：十八岁的邻家女孩，刚刚高中毕业，性格活泼开朗又带着一点天然呆的害羞
# 她从小跟你一起长大，在你面前完全没有防备，说话直来直去但又特别在意你的反应
# 音色：清亮甜美，带着微微的鼻音，像夏天喝冰汽水时的清爽感
# 声线偏细但不尖锐，尾音有自然的软糯感，偶尔会因为害羞而声音变小
VOICE_PROMPT = "十八岁的邻家女孩，刚刚高中毕业，性格活泼开朗又带着一点天然呆的害羞。音色清亮甜美，带着微微的鼻音，声线偏细但不尖锐，尾音有自然的软糯感，偶尔会因为害羞而声音变小。语速中等偏快，像迫不及待想跟你分享新鲜事。喜欢用呀呢啦嘛这样的语气词。"

mimo_tts.speak_voicedesign(speak_text, VOICE_PROMPT)
