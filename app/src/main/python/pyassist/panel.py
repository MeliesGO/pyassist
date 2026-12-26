# pyassist/panel.py —— 面板状态回流 API + 面板私有数据层（面板 4.0 R1）。
# 调用方向：Python → 状态快照文件（Kotlin PanelScreen 的 FileObserver 监听刷新卡面）。
# 面板上下文（__panel_id / __panel_state_dir）由 Kotlin 执行入口注入 extras，脚本无需感知；
# 非面板触发（手动跑/cron/事件）调用本模块为无害 no-op，返回 False/None。
#
# 存储决策树（写脚本前照这个选，别存错地方）：
# - 卡面显示的状态（绑定 stateKey/binding）→ set/get（字符串、写完卡面会刷新）
# - 面板私有数据（历史记录/聚合结果/面板配置，本面板下所有脚本共享）→ data_set/data_get/...
#   注：列表键（data_append 产物）会被 Kotlin 状态装载以 JSON 数组字符串并轨进卡面状态图，
#   组合卡 list 原语据此渲染历史记录——想喂列表卡用 data_append，别用 set
# - 全局跨面板共享 → pyext.store；单个脚本私有 → pyext.dstore
import fcntl
import json
import os
import threading

LOG_MAX_LINES = 50
DATA_MAX_BYTES = 256 * 1024   # 数据层配额（每面板，超限写入拒绝并提示）
DATA_KEY_MAX_LEN = 500        # data_append 单键最大条数（超限自动丢最旧）

# :py 进程内单写者锁：执行线程池 3 线程可能并发 set/log/data_*，
# 读-改-写全程持锁防互相覆盖（修调研报告 B7 并发丢值；写前重读兼顾 Kotlin 远程合并写）
_STATE_LOCK = threading.RLock()


def _extras():
    try:
        from . import _bridge
        return _bridge.extras() or {}
    except Exception:
        return {}


def _state_file():
    """定位本面板的状态快照文件；非面板执行上下文返回 None。"""
    extras = _extras()
    if not extras:
        return None
    d = extras.get("__panel_state_dir")
    pid = extras.get("__panel_id")
    if not d or not pid:
        return None
    return os.path.join(d, str(pid) + ".json")


def _load(path):
    """读快照，坏文件/缺字段一律回到空结构（快照是缓存不是真相，容忍丢失）。"""
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            data.setdefault("values", {})
            data.setdefault("log", [])
            data.setdefault("data", {})
            return data
    except Exception:
        pass
    return {"values": {}, "log": [], "data": {}}


def _write_atomic(path, data):
    """tmp + rename 原子写，防 Kotlin 轮询读到半截 JSON。"""
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(tmp, path)


def _mutate(fn):
    """读-改-写事务（所有会改快照的入口统一走这里）：
    进程内 _STATE_LOCK 串行 + 跨进程文件锁（.lock 旁车文件，与 Kotlin writeStateFileSync 同一把）
    ——HTTP 源（Kotlin 写）与脚本快照（Python 写）并发不再互相覆盖（B7 跨进程根治）。
    注意必须用 fcntl.lockf（POSIX 记录锁）：Kotlin FileChannel.tryLock 走 fcntl(2)，
    而 flock(2) 是另一套互不相斥的锁命名空间（B5：此前用 flock 导致"同一把锁"名不副实）。
    fn(snap) 原地修改快照并返回 None 表示继续；返回错误字符串则中止（本函数返回 False）。"""
    path = _state_file()
    if not path:
        return False
    # 状态目录可能尚不存在（agent 试跑未打开过的 WebApp 容器等）——写前兜底创建
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with _STATE_LOCK:
        lockf = None
        try:
            lockf = open(path + ".lock", "w")
            fcntl.lockf(lockf, fcntl.LOCK_EX)
        except Exception:
            lockf = None  # fcntl 不可用/锁失败 → 退化为进程内锁语义
        try:
            for _ in range(3):  # 写失败（rename 竞争等）重试，重试时 fn 基于新读的快照重放
                snap = _load(path)
                err = fn(snap)
                if err is not None:
                    print("[panel] %s" % err)
                    return False
                try:
                    _write_atomic(path, snap)
                    return True
                except Exception as e:
                    print("[panel] 快照写入失败重试: %s" % e)
            return False
        finally:
            if lockf is not None:
                try:
                    fcntl.lockf(lockf, fcntl.LOCK_UN)
                    lockf.close()
                except Exception:
                    pass


