# pyext/util.py —— 运行工具：异常通知装饰器 / 运行锁 / 配置合并
import functools
import json
import os
import time
from contextlib import contextmanager

from pyassist import notify

_LOCKS_DIR = ".locks"
_CONFIG_FILE = "config.json"


def notify_error(title="脚本出错"):
    """装饰器：被装饰函数抛异常时 notify(title, 异常摘要) 并原样 re-raise"""
    def decorator(func):
        @functools.wraps(func)
        def wrapper(*args, **kwargs):
            try:
                return func(*args, **kwargs)
            except Exception as e:
                try:
                    # 摘要截断，避免通知正文过长
                    notify(title, "{}: {}".format(type(e).__name__, e)[:200])
                except Exception:
                    pass  # 通知失败（如无通知权限）不掩盖原始异常
                raise
        return wrapper
    return decorator


@contextmanager
def locked(name, max_age=600):
    """运行锁：workspace/.locks/{name}.lock，内容为创建时间戳。
    锁存在且未超过 max_age 秒 → 视为已有实例在跑，抛 SystemExit 静默退出（防定时任务重入）；
    过期锁视为崩溃残留，回收后放行。锁文件退出时不删除，靠 max_age 判定生命周期。"""
    os.makedirs(_LOCKS_DIR, exist_ok=True)
    path = os.path.join(_LOCKS_DIR, name + ".lock")
    if os.path.exists(path):
        try:
            age = time.time() - os.path.getmtime(path)
        except OSError:
            age = float("inf")
        if age < max_age:
            raise SystemExit("pyext.locked：{} 锁未过期，本次退出".format(name))
        # 过期锁：上次运行崩溃残留，直接回收复用
    with open(path, "w", encoding="utf-8") as f:
        f.write(str(time.time()))
    yield


def config(defaults):
    """读 workspace/config.json 并与 defaults 合并（文件缺失的键用默认值）；
    文件不存在时按 defaults 生成一份，方便用户手动修改"""
    if not os.path.exists(_CONFIG_FILE):
        with open(_CONFIG_FILE, "w", encoding="utf-8") as f:
            json.dump(defaults, f, ensure_ascii=False, indent=2)
        return dict(defaults)
    try:
        with open(_CONFIG_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
    except (ValueError, OSError):
        data = {}
    if not isinstance(data, dict):
        data = {}
    merged = dict(defaults)
    merged.update(data)
    return merged
