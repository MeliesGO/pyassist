# pyext/taskctx.py —— 任务上下文（评审 A1 输出归属 + Phase 1 任务级取消）。
# 一条执行任务 = 一个 TaskContext(log_id, outbox, extras, CancelToken)，经 contextvars 挂在
# 执行线程/派生线程上；runner 建立一次，守护线程 bind_thread 共享同一对象（输出归属、产物
# 目录、触发参数、取消令牌一起透传）。取消两层：协作式 check_cancel/sleep，以及 ctypes
# PyThreadState_SetAsyncExc 向任务线程注入 ScriptCancelled（不可用时由 runner 的
# cancel_trace 用 sys.settrace 兜底）。
# 调用方向：set/clear/check_cancel/cancel 由 runner/PythonExecutor 控制通道（Kotlin→Python）调；
# bind_thread/unbind_thread 由 assistant/agent 守护线程调；set_bridge 由 Kotlin init 注入一次。
import contextlib
import collections
import ctypes
import builtins
import os
import sys
import threading
import time

try:
    import contextvars
except ImportError:  # pragma: no cover - Python 3.7+ 恒有
    contextvars = None

CANCELLED_MESSAGE = "任务已取消"

_bridge = None
_lock = threading.RLock()
_tasks = {}                     # log_id -> TaskContext
_pending_cancel = set()         # 尚未 set 的任务被抢先取消（排队中）
_finished_order = collections.OrderedDict()  # 最近结束的 log_id，防迟到取消留 pending
_cvar = contextvars.ContextVar("pyassist_taskctx", default=None) if contextvars else None
_inject_checked = False
_inject_fn = None
_inject_lock = threading.Lock()


class ScriptCancelled(BaseException):
    """任务级取消信号（BaseException：不被脚本常规 except Exception 吞掉）。"""


class CancelToken:
    """任务取消令牌：flag + 事件等待 + 已登记线程集合（供异步异常注入）。"""

    def __init__(self):
        self.event = threading.Event()
        self._threads = builtins.set()
        self._lock = threading.Lock()

    def set(self):
        self.event.set()

    def is_set(self):
        return self.event.is_set()

    def register_thread(self, tid=None):
        with self._lock:
            self._threads.add(tid if tid is not None else threading.get_ident())

    def unregister_thread(self, tid=None):
        with self._lock:
            self._threads.discard(tid if tid is not None else threading.get_ident())

    def threads(self):
        with self._lock:
            return list(self._threads)


class TaskContext:
    __slots__ = ("log_id", "outbox", "extras", "token")

    def __init__(self, log_id=None, outbox=None, extras=None, token=None):
        self.log_id = log_id or None
        self.outbox = outbox or None
        self.extras = dict(extras or {})
        self.token = token or CancelToken()


def set_bridge(b):
    """由 Kotlin 调用一次（引擎 init 阶段）：注入归属注册桥（engine/TaskAttribution）。"""
    global _bridge
    _bridge = b


def current():
    """当前线程/协程的任务上下文对象；无上下文返回 None。"""
    if _cvar is None:
        return None
    return _cvar.get()


def set(log_id, outbox=None, extras=None):
    """由 runner 在执行线程建立任务上下文；log_id 有值时登记注册表以接收取消请求。
    排队期间已被取消（_pending_cancel）则新令牌直接置位，任务启动即协作退出。"""
    lid = log_id or None
    token = CancelToken()
    ctx = TaskContext(lid, outbox=outbox, extras=extras, token=token)
    with _lock:
        _finished_order.pop(lid, None) if lid else None
        if lid:
            pending = lid in _pending_cancel
            _pending_cancel.discard(lid)
            if pending:
                token.set()
            _tasks[lid] = ctx
        if _cvar is not None:
            _cvar.set(ctx)
        if lid:
            token.register_thread()
    return ctx


def get():
    """当前线程的任务 logId；无任务上下文返回 None。"""
    ctx = current()
    return ctx.log_id if ctx is not None else None


def clear():
    """清除当前线程任务上下文并注销任务注册表（runner finally 调用；线程复用防串台）。"""
    ctx = current()
    if ctx is not None:
        if ctx.log_id:
            with _lock:
                if _tasks.get(ctx.log_id) is ctx:
                    _tasks.pop(ctx.log_id, None)
                _pending_cancel.discard(ctx.log_id)
                _finished_order[ctx.log_id] = None
                while len(_finished_order) > 256:
                    _finished_order.popitem(last=False)
            ctx.token.unregister_thread()
    if _cvar is not None:
        _cvar.set(None)


