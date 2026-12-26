# pyext/__init__.py —— PyAssist 纯 Python 增强库：KV 持久化 / 分级日志 / HTTP / 无障碍高阶 / 运行工具 / 手势 / 系统 / 媒体 / 设备 / 通信 / 蓝牙 / 脚本专属存储 / 语音合成 / 全局弹窗 / 文件操作 / Shell / 日历
from . import store, logx, http, a11y, util, gesture, system, media, dev, comm, bt, dstore, voice, popup, fileops, shell, calendar


def __getattr__(name):
    """子模块懒加载（PEP 562）：`import pyext` 后直接 pyext.dspace / pyext.vision 等属性访问可用，
    不在本文件 eager 名单里的模块首次访问才 import，避免启动开销与 import 时副作用。
    （2026-09-16 真机案例：webapp 脚本 `import pyext` 后调 pyext.dspace 报 has no attribute）"""
    import importlib
    try:
        return importlib.import_module('.' + name, __name__)
    except ImportError:
        raise AttributeError("module 'pyext' has no attribute %r" % name)
