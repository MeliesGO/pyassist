# pyext/agentckpt.py —— agent 任务（internal:assistant 通道）断点续跑包维护。
# 背景：脚本侧续跑协议（pyassist/_checkpoint.py）按 __script_id>0 建档，agent 任务走
# internal:assistant 哨兵（scriptId≤0）进不了续跑；且 agent 的计划/进度只在内存
# （agent._PLAN_TLS 线程本地），30 分钟超时强杀后整段成果蒸发，用户只能手动说「继续」。
# 本模块在每段运行期间维护续跑包 filesDir/checkpoints/agent_<chainId>.json
# （目录解析复用 pyassist._checkpoint._dir() 语义；链 id 首段=本任务 logId，续跑段继承
# extras resume_chain——段间 logId 会变，链 id 不变，故文件名钉链 id 不钉 logId）：
#   {"task", "extras"(关键键白名单子集), "plan"(update_plan 最新步骤表),
#    "progress"(由 plan 派生的每步状态+证据汇总), "seg", "updated_at"}
# 生命周期：agent.run 入口 begin() 建档 → update_plan 时 on_plan() 刷新 →
#   任务正常/失败收尾（assistant._work finally）clear() 删除（= checkpoint_done 语义）；
#   超时强杀线程猝死、finally 不执行 → 文件残留 → 主进程 ExecutionBus 判定换段续跑。
# 写入一律 best-effort 静默降级（不炸 agent 主流程）；原子写（tmp+replace）防强杀半截 JSON。
# 契约向量 tools/tests/vectors/resume_chain.json「agent_resume」节，对拍 tools/tests/test_agentckpt.py。
import json
import os
import tempfile
import threading
import time

from pyassist import _checkpoint

# 续跑包文件名前缀（契约常量，与 Kotlin CheckpointStore.AGENT_FILE_PREFIX 一致）
FILE_PREFIX = "agent_"

# extras 关键键白名单（续跑重建上下文用；voice_command 即 task 不重复存，history/scripts 等
# 大体积键不存——续跑段由主进程原样重发原 extras，这里只留排障/注入要看的身份键）
EXTRAS_WHITELIST = ("voice_config", "skill_template", "skill_name", "trigger", "auto_allow",
                    "chat_post", "chat_silent", "persona_name", "persona_prompt")

# 续跑包线程本地上下文（与 agent._PLAN_TLS 同套路：顶层 agent 线程 begin() 建档；
# delegate 子代理/工具 worker 线程无此上下文，on_plan 自动 no-op，子计划不污染主任务续跑包）
_TLS = threading.local()


def _path(chain_id):
    """续跑包路径；链 id 非法（空/含路径分隔符）返回 None。"""
    chain = str(chain_id or "").strip()
    if not chain or "/" in chain or "\\" in chain:
        return None
    return os.path.join(_checkpoint._dir(), "%s%s.json" % (FILE_PREFIX, chain))


def _progress_of(plan):
    """由计划派生的进度汇总（续跑注入/排障用）：'已完成 x/y 步；当前推进：第n步「…」'。"""
    steps = [s for s in (plan or []) if isinstance(s, dict)]
    if not steps:
        return ""
    done = sum(1 for s in steps if s.get("status") == "done")
    cur = next((s for s in steps if s.get("status") == "in_progress"), None)
    line = "已完成 %d/%d 步" % (done, len(steps))
    if cur:
        line += "；当前推进：「%s」" % str(cur.get("text") or "")[:60]
    return line


def _write(chain_id, payload):
    """原子写续跑包（tmp + replace，与 pyassist._checkpoint 同款防强杀半截）。"""
    p = _path(chain_id)
    if not p:
        return False
    payload["updated_at"] = time.time()
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(p), prefix=".ackpt-", suffix=".tmp")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False)
    os.replace(tmp, p)
    return True


