# pyext/lab.py —— 自我实验运行时（心智进化三件套 §二）：agent 用科学方法优化自己的行为参数。
# 调用方向：NightOps 主批（internal:experiment action=analyze）→ analyze()；
#   反思提案/机主批复 → create/activate/adopt/reject；L2/L3 行为钩子 → record_signal()。
#
# 安全模型（方案 §2.2，测试钉死）：可实验参数 = PARAMS 注册表**白名单**——确认分级/工具
# 白名单/五道闸存在性根本不在表里（结构性不可实验，而非运行时拦截）；数值域钳位；
# 采纳 = store 持久覆盖 + setattr 模块全局生效（进程重启经 agent.py 尾部钩子重放）；
# 回滚 = 恢复注册表默认值。实验对未采纳者零影响（signal 只记录不改变行为）。
import json
import os
import time

from pyext import statestore

OVERRIDES_KEY = "lab_overrides"      # store.py 键：{param: value} 持久覆盖
EXPERIMENTS = "experiments.json"     # 旧实验注册表文件（首次读取导入 state.db 后只读保留）
SIGNALS = "lab_signals.jsonl"        # 行为信号流（$HOME；L2/L3 钩子写入）
DURATION_DEFAULT_DAYS = 3
MIN_SAMPLES_DEFAULT = 20
WIN_EDGE = 0.05                      # 判优胜的最小率差（宁保守勿自作聪明）

# 可实验参数注册表（白名单；改动必须过 test_lab 安全契约）
PARAMS = {
    "recall_strong": {"module": "agent", "attr": "_RECALL_INJECT_STRONG", "default": 0.45,
                      "kind": "class1", "lo": 0.2, "hi": 0.6, "vtype": float,
                      "desc": "记忆召回强相关阈值（注入不折扣）"},
    "recall_min": {"module": "agent", "attr": "_RECALL_INJECT_MIN", "default": 0.30,
                   "kind": "class1", "lo": 0.1, "hi": 0.5, "vtype": float,
                   "desc": "记忆召回弱相关下限（可能相关前缀注入）"},
    "proactive_quota": {"module": "proactive", "attr": "DAILY_QUOTA", "default": 5,
                        "kind": "class2", "lo": 0, "hi": 12, "vtype": int,
                        "desc": "主动开口日配额"},
}


def _path(name):
    return os.path.join(os.environ.get("HOME") or ".", name)


def _load_exps():
    try:
        data = statestore.get_json("experiments", _path(EXPERIMENTS), [])
        return [e for e in data if isinstance(e, dict) and e.get("id")]
    except Exception:
        return []


def _save_exps(exps):
    statestore.put_json("experiments", exps)


def _set_module_attr(param, value):
    meta = PARAMS[param]
    import importlib
    mod = importlib.import_module("pyext." + meta["module"])
    setattr(mod, meta["attr"], meta["vtype"](value))


def _validate_value(param, value):
    meta = PARAMS[param]
    try:
        v = meta["vtype"](value)
    except (TypeError, ValueError):
        return None
    if not (meta["lo"] <= v <= meta["hi"]):
        return None
    return v


def apply_overrides():
    """store 覆盖 → setattr 生效（agent 进程启动/adopt/rollback 后调用）。
    先把全部注册参数重置到默认（覆盖摘除即回默认），再应用 store 覆盖；
    非法条目跳过不炸。返回实际应用的 {param: value}。"""
    for param, meta in PARAMS.items():
        try:
            _set_module_attr(param, meta["default"])
        except Exception:
            pass
    try:
        from pyext import store
        overrides = store.get(OVERRIDES_KEY) or {}
    except Exception:
        return {}
    applied = {}
    for param, value in (overrides or {}).items():
        if param not in PARAMS:
            continue
        v = _validate_value(param, value)
        if v is None:
            continue
        try:
            _set_module_attr(param, v)
            applied[param] = v
        except Exception:
            pass
    return applied