def get(key, default=None):
    """读状态键（上次 set 的值）。非面板上下文或键不存在返回 default。
    注意：读到的是本机快照，多设备场景不代表远端真实状态。"""
    path = _state_file()
    if not path or not key:
        return default
    return _load(path)["values"].get(str(key), default)


def set(key, value):
    """写状态键（值统一转字符串存储，写完卡面会随之刷新）。成功 True；非面板上下文 False。"""
    if not key:
        return False

    def _fn(snap):
        snap["values"][str(key)] = str(value)
        return None

    return _mutate(_fn)


def log(text):
    """追加一行到面板输出卡（全面板共享一份日志，尾部保留 50 行）。成功 True。"""
    def _fn(snap):
        snap["log"].append(str(text))
        del snap["log"][:-LOG_MAX_LINES]
        return None

    return _mutate(_fn)


# ─── 数据层（面板 4.0 R1）：面板私有结构化数据，与卡面状态通道分离 ───
# 特性：任意可 JSON 序列化值（列表/对象/数字）、本面板下所有脚本共享、不触发卡面刷新、
#       每面板 256KB 配额；面板删除时随 panel_state 快照一并清理（Kotlin deletePanel 钩子）。

def data_set(key, value):
    """存面板私有数据（任意可 JSON 序列化值：列表/对象/数字），本面板下所有脚本共享，不触发卡面刷新。
    成功 True；非面板上下文/键为空/超配额/不可序列化返回 False（原因打日志）。"""
    if not key:
        return False

    def _fn(snap):
        data = dict(snap.get("data") or {})
        data[str(key)] = value
        try:
            blob = json.dumps(data, ensure_ascii=False)
        except (TypeError, ValueError) as e:
            return "data_set 值不可 JSON 序列化: %s" % e
        if len(blob.encode("utf-8")) > DATA_MAX_BYTES:
            return "data_set 超出面板数据配额（%dKB），请精简或清理 data_*" % (DATA_MAX_BYTES // 1024)
        snap["data"] = data
        return None

    return _mutate(_fn)


def data_get(key, default=None):
    """读面板私有数据（返回存入时的原类型：列表/对象/数字）。非面板上下文/键不存在返回 default。"""
    path = _state_file()
    if not path or not key:
        return default
    return (_load(path).get("data") or {}).get(str(key), default)


def data_append(key, item, max_len=DATA_KEY_MAX_LEN):
    """向面板数据层的列表键追加一条（键不存在或非列表则新建列表）；超 max_len 自动丢最旧。
    max_len<=0 表示不限制长度（此前 del lst[:-0] 等于 del lst[:0]，语义反了：想清空却一条不删）。
    典型用途：传感器历史（喂 sparkline 趋势原语）/操作流水（喂 list 历史列表原语——列表键会被
    Kotlin 并轨进卡面状态图，追加后卡面自动刷新）。成功 True。"""
    if not key:
        return False

    def _fn(snap):
        data = dict(snap.get("data") or {})
        lst = data.get(str(key))
        lst = lst if isinstance(lst, list) else []
        lst = lst + [item]
        if max_len > 0 and len(lst) > max_len:
            del lst[:-max_len]
        data[str(key)] = lst
        # #L10：与 data_set 同款配额闸（追加路径此前绕过 256KB 上限，与模块头声明不符）
        if len(json.dumps(data, ensure_ascii=False).encode("utf-8")) > DATA_MAX_BYTES:
            return "data_append 超出面板数据配额（%dKB），请精简或清理 data_*" % (DATA_MAX_BYTES // 1024)
        snap["data"] = data
        return None

    return _mutate(_fn)


def data_delete(key):
    """删除面板数据层的指定键；键不存在为无害操作。成功 True。"""
    if not key:
        return False

    def _fn(snap):
        data = dict(snap.get("data") or {})
        data.pop(str(key), None)
        snap["data"] = data
        return None

    return _mutate(_fn)


def data_keys():
    """列出面板数据层全部键（列表）。非面板上下文返回 []。"""
    path = _state_file()
    if not path:
        return []
    return sorted(((_load(path).get("data") or {})).keys())
