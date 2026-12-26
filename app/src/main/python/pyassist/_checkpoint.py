# pyassist/_checkpoint.py —— 长任务断点续跑（checkpoint/resume）协议脚本侧实现。
# 语义（与 ExecutionBus 续跑判定同一契约，向量 tools/tests/vectors/resume_chain.json）：
#   checkpoint(state)   持久化 JSON 可序列化状态 → 标记本脚本「有未完任务」
#   checkpoint(None)    等价 checkpoint_done()（清除语义）
#   checkpoint_done()   全部完成 → 删除 checkpoint，此后超时不再续跑
#   resume_state()      取回上次 checkpoint 的 state（无则 None）
# 存储：filesDir/checkpoints/<scriptId>.json（⚠️ 文档外决策：checkpoint 是运行时状态，
# 不进工作区——SAF 根下 Python 无真实路径可写；filesDir 双进程同路径，主进程续跑判定直接读）。
# 续跑由主进程 ExecutionBus 驱动：TIMEOUT 且 checkpoint 存在且段数未达上限 → 同脚本同触发源
# 重跑，extras 注入 resume=1 / resume_seg=N / resume_chain=<链 id>。
import json
import os
import tempfile
import time

from . import _bridge

# checkpoint 目录的环境变量键（bootstrap.setup 注入；契约常量，与 Kotlin CheckpointStore.DIR_ENV 一致）
DIR_ENV = "PYASSIST_CHECKPOINT_DIR"


def _dir():
    """checkpoint 目录：env 优先，缺省回落 cwd/.checkpoints（桌面端/降级兜底）。"""
    d = os.environ.get(DIR_ENV) or os.path.join(os.getcwd(), ".checkpoints")
    os.makedirs(d, exist_ok=True)
    return d


def _path():
    """本脚本的 checkpoint 文件路径；非脚本执行上下文（无 __script_id）返回 None。"""
    sid = _bridge.extras().get("__script_id", 0)
    try:
        sid = int(sid)
    except (TypeError, ValueError):
        sid = 0
    if sid <= 0:
        return None
    return os.path.join(_dir(), "%d.json" % sid)


def checkpoint(state):
    """保存断点状态（须 JSON 可序列化，建议 dict）。state=None 等价 checkpoint_done()。
    返回是否写入成功；非脚本执行上下文返回 False。"""
    if state is None:
        return checkpoint_done()
    p = _path()
    if not p:
        return False
    # 原子写（tmp + replace）：超时强杀可能落在写途中，半截 JSON 会污染下一段的 resume_state
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(p), prefix=".ckpt-", suffix=".tmp")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump({"state": state, "updated_at": time.time()}, f, ensure_ascii=False)
    os.replace(tmp, p)
    return True


def checkpoint_done():
    """完成信号：删除 checkpoint。此后即使超时也不再续跑。幂等，返回 True。"""
    p = _path()
    if p and os.path.isfile(p):
        try:
            os.remove(p)
        except OSError:
            pass
    return True


def resume_state():
    """取回上次 checkpoint 的 state（无/损坏/非执行上下文均返回 None）。
    任何时候可读：不止 resume=1 的续跑段——进程被杀后下次手动重跑也能自检续做。"""
    p = _path()
    if not p or not os.path.isfile(p):
        return None
    try:
        with open(p, encoding="utf-8") as f:
            return json.load(f).get("state")
    except (OSError, ValueError):
        return None
