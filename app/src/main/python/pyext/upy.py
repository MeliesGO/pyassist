# pyext/upy.py —— Ubuntu 常驻 Python worker（upy）客户端。
# 调用方向：Chaquopy(:py) → 127.0.0.1:8899（proot Ubuntu 内 upy_worker.py，TCP HTTP JSON）。
# 每次调用前先经 _bridge.ubuntu.ensureWorker()（Python → Kotlin UbuntuApi，runBlocking 包装）
# 保证 worker 已起（懒起/幂等/死亡重起）；网络异常/超时一律返回 {"ok": False, "error": ...} 不抛异常。
# 成功响应 {"ok": True, "result": ...}——result 是执行结果本体（JSON 反序列化后的对象）。
import itertools
import json
import urllib.error
import urllib.request

from pyassist import _bridge

_PORT = 8899                      # 与 Kotlin UpyWorkerCore.WORKER_PORT 一致（双端契约）
_BASE = "http://127.0.0.1:%d" % _PORT
_ids = itertools.count(1)


def _ensure_worker():
    """Python → Kotlin：UbuntuApi.ensureWorker()；返回 (ok, error)。"""
    try:
        raw = _bridge.get_bridge().ubuntu.ensureWorker()
    except Exception as e:
        return False, "ensureWorker 桥调用失败: %s" % e
    try:
        r = json.loads(raw or "{}")
    except ValueError:
        return False, "ensureWorker 桥返回不可解析"
    if r.get("ok"):
        return True, None
    return False, r.get("error") or "worker 未就绪（Ubuntu 环境未装/拉起失败）"


def worker_status():
    """Python → Kotlin：worker 状态 dict（env_ready/script_installed/model_installed/healthy/health）；
    桥失败返回 None"""
    try:
        raw = _bridge.get_bridge().ubuntu.workerStatus()
    except Exception:
        return None
    try:
        return json.loads(raw) if raw else None
    except ValueError:
        return None


def _post(payload, timeout, base):
    req = urllib.request.Request(
        base + "/call", data=json.dumps(payload).encode("utf-8"),
        method="POST", headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def call(code, timeout=30, base=None):
    """在 worker 执行 Python 代码：表达式 eval 取值；语句序列 exec 后取命名空间里的 result 变量。
    返回 {"ok": True, "result": 结果本体} 或 {"ok": False, "error": ...}（网络异常/超时也不抛异常）。"""
    ok, err = _ensure_worker()
    if not ok:
        return {"ok": False, "error": err}
    try:
        return _post({"id": next(_ids), "code": str(code)}, timeout, base or _BASE)
    except Exception as e:
        return {"ok": False, "error": "%s: %s" % (type(e).__name__, e)}


def call_func(func, timeout=30, base=None, **params):
    """调用 worker 内函数（预置 embed，或此前 code 模式 def 的函数）：func(**params)。
    返回 {"ok": True, "result": 结果本体} 或 {"ok": False, "error": ...}（不抛异常）。"""
    ok, err = _ensure_worker()
    if not ok:
        return {"ok": False, "error": err}
    payload = {"id": next(_ids), "func": str(func), "params": params}
    try:
        return _post(payload, timeout, base or _BASE)
    except Exception as e:
        return {"ok": False, "error": "%s: %s" % (type(e).__name__, e)}
