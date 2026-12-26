# pyext/dev.py —— 设备信息：屏幕尺寸 / WiFi SSID / 铃声模式 / 亮度 / 定位
# 依赖 Kotlin 侧 DeviceApi（bridge.device，调用方向：Python → Kotlin）；
# 权限缺失时底层返回空串/false/-1，本模块原样透传，不抛异常
import json

from pyassist import _bridge


def _dev():
    return _bridge.get_bridge().device


def screen_size():
    """屏幕尺寸 (宽, 高)，单位像素"""
    return int(_dev().screenWidth()), int(_dev().screenHeight())


def wifi_ssid():
    """已连接 WiFi 的 SSID；无定位权限/未连接时返回空串"""
    return _dev().wifiSsid() or ""


def ringer_mode():
    """铃声模式：0 静音 / 1 震动 / 2 响铃"""
    return int(_dev().ringerMode())


def set_ringer_mode(mode):
    """设置铃声模式（0 静音 / 1 震动 / 2 响铃）；DND 限制等导致失败返回 False"""
    return bool(_dev().setRingerMode(int(mode)))


def brightness():
    """系统亮度 0-255；读不到返回 -1"""
    return int(_dev().brightness())


def set_brightness(v):
    """设置系统亮度（截断到 0-255）；未授予「写入系统设置」返回 False"""
    return bool(_dev().setBrightness(int(v)))


def location():
    """最近一次已知定位 {"lat":.., "lng":.., "provider":..}；
    无定位权限或无任何缓存定位（室内常见）时返回 None"""
    raw = _dev().locationJson()
    if not raw:
        return None
    try:
        return json.loads(raw)
    except ValueError:
        return None
