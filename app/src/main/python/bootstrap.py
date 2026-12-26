# bootstrap.py —— Python 环境引导：输出重定向 + sys.path 注入
import contextlib
import sys
import io
import os
import threading

class _KotlinStream(io.TextIOBase):
    """把 print/异常输出转发给 Kotlin 回调；支持线程局部捕获栈（并发 pip 安装互不串台）。调用方向：Python → Kotlin"""
    def __init__(self, callback, tag):
        self._cb = callback
        self._tag = tag
        self._local = threading.local()

    def _stack(self):
        stack = getattr(self._local, "captures", None)
        if stack is None:
            stack = []
            self._local.captures = stack
        return stack

    @contextlib.contextmanager
    def capture(self, buf):
        stack = self._stack()
        stack.append(buf)
        try:
            yield
        finally:
            if stack and stack[-1] is buf:
                stack.pop()
            else:
                for i in range(len(stack) - 1, -1, -1):
                    if stack[i] is buf:
                        del stack[i]
                        break

    def write(self, s):
        stack = self._stack()
        if stack:
            target = stack[-1]
            target.write(s)
            return len(s) if s else 0
        if s:
            self._cb.onOutput(self._tag, s)   # Kotlin 侧 OutputCallback 接口
        return len(s) if s else 0

    def flush(self):
        stack = self._stack()
        if stack:
            target = stack[-1]
            try:
                target.flush()
            except Exception:
                pass

@contextlib.contextmanager
def capture_output(buf):
    """线程局部捕获 stdout/stderr 到 buf（不替换全局 sys.stdout/stderr）。非 _KotlinStream
    环境（host 单线程测试）回落临时全局重定向，退出恢复。"""
    streams = []
    for s in (sys.stdout, sys.stderr):
        if isinstance(s, _KotlinStream) and s not in streams:
            streams.append(s)
    if streams:
        with contextlib.ExitStack() as stack:
            for s in streams:
                stack.enter_context(s.capture(buf))
            yield
        return
    old_stdout, old_stderr = sys.stdout, sys.stderr
    sys.stdout = sys.stderr = buf
    try:
        yield
    finally:
        sys.stdout = old_stdout
        sys.stderr = old_stderr

def setup(scripts_dir, pylibs_dir, workspace_dir, stdout_cb, stderr_cb, checkpoint_dir=None):
    """由 Kotlin 调用一次。参数均为 str / OutputCallback 代理对象。
    checkpoint_dir：长任务 checkpoint 目录（filesDir/checkpoints），注入 env 供 pyassist.checkpoint 使用。"""
    for p in (pylibs_dir, scripts_dir, workspace_dir):
        if p not in sys.path:
            sys.path.insert(0, p)
    os.makedirs(workspace_dir, exist_ok=True)
    os.chdir(workspace_dir)
    if checkpoint_dir:
        os.makedirs(checkpoint_dir, exist_ok=True)
        os.environ["PYASSIST_CHECKPOINT_DIR"] = checkpoint_dir
    sys.stdout = _KotlinStream(stdout_cb, "OUT")
    sys.stderr = _KotlinStream(stderr_cb, "ERR")
    return True