def adopt_value(param, value):
    """持久覆盖单参数（adopt 内部用；也可被反思/设置页直调）：store + 立即生效。"""
    if param not in PARAMS:
        return {"ok": False, "error": "参数不在可实验注册表：%s" % param}
    v = _validate_value(param, value)
    if v is None:
        return {"ok": False, "error": "数值越界或类型错误"}
    from pyext import store
    overrides = store.get(OVERRIDES_KEY) or {}
    if v == PARAMS[param]["default"]:
        overrides.pop(param, None)   # 回到默认 = 摘除覆盖
    else:
        overrides[param] = v
    store.set(OVERRIDES_KEY, overrides)
    apply_overrides()
    return {"ok": True, "param": param, "value": v}


def reset_param(param):
    """回滚单参数到注册表默认。"""
    if param not in PARAMS:
        return {"ok": False, "error": "参数不在可实验注册表"}
    return adopt_value(param, PARAMS[param]["default"])


# ─── 实验生命周期：proposed → running → analyzed → adopted/rejected（过期样本不足 → 自动延期一次） ───

def create(param, arm_a, arm_b, duration_days=DURATION_DEFAULT_DAYS,
           min_samples=MIN_SAMPLES_DEFAULT, note=""):
    """立实验（提案态）：param 必须在注册表；两臂值合法且不同。返回 {"ok","experiment"}。"""
    if param not in PARAMS:
        return {"ok": False, "error": "参数不在可实验注册表：%s" % param}
    va, vb = _validate_value(param, arm_a), _validate_value(param, arm_b)
    if va is None or vb is None or va == vb:
        return {"ok": False, "error": "两臂值非法或相同"}
    exp = {
        "id": "exp_%d" % int(time.time() * 1000),
        "param": param, "arms": {"a": va, "b": vb},
        "duration_days": max(1, int(duration_days)),
        "min_samples": max(5, int(min_samples)),
        "note": str(note)[:80],
        "status": "proposed", "created_at": int(time.time()),
        "started_at": 0, "ends_at": 0, "extended": False,
        "result": None,
    }
    exps = _load_exps()
    exps = [e for e in exps if not (e.get("param") == param and e.get("status") == "proposed")]
    exps.append(exp)
    _save_exps(exps)
    return {"ok": True, "experiment": exp}


def activate(exp_id, now=None):
    """提案 → 运行（同参数同时只允许一个 running）。"""
    now = now if now is not None else time.time()
    exps = _load_exps()
    for e in exps:
        if e["id"] != exp_id:
            continue
        if e.get("status") != "proposed":
            return {"ok": False, "error": "仅提案态可激活"}
        if any(x.get("param") == e["param"] and x.get("status") == "running" for x in exps):
            return {"ok": False, "error": "该参数已有运行中的实验"}
        e["status"] = "running"
        e["started_at"] = int(now)
        e["ends_at"] = int(now + e["duration_days"] * 86400)
        _save_exps(exps)
        return {"ok": True, "experiment": e}
    return {"ok": False, "error": "实验不存在：%s" % exp_id}


def running_for(param):
    """参数当前 running 的实验（无 → None；行为钩子零开销短路点）。"""
    for e in _load_exps():
        if e.get("param") == param and e.get("status") == "running":
            return e
    return None


