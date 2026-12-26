# pyext/gesture.py —— 手势操作：点按 / 长按 / 滑动 / 滚动 / 文本注入
# 依赖 Kotlin 侧 AccessibilityApi 的 click/longClick/swipe/inputText（调用方向：Python → Kotlin）；
# 无障碍未授权时底层一律返回 False，不抛异常
from pyassist import _bridge


def _acc():
    return _bridge.get_bridge().accessibility


def tap(x, y):
    """屏幕绝对像素坐标点击；未授权返回 False"""
    return bool(_acc().click(x, y))


def long_press(x, y, hold_ms=800):
    """屏幕绝对像素坐标长按 hold_ms 毫秒；未授权返回 False"""
    return bool(_acc().longClick(x, y, hold_ms))


def swipe(x1, y1, x2, y2, duration_ms=300):
    """从 (x1, y1) 滑动到 (x2, y2)，时长 duration_ms 毫秒；未授权返回 False"""
    return bool(_acc().swipe(x1, y1, x2, y2, duration_ms))


def _screen_center_span():
    """屏幕中点横坐标 + 60% 高度滑动的起止纵坐标（尺寸经 bridge.device 读取，取不到退回常见竖屏尺寸）"""
    device = _bridge.get_bridge().device
    w = int(device.screenWidth())
    h = int(device.screenHeight())
    if w <= 0 or h <= 0:
        w, h = 1080, 2400
    return w // 2, int(h * 0.8), int(h * 0.2)


def scroll_down(duration_ms=300):
    """内容向下滚动（手指上滑）：屏幕中部、行程 60% 高度的 swipe 快捷封装"""
    cx, y_bottom, y_top = _screen_center_span()
    return swipe(cx, y_bottom, cx, y_top, duration_ms)


def scroll_up(duration_ms=300):
    """内容向上滚动（手指下滑）：屏幕中部、行程 60% 高度的 swipe 快捷封装"""
    cx, y_bottom, y_top = _screen_center_span()
    return swipe(cx, y_top, cx, y_bottom, duration_ms)


def input_text(text):
    """向当前焦点输入框注入文本（整体替换）；未授权或无焦点输入框返回 False"""
    return bool(_acc().inputText(text))
