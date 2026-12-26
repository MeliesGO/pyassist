# pyext/media.py —— 媒体控制：播放暂停 / 切歌 / 媒体音量
# 依赖 Kotlin 侧 MediaApi（bridge.media，调用方向：Python → Kotlin）；
# 媒体会话经通知监听权限读取，无活跃会话时控制类函数返回 False
from pyassist import _bridge


def _media():
    return _bridge.get_bridge().media


def play_pause():
    """播放/暂停切换；无活跃媒体会话返回 False"""
    return bool(_media().playPause())


def next():
    """下一曲；无活跃媒体会话返回 False"""
    return bool(_media().next())


def previous():
    """上一曲；无活跃媒体会话返回 False"""
    return bool(_media().previous())


def volume_up():
    """媒体音量加一格（显示系统音量条）"""
    _media().volumeUp()


def volume_down():
    """媒体音量减一格（显示系统音量条）"""
    _media().volumeDown()


def set_volume(level):
    """设置媒体音量，越界自动截断到 [0, 最大值]；异常返回 False"""
    return bool(_media().setVolume(int(level)))


def get_volume():
    """当前媒体音量"""
    return int(_media().getVolume())


def get_max_volume():
    """媒体音量最大值"""
    return int(_media().getMaxVolume())
