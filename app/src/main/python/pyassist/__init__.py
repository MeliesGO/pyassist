# pyassist/__init__.py —— 对外 API：notify/toast/clipboard/tts/device/intent_extra（照抄施工文档 Step 7）
# ⚠️ 文档外决策：notify 走显式 getNotify()；battery 用 m.get(...) —— Chaquopy 中 java.lang.Object.notify()
# 方法优先于同名字段/属性，且 Java Map 代理不支持 m["key"] 下标（均真机验证），返回值契约不变。
from . import _bridge
from . import panel
from ._checkpoint import checkpoint, checkpoint_done, resume_state
import json
import os

# ⚠️ 契约（生成脚本必读）：notify/toast/tts 的文本参数在本层统一 str() 规范化——Chaquopy 的 Java
# 重载分发要求参数精确匹配 String，str 子类（如 pyfiglet.FigletString）直传会炸
# TypeError: cannot be applied to (str, FigletString, int)。任何对象先在此转纯 str。
def notify(title, text, id=1001):
    _bridge.get_bridge().getNotify().notify(str(title), str(text), int(id))

def toast(text):
    _bridge.get_bridge().toast(str(text))

class clipboard:
    @staticmethod
    def get():
        return _bridge.get_bridge().clipboard.get() or ""
    @staticmethod
    def set(text):
        _bridge.get_bridge().clipboard.set(str(text))

class tts:
    @staticmethod
    def speak(text):
        return _bridge.get_bridge().tts.speak(str(text))

def persona():
    """当前人设卡 {"name": str, "ttsVoice": str}——ttsVoice 为音色描述（voicedesign prompt，
    空串=跟随 TTS 默认音色）。脚本播报接人设音色的统一入口；桥不可达返回 {}。"""
    try:
        import json as _json
        raw = _bridge.get_bridge().apps.personaJson()
        d = _json.loads(raw or "{}")
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}

class device:
    @staticmethod
    def vibrate(ms):
        _bridge.get_bridge().device.vibrate(ms)
    @staticmethod
    def battery():
        m = _bridge.get_bridge().device.battery()
        return {"level": m.get("level"), "charging": bool(m.get("charging"))}

def intent_extra():
    return _bridge.extras()

# Step 12：无障碍 API（照施工文档 Step 12 施工要点 3 代码追加，未动已有 API）
class accessibility:
    @staticmethod
    def screen_text():
        """读取当前界面全部文本，返回 list[str]；未授权返回 None"""
        return _bridge.get_bridge().accessibility.screenText()
    @staticmethod
    def click(x, y):
        return _bridge.get_bridge().accessibility.click(x, y)
    @staticmethod
    def back():
        _bridge.get_bridge().accessibility.back()
    @staticmethod
    def screenshot(max_width=720):
        """截屏 → JPEG bytes（宽≤max_width 等比缩放；视觉操作/留证用）；未授权/超时/API<30 返回 None"""
        return _bridge.get_bridge().accessibility.screenshotJpeg(int(max_width))

# Step 41：产物回传（docs/手机端联动改动方案.md 第五节，与桌面端同名同语义）。
# outbox 目录由 runner 按 logId 注入（线程本地，并发隔离）；不在执行上下文中调用一律返回 False。
class result:
    @staticmethod
    def file(path):
        """登记文件产物：拷入本次运行的 outbox，/call wait 与 /api/runlog 响应带 artifacts 字段。
        只取文件名（basename），子目录结构不带入。文件不存在/非执行上下文返回 False"""
        import shutil
        box = _bridge.get_outbox()
        if not box or not os.path.isfile(path):
            return False
        os.makedirs(box, exist_ok=True)
        shutil.copyfile(path, os.path.join(box, os.path.basename(path)))
        return True

    @staticmethod
    def image(path):
        """图片产物（file 的语义别名，响应里 mime 按扩展名猜测）"""
        return result.file(path)

    @staticmethod
    def text(s):
        """短文本结果：追加写 outbox/_result.txt（响应以 result_text 字段回传，上限 4KB）"""
        box = _bridge.get_outbox()
        if not box:
            return False
        os.makedirs(box, exist_ok=True)
        with open(os.path.join(box, "_result.txt"), "a", encoding="utf-8") as f:
            f.write(str(s))
            f.write("\n")
        return True


def chat_post(text, source="", silent=False):
    """Python→Kotlin：把一条主动消息写进 AI 聊天页（无头任务成果主动上屏，用户可接着聊）。
    text=成果正文；source=来源名（如 常驻问答/录制泛化），渲染成「来自 · <source>」结果条。
    silent=True 降为静默入栏通知（日报/挖掘摘要类，不响铃）；False 且非免打扰且非前台时响铃悬浮。
    免打扰时段（默认 22:00-07:00）/App 前台时降为静默入栏——永远留系统通知痕迹，只降档不吞掉。
    返回解析后的 dict（ok/sessionId 或 error）。"""
    resp = _bridge.get_bridge().chat.post(str(text), str(source), bool(silent))
    try:
        return json.loads(resp)
    except Exception:
        return {"ok": False, "error": "bad json: %s" % resp}

