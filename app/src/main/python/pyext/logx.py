# pyext/logx.py —— 分级日志：print 输出 [HH:MM:SS] [LEVEL] [tag] msg；e 级同时落盘 workspace/logs/error.log
import os
import threading
import time

_DIR = "logs"
_ERROR_LOG = os.path.join(_DIR, "error.log")
_MAX_BYTES = 512 * 1024  # error.log 体积上限，超过则截断
_lock = threading.Lock()


def _truncate_if_needed(path):
    """文件超过 512KB 时截断、保留尾部一半，防止无限膨胀"""
    try:
        size = os.path.getsize(path)
    except OSError:
        return
    if size <= _MAX_BYTES:
        return
    with open(path, "rb") as f:
        f.seek(size - size // 2)
        tail = f.read()
    with open(path, "wb") as f:
        f.write(tail)


class _Logger:
    """按 tag 输出分级日志：i/w 仅 print，e 同时追加到 error.log"""

    def __init__(self, tag):
        self._tag = tag

    def _fmt(self, level, msg):
        return "[{}] [{}] [{}] {}".format(time.strftime("%H:%M:%S"), level, self._tag, msg)

    def i(self, msg):
        print(self._fmt("I", msg))

    def w(self, msg):
        print(self._fmt("W", msg))

    def e(self, msg):
        line = self._fmt("E", msg)
        print(line)
        with _lock:
            os.makedirs(_DIR, exist_ok=True)
            _truncate_if_needed(_ERROR_LOG)
            with open(_ERROR_LOG, "a", encoding="utf-8") as f:
                f.write(line + "\n")


def get(tag):
    """获取指定 tag 的 Logger（轻量无状态，随用随取）"""
    return _Logger(tag)
