# pyext/routing.py —— 算力路由（心智三件套收口面，方案 §五）：每件事由多大的脑子来做，一张明牌。
# 调用方向：消费方（mind/memhook/未来各调用点）→ resolve(fn) → 档位；夜间/调用埋点 → record()。
# 配置真相源 = 工作区 routing.json（Kotlin 设置页 R2 与 Python 同读同写，同 mcp_servers.json 先例）：
#   {"overrides": {"mind_digest": "rule", ...}}；档位六档见 TIERS；「auto」= DEFAULTS 基线。
# 埋点：每次 resolve 落 dspace「routing」空间（best-effort），成本对照（R2 区块⑤）的数据底座。
import fcntl
import json
import os
import time
import uuid
from contextlib import contextmanager

TIERS = ("auto", "cloud", "local_big", "local_small", "micro", "rule")

# 默认路由基线（方案 §5.2；改动须同步 docs/心智进化三件套施工方案.md §5.2）
DEFAULTS = {
    # 云·大（质量敏感）
    "chat_agent": "cloud", "codegen": "cloud", "screen_act": "cloud", "proactive_msg": "cloud",
    # 本地·大（夜间批/隐私批）
    "reflection": "local_big", "goal_push": "local_big",
    # 本地·小（高频判定）
    "critic": "local_small", "llm_judge": "local_small", "mind_digest": "local_small",
    "notify_summary": "local_small", "recall_query": "local_small",
    # 微·头
    "notify_score": "micro",
    # 规则（永不路由到模型）
    "intent_pre_route": "rule",
}

FILE = "routing.json"


def _ws_path():
    """工作区根（与 PythonExecutor/pyext.workspace 同源）：PYASSIST_WS env 或回落 HOME/workspace。"""
    ws = os.environ.get("PYASSIST_WS")
    if ws:
        return os.path.join(ws, FILE)
    return os.path.join(os.environ.get("HOME") or ".", "workspace", FILE)


def load_table():
    """生效路由表：DEFAULTS 基线 + routing.json overrides 合并（未知 fn/非法档位忽略）。
    返回 {fn: tier}。"""
    table = dict(DEFAULTS)
    try:
        with open(_ws_path(), encoding="utf-8") as f:
            data = json.load(f)
        for fn, tier in (data.get("overrides") or {}).items():
            if fn in DEFAULTS and tier in TIERS:
                table[fn] = tier
    except Exception:
        pass
    return table


def resolve(fn):
    """路由解析（消费方入口）：{"fn","tier","source"}；未登记的 fn → "auto" 兜底。"""
    table = load_table()
    tier = table.get(fn)
    if tier is None:
        return {"fn": fn, "tier": "auto", "source": "unregistered"}
    base = DEFAULTS.get(fn)
    return {"fn": fn, "tier": tier, "source": "override" if tier != base else "default"}


@contextmanager
def _file_lock(path):
    """跨进程写锁（与 Kotlin ModelRoutingConfig 共用 routing.json.lock）。"""
    lock_path = path + ".lock"
    os.makedirs(os.path.dirname(lock_path) or ".", exist_ok=True)
    with open(lock_path, "a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
        try:
            yield
        finally:
            fcntl.flock(lf.fileno(), fcntl.LOCK_UN)


def set_override(fn, tier):
    """写覆盖（Python 侧唯一写入口；R2 设置页经 Kotlin ModelRoutingConfig 写同一文件）。"""
    if fn not in DEFAULTS:
        return {"ok": False, "error": "未登记的功能键：%s" % fn}
    if tier not in TIERS:
        return {"ok": False, "error": "非法档位：%s" % tier}
    path = _ws_path()
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    with _file_lock(path):
        data = {}
        try:
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
        except Exception:
            data = {}
        if not isinstance(data, dict):
            data = {}
        overrides = data.get("overrides") if isinstance(data.get("overrides"), dict) else {}
        if tier == DEFAULTS[fn]:
            overrides.pop(fn, None)   # 回到基线 = 摘除覆盖
        else:
            overrides[fn] = tier
        data["overrides"] = overrides
        tmp = "%s.%s.tmp" % (path, uuid.uuid4().hex[:8])
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        os.replace(tmp, path)
    return {"ok": True, "fn": fn, "tier": resolve(fn)["tier"]}


def record(fn, tier, ok=True, note=""):
    """调用埋点（R1）：dspace routing 空间——成本对照与调档依据。best-effort。"""
    try:
        from pyext import dspace
        dspace.append("routing", {"fn": str(fn)[:40], "tier": str(tier)[:16],
                                  "ok": bool(ok), "note": str(note)[:80]})
    except Exception:
        pass