def arm_for(exp, now=None):
    """确定性臂分配（无状态）：class1=30 分钟块轮换（run 级）；class2=日轮换。
    并发任务同块同臂，跨块轮换自然平衡——不引入计数器 IO。"""
    now = now if now is not None else time.time()
    if exp.get("kind") == "class2":
        return "a" if int(now // 86400) % 2 == 0 else "b"
    return "a" if int(now // 1800) % 2 == 0 else "b"


def arm_value(param, default, now=None):
    """行为钩子便捷入口：返回 (值, exp_id, arm)；无实验 → (default, None, None)。"""
    e = running_for(param)
    if not e:
        return default, None, None
    arm = arm_for(e, now=now)
    return e["arms"][arm], e["id"], arm


def record_signal(exp_id, arm, ok):
    """行为信号（L2/L3 行为钩子写入；只记录不改变行为）。"""
    if arm not in ("a", "b"):
        return {"ok": False, "error": "arm 须为 a|b"}
    try:
        with open(_path(SIGNALS), "a", encoding="utf-8") as f:
            f.write(json.dumps({"ts": int(time.time()), "id": exp_id,
                                "arm": arm, "ok": bool(ok)}, ensure_ascii=False) + "\n")
        return {"ok": True}
    except Exception as e:
        return {"ok": False, "error": str(e)}


def _aggregate(exp_id):
    """信号聚合（纯函数级）：{arm: {"n", "rate"}}。"""
    agg = {"a": {"n": 0, "ok": 0}, "b": {"n": 0, "ok": 0}}
    try:
        with open(_path(SIGNALS), encoding="utf-8") as f:
            for line in f:
                try:
                    s = json.loads(line)
                except Exception:
                    continue
                if s.get("id") == exp_id and s.get("arm") in agg:
                    agg[s["arm"]]["n"] += 1
                    agg[s["arm"]]["ok"] += 1 if s.get("ok") else 0
    except Exception:
        pass
    return {arm: {"n": v["n"], "rate": (v["ok"] / v["n"]) if v["n"] else None}
            for arm, v in agg.items()}


def analyze(now=None):
    """夜循环实验阶段：到期的 running 实验 → 聚合判定。
    样本不足 → 自动延期一次；足够 → status=analyzed + 结果（率差 ≥ WIN_EDGE 判优胜建议）。
    返回 {"ok","analyzed":[...],"extended":[...]}。"""
    now = now if now is not None else time.time()
    exps = _load_exps()
    analyzed, extended = [], []
    changed = False
    for e in exps:
        if e.get("status") != "running" or now < float(e.get("ends_at") or 0):
            continue
        agg = _aggregate(e["id"])
        n_min = min(agg["a"]["n"], agg["b"]["n"])
        if n_min < e["min_samples"] and not e.get("extended"):
            e["extended"] = True
            e["ends_at"] = int(now + e["duration_days"] * 86400)
            extended.append(e["id"])
            changed = True
            continue
        edge = None
        winner = None
        if agg["a"]["rate"] is not None and agg["b"]["rate"] is not None:
            edge = agg["b"]["rate"] - agg["a"]["rate"]
            if abs(edge) >= WIN_EDGE:
                winner = "b" if edge > 0 else "a"
        e["status"] = "analyzed"
        e["result"] = {"arms": agg, "winner": winner, "edge": round(edge, 3) if edge is not None else None,
                       "conclusion": ("建议采纳臂 %s" % winner) if winner else "两臂无显著差异（率差 < %.2f）" % WIN_EDGE}
        analyzed.append(e["id"])
        changed = True
        try:
            from pyext import dspace
            dspace.append("lab", {"event": "analyzed", "id": e["id"], "param": e["param"],
                                  "winner": winner})
        except Exception:
            pass
    if changed:
        _save_exps(exps)
    print("[lab] 分析完成：判定 %d / 延期 %d" % (len(analyzed), len(extended)))
    return {"ok": True, "analyzed": analyzed, "extended": extended}


def adopt(exp_id, arm):
    """采纳（analyzed 后，经提案批复）：获胜臂值 → store 持久覆盖 + 立即生效。"""
    for e in _load_exps():
        if e["id"] != exp_id:
            continue
        if e.get("status") != "analyzed":
            return {"ok": False, "error": "仅 analyzed 态可采纳"}
        if arm not in ("a", "b"):
            return {"ok": False, "error": "arm 须为 a|b"}
        r = adopt_value(e["param"], e["arms"][arm])
        if not r.get("ok"):
            return r
        exps = _load_exps()
        for e2 in exps:
            if e2["id"] == exp_id:
                e2["status"] = "adopted"
                e2["adopted_arm"] = arm
                e2["adopted_value"] = r["value"]
        _save_exps(exps)
        return {"ok": True, "param": e["param"], "value": r["value"]}
    return {"ok": False, "error": "实验不存在：%s" % exp_id}


def reject(exp_id):
    """否决/关闭实验。"""
    exps = _load_exps()
    for e in exps:
        if e["id"] == exp_id and e.get("status") in ("proposed", "running", "analyzed"):
            e["status"] = "rejected"
            _save_exps(exps)
            return {"ok": True}
    return {"ok": False, "error": "无可否决的实验：%s" % exp_id}


def list_exps():
    return _load_exps()


def main():
    """internal:experiment 入口：action=analyze（默认，夜循环）/ list。"""
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "analyze").strip()
    if action == "list":
        print("[lab] 实验清单：%s" % json.dumps(list_exps(), ensure_ascii=False)[:400])
    else:
        analyze()
