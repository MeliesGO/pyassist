# pyext/system.py —— 系统操作：全局导航 / 拉起应用 / 打开链接 / 分享文本 / 当前应用 / 设闹钟
# 全局导航走 Kotlin 侧 AccessibilityApi（调用方向：Python → Kotlin），未授权返回 False；
# 应用跳转走 AppApi（bridge.apps）
from pyassist import _bridge


def _acc():
    return _bridge.get_bridge().accessibility


def _apps():
    return _bridge.get_bridge().apps


def home():
    """回桌面；未授权返回 False"""
    return bool(_acc().home())


def recents():
    """打开最近任务；未授权返回 False"""
    return bool(_acc().globalRecents())


def notifications():
    """展开通知栏；未授权返回 False"""
    return bool(_acc().globalNotifications())


def quick_settings():
    """展开快捷设置；未授权返回 False"""
    return bool(_acc().globalQuickSettings())


def lock_screen():
    """锁屏；未授权返回 False"""
    return bool(_acc().globalLockScreen())


def launch(pkg):
    """按包名拉起应用主界面；包不存在/无启动页返回 False"""
    return bool(_apps().launch(pkg))


def open_url(url):
    """用系统浏览器/对应 App 打开 URL；无接收方返回 False"""
    return bool(_apps().openUrl(url))


def share_text(text):
    """调起系统分享面板分享文本；无接收方返回 False"""
    return bool(_apps().shareText(text))


def current_app():
    """当前前台应用包名；无障碍未授权返回空串"""
    return _apps().currentApp() or ""


def set_alarm(hour, minute, label=""):
    """经系统时钟 App 设闹钟（hour 24 小时制）；拉起失败返回 False"""
    return bool(_apps().setAlarm(hour, minute, label))
