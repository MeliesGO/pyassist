# dstore.py —— 脚本专属结构化存储：每个脚本一个 JSON 小数据库（files/scriptdata/{脚本id}.json），
# 数据在 App 底部导航「数据」页可视化展示，不用再去日志里翻 print 输出。
#
# 用法：
#   from pyext import dstore
#   dstore.set("last_run", "2026-07-30 07:00")        # 写键值（value 需 JSON 可序列化）
#   dstore.append("codes", {"code": "A123", "from": "顺丰"})  # 追加到列表（收集型场景）
#   dstore.get("last_run")                            # 读
#   dstore.delete("key") / dstore.clear() / dstore.keys()
import json
import os
import sys
import threading
import time

_lock = threading.RLock()  # 可重入：append 内部会再调 set/get，普通 Lock 会自死锁


def _script_id():
    """脚本 id（数据页契约 = 数字 id）：优先 extras 注入的 __script_id（ExecutionBus/agent run_script
    在工作区时代的权威值；0/缺=非脚本上下文回落）；兜底 __main__ 文件 basename（旧格式 files/scripts/{id}.py
    恰好也是数字 id——兜底即旧行为）。2026-09 普查实证：旧代码只认 basename，工作区时代它是脚本名——
    数据页（只认 {数字}.json）全面不可见、删脚本数据残留、改名即孤儿。"""
    try:
        from pyassist import _bridge
        sid = int(_bridge.extras().get("__script_id", 0) or 0)
        if sid > 0:
            return str(sid)
    except Exception:
        pass
    try:
        path = sys.modules["__main__"].__file__
        return os.path.splitext(os.path.basename(path))[0]
    except Exception:
        return "misc"


def _file():
    home = os.environ.get("HOME", ".")
    d = os.path.join(home, "scriptdata")
    os.makedirs(d, exist_ok=True)
    sid = _script_id()
    target = os.path.join(d, sid + ".json")
    # P0 残留迁移（best-effort）：工作区时代曾按脚本名落盘的 <名称>.json，
    # 权威数字 id 文件不存在而名字文件在 → 改名接续，用户已有数据不孤儿化
    if not os.path.isfile(target):
        try:
            base = os.path.splitext(os.path.basename(sys.modules["__main__"].__file__))[0]
            legacy = os.path.join(d, base + ".json")
            if sid != base and os.path.isfile(legacy):
                os.replace(legacy, target)
        except Exception:
            pass
    return target


def _load():
    # ⚠️ 不做跨调用缓存：解释器进程常驻，多个脚本共用同一进程执行，
    # 缓存会把上一个脚本的数据带进下一个脚本的文件（真机踩过）。文件很小，每次直读。
    try:
        with open(_file(), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _save(data):
    tmp = _file() + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(tmp, _file())  # 原子替换，中途杀进程不留半个文件


def set(key, value):
    """写入键值并记录写入时间（数据页按时间展示）。"""
    with _lock:
        data = _load()
        data[key] = {"value": value, "ts": int(time.time() * 1000)}
        _save(data)


def get(key, default=None):
    item = _load().get(key)
    return item["value"] if item else default


def append(key, item, max_len=1000):
    """把 item 追加到 key 对应的列表末尾；超长截断保留最新 max_len 条。"""
    with _lock:
        cur = get(key, [])
        if not isinstance(cur, list):
            cur = [cur]
        cur.append(item)
        set(key, cur[-max_len:])


def delete(key):
    with _lock:
        data = _load()
        if data.pop(key, None) is not None:
            _save(data)


def clear():
    with _lock:
        _save({})


def keys():
    return list(_load().keys())
