# pyassist/_bridge.py —— 持有 Kotlin 注入的桥接对象。调用方向：Python → Kotlin
import os
import threading

_bridge = None

# 旧版线程本地槽（兼容 host/测试直接 set_extras/set_outbox 而不经 runner 任务上下文的调用）；
# 正常执行路径一律由 pyext.taskctx 任务上下文承载，并发任务互不串味。
_extras = threading.local()
_outbox = threading.local()


def set_bridge(b):
    global _bridge
    _bridge = b

def set_extras(d):
    """Kotlin→runner→此处：登记本次执行的触发上下文（任务上下文优先，旧 TLS 兜底）。"""
    from pyext import taskctx
    ctx = taskctx.current()
    if ctx is not None:
        ctx.extras = dict(d or {})
    else:
        _extras.data = d or {}


def set_outbox(path):
    """Kotlin→runner→此处：登记本次执行的产物目录（任务上下文优先，旧 TLS 兜底）。"""
    from pyext import taskctx
    ctx = taskctx.current()
    if ctx is not None:
        ctx.outbox = path or None
    else:
        _outbox.path = path


def get_outbox():
    """本次执行的产物目录：任务上下文 outbox 优先，缺省按 logId 推导 artifacts/outbox/<id>；
    旧线程本地与 env PYASSIST_OUTBOX 仅作桌面/测试只读兜底，未在执行中返回 None。"""
    from pyext import taskctx
    ctx = taskctx.current()
    if ctx is not None:
        if ctx.outbox:
            return ctx.outbox
        if ctx.log_id:
            return taskctx.task_outbox(ctx.log_id)
    return getattr(_outbox, "path", None) or os.environ.get("PYASSIST_OUTBOX") or None


def get_bridge():
    if _bridge is None:
        raise RuntimeError("pyassist 未初始化：脚本必须在 PyAssist 内运行")
    return _bridge

def extras():
    """本次执行的触发上下文（任务上下文优先，旧 TLS 兜底）；未在执行中调用返回 {}。"""
    from pyext import taskctx
    ctx = taskctx.current()
    if ctx is not None:
        return dict(ctx.extras)
    return dict(getattr(_extras, "data", None) or {})