def context_from_extras(task, extras, log_id):
    """由 extras 构造续跑上下文（纯函数，assistant 主线程调用——extras 线程本地，
    agent 工作线程读不到，必须捕获后随 agent.run 透传）。
    返回 {"task", "extras"(白名单子集), "seg", "chain", "resume"}；log_id 缺失返回 None。"""
    if not log_id:
        return None
    extras = extras or {}
    try:
        seg = int(extras.get("resume_seg") or 0)
    except (TypeError, ValueError):
        seg = 0
    chain = str(extras.get("resume_chain") or "").strip() or str(log_id)
    keep = {}
    for k in EXTRAS_WHITELIST:
        v = extras.get(k)
        if v is not None and str(v) != "":
            keep[k] = str(v)
    return {"task": str(task or ""), "extras": keep, "seg": max(0, seg),
            "chain": chain, "resume": str(extras.get("resume") or "").strip() == "1"}


def begin(task, extras, seg, chain):
    """段入口建档：登记线程本地上下文并落盘初始续跑包（plan 空，待 update_plan 刷新）。
    注意覆盖写同一路径——续跑段调用方须先 load() 取上一段包再 begin()。
    无链 id / 写失败均静默降级（本段不续跑，不炸主流程）。"""
    chain = str(chain or "").strip()
    if not chain:
        return False
    _TLS.ctx = {"task": str(task or ""), "extras": dict(extras or {}),
                "seg": max(0, int(seg or 0)), "chain": chain}
    try:
        return _write(chain, {"task": _TLS.ctx["task"], "extras": _TLS.ctx["extras"],
                              "plan": [], "progress": "", "seg": _TLS.ctx["seg"]})
    except Exception:
        return False


def on_plan(steps):
    """update_plan 刷新钩子：把最新计划/进度写进本段续跑包。
    无线程本地上下文（非 agent 任务/子代理线程）或写失败均静默 no-op。"""
    ctx = getattr(_TLS, "ctx", None)
    if not ctx:
        return False
    plan = [s for s in (steps or []) if isinstance(s, dict)]
    try:
        return _write(ctx["chain"], {"task": ctx["task"], "extras": ctx["extras"],
                                     "plan": plan, "progress": _progress_of(plan),
                                     "seg": ctx["seg"]})
    except Exception:
        return False


def load(chain_id):
    """取回指定链的续跑包（无/损坏返回 None）。续跑段入口用（resume=1 时按 resume_chain 定位）。"""
    p = _path(chain_id)
    if not p or not os.path.isfile(p):
        return None
    try:
        with open(p, encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else None
    except (OSError, ValueError):
        return None


def clear(chain_id=None):
    """完成信号：删除续跑包（此后超时不再续跑）。缺省取本线程上下文的链 id；幂等。"""
    chain = chain_id
    if chain is None:
        ctx = getattr(_TLS, "ctx", None)
        chain = (ctx or {}).get("chain")
    p = _path(chain)
    if p and os.path.isfile(p):
        try:
            os.remove(p)
        except OSError:
            pass
    _TLS.ctx = None
    return True


def resume_message(prev, seg):
    """续跑系统消息（纯函数）：注入续跑段 LLM 上下文。
    prev=上一段续跑包（None=丢失/损坏，降级为「从头核对现状」提示）。"""
    head = ("断点续跑：这是同一任务的第 %d 段——上一段跑到执行超时已被截断，"
            "本段从断点继续，别从头重来。" % (seg + 1))
    if not prev:
        return (head + "\n上一段的断点状态已丢失：先用查询类工具核对当前真实进展"
                "（哪些产物已存在），再规划剩余步骤。")
    parts = [head]
    if prev.get("task"):
        parts.append("原始任务：%s" % str(prev["task"])[:300])
    plan = [s for s in (prev.get("plan") or []) if isinstance(s, dict)]
    if plan:
        lines = []
        for i, s in enumerate(plan, 1):
            mark = {"done": "[x]", "in_progress": "[→]"}.get(s.get("status"), "[ ]")
            ev = str(s.get("evidence") or "").strip()
            lines.append("%s %d. %s%s" % (mark, i, str(s.get("text") or "")[:80],
                                          ("（证据：%s）" % ev[:80]) if ev else ""))
        parts.append("上一段计划与进度：\n" + "\n".join(lines[:30]))
    if prev.get("progress"):
        parts.append("进度汇总：%s" % str(prev["progress"]))
    parts.append("纪律：标 [x] 的步骤已完成、别重做（不放心可先核验证据产物是否存在）；"
                 "从首个未完成步骤继续推进，并用 update_plan 维护计划锚。")
    return "\n".join(parts)
