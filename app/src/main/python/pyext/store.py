# pyext/store.py —— KV 持久化：单文件 workspace/pyext_store.json，mtime 失效读缓存 + 原子写
# （脚本 cwd 即 files/workspace，见 bootstrap.py 的 os.chdir；单进程单线程执行，threading.Lock 足够）
import json
import os
import threading

_FILE = "pyext_store.json"
_lock = threading.Lock()
_cache = None       # None 表示尚未从磁盘加载
_cache_mtime = -2   # 上次加载时文件的 mtime（-2 强制首载）


def _load():
    """磁盘 → 内存缓存；mtime 变化自动重载——设置页（主进程 EmbeddingBackendStore）改写后，
    长驻 :py 不再拿陈旧快照整文件回写把 UI 的改动冲掉（2026-09 普查 #11 实证）。
    文件损坏/不存在按空表继续，不崩溃。"""
    global _cache, _cache_mtime
    try:
        mt = os.path.getmtime(_FILE)
    except OSError:
        mt = -1
    if _cache is not None and mt == _cache_mtime:
        return
    _cache = {}
    _cache_mtime = mt
    if mt >= 0:
        try:
            with open(_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict):
                _cache = data
        except (ValueError, OSError):
            pass


def _save():
    """原子写：先写 .tmp 再 os.replace，避免中途崩溃留下半个文件；
    写后同步缓存 mtime（自己刚写的不会被误判成外部变更触发重载）。"""
    global _cache_mtime
    tmp = _FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(_cache, f, ensure_ascii=False)
    os.replace(tmp, _FILE)
    try:
        _cache_mtime = os.path.getmtime(_FILE)
    except OSError:
        _cache_mtime = -1


def get(key, default=None):
    """读 key 的值，不存在返回 default"""
    with _lock:
        _load()
        return _cache.get(key, default)


def set(key, value):
    """写 key 并立即落盘（value 须可 JSON 序列化）"""
    with _lock:
        _load()
        _cache[key] = value
        _save()


def delete(key):
    """删除 key；不存在则无副作用"""
    with _lock:
        _load()
        if key in _cache:
            del _cache[key]
            _save()


def keys():
    """返回全部 key 的列表"""
    with _lock:
        _load()
        return list(_cache.keys())


def clear():
    """清空全部数据并落盘"""
    with _lock:
        _load()
        _cache.clear()
        _save()