def bind_thread(log_id=None):
    """守护线程入口：透传任务上下文——共享父任务上下文对象（logId/outbox/extras/取消令牌），
    并向 Kotlin 注册「本线程 → logId」。log_id 缺省取当前线程已 set 的值；无父上下文时建独立
    临时上下文（host 测试先例）。无桥（host 测试）只落上下文，不报错。"""
    lid = log_id if log_id is not None else get()
    with _lock:
        ctx = _tasks.get(lid) if lid else None
        if ctx is None:
            ctx = TaskContext(lid)
        if _cvar is not None:
            _cvar.set(ctx)
        if lid:
            ctx.token.register_thread()
    bound = False
    if lid and _bridge is not None:
        try:
            _bridge.bindThread(lid)   # Python→Kotlin：TaskAttribution.bindThread
            bound = True
        except Exception as e:
            print("[taskctx] 线程归属注册失败（本线程输出将按无归属丢弃）: %s" % e)
    _tls_bound().value = bound


def unbind_thread():
    """守护线程出口：注销 Kotlin 线程表登记并清当前线程上下文（不清任务注册表，父任务仍在跑）。"""
    bridge_bound = _tls_bound().value
    if bridge_bound and _bridge is not None:
        try:
            _bridge.unbindThread()    # Python→Kotlin：TaskAttribution.unbindThread
        except Exception:
            pass
    ctx = current()
    if ctx is not None and ctx.log_id:
        ctx.token.unregister_thread()
    _tls_bound().value = False
    if _cvar is not None:
        _cvar.set(None)


_bound_tls = threading.local()


def _tls_bound():
    return _bound_tls


def is_cancelled():
    ctx = current()
    return bool(ctx is not None and ctx.token is not None and ctx.token.is_set())


def check_cancel():
    """协作式取消检查：当前任务令牌已置位则抛 ScriptCancelled。"""
    if is_cancelled():
        raise ScriptCancelled(CANCELLED_MESSAGE)


def sleep(seconds):
    """可取消的 sleep：等待取消事件（置位立即抛 ScriptCancelled）；无上下文回落 time.sleep。"""
    if seconds is None or seconds <= 0:
        check_cancel()
        return
    ctx = current()
    if ctx is None or ctx.token is None:
        time.sleep(seconds)
        return
    if ctx.token.event.wait(seconds):
        raise ScriptCancelled(CANCELLED_MESSAGE)


def _load_inject_fn():
    global _inject_checked, _inject_fn
    if _inject_checked:
        return _inject_fn
    with _inject_lock:
        if _inject_checked:
            return _inject_fn
        fn = None
        try:
            candidate = getattr(ctypes.pythonapi, "PyThreadState_SetAsyncExc")
            candidate.argtypes = [ctypes.c_ulong, ctypes.py_object]
            candidate.restype = ctypes.c_int
            fn = candidate
        except Exception:
            fn = None
        _inject_fn = fn
        _inject_checked = True
    return fn


def _inject_thread(tid):
    fn = _load_inject_fn()
    if fn is None or not tid:
        return False
    try:
        res = fn(ctypes.c_ulong(tid), ScriptCancelled)  # Python 线程状态注入异步异常
        if res > 1:
            fn(ctypes.c_ulong(tid), None)
            return False
        return res == 1
    except Exception:
        return False


def async_exc_available():
    return _load_inject_fn() is not None


def cancel(log_id):
    """由 PythonExecutor 独立控制线程调用（Kotlin→Python）：置位任务取消令牌并向任务已登记
    线程注入 ScriptCancelled。返回 True 表示任务上下文存在（已置位）；False 表示任务尚未启动
    （记入 _pending_cancel，启动即取消）或已结束。"""
    if not log_id:
        return False
    with _lock:
        ctx = _tasks.get(log_id)
        if ctx is None:
            if log_id in _finished_order:
                return False
            _pending_cancel.add(log_id)
            return False
        ctx.token.set()
        tids = ctx.token.threads()
    me = threading.get_ident()
    for tid in tids:
        if tid != me:
            _inject_thread(tid)
    return True


@contextlib.contextmanager
def cancel_trace():
    """异步注入不可用时的兜底：给当前线程装 sys.settrace，逐行检查取消标志。"""
    if async_exc_available():
        yield
        return
    prev = sys.gettrace()

    def _trace(frame, event, arg):
        if event in ("call", "line"):
            check_cancel()
        return _trace

    sys.settrace(_trace)
    try:
        yield
    finally:
        sys.settrace(prev)


def task_outbox(log_id):
    """按 log_id 推导任务产物目录（当前 cwd 下 artifacts/outbox/<logId>）。"""
    if not log_id:
        return None
    return os.path.abspath(os.path.join("artifacts", "outbox", str(log_id)))
