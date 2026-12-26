# pyext/memcheck.py —— 记忆完整性巡检（NightOps 主批阶段，P1 防复发）。
# 调用方向：pyext/nightops.run_stages("memcheck") → check()；也可内部:memcheck 直跑。
# 背景（2026-10 zvec 反复损坏）：del-log 失踪 open 必死、segment 膨胀、双进程 LOCK 崩坏——
# 坏了只静默降级用户无感。本阶段每晚对账：真相源规模、抽样召回、旁路健康，异常 chat_post 告警。
#
# 纪律：纯巡检零写入（除告警）；异常 best-effort 上报不抛；正常零打扰。
import json
import os
import time

# 抽样召回的探针词（确定性、不依赖用户内容）
_PROBES = ("记忆", "任务", "提醒", "偏好", "经验")


def _alert(title, text):
    """主动消息告警（非静默 → 响铃档；夜里走 chat_post 自己的免打扰降档）。"""
    try:
        from pyassist import chat_post
        r = chat_post(text, "记忆巡检", silent=False)
        print("[memcheck] 告警已发: %s" % (r if isinstance(r, str) else json.dumps(r, ensure_ascii=False)))
    except Exception as e:
        print("[memcheck] 告警失败（忽略）: %s" % e)


def _check_sqlite():
    """真相源（memdb SQLite+BruteVec）对账：规模 + 抽样召回可达性。"""
    from pyext import memdb
    h = memdb.health()
    out = {"engine": h.get("engine"), "total": h.get("total"), "by_kind": h.get("by_kind", {})}
    problems = []
    total = h.get("total")
    if total is None or total < 0:
        problems.append("真相源 stats 失败：%s" % (h.get("by_kind", {}).get("error") or "未知"))
    elif total == 0:
        # 空库不一定是坏事（新机/清空），只记不报
        out["note"] = "空库"
    # 抽样召回：每探针 top1，看是否真的能命中（哈希嵌入确定性，有条目就该有点分数）
    d = memdb.db()
    probes_ok, probes_bad = 0, []
    for w in _PROBES:
        try:
            hits = d.recall(w, top_k=1, min_score=0.0)
            if hits:
                probes_ok += 1
            else:
                # 无命中可能是内容确实不含该词——只有「全军覆没」才可疑
                probes_bad.append(w)
        except Exception as e:
            problems.append("抽样召回异常[%s]: %s" % (w, e))
            probes_bad.append(w)
    out["probes_hit"] = probes_ok
    out["probes_miss"] = probes_bad
    # 有条目但 5 个探针全空 → 索引缓存可能坏了
    if isinstance(total, int) and total > 0 and probes_ok == 0:
        problems.append("抽样召回全空（%d 条记忆但探针无命中），索引缓存疑似失效" % total)
        # 自愈：作废进程缓存，下次召回全量重载
        try:
            memdb.invalidate_cache(os.path.join(os.environ.get("HOME", "."), "agent_memory.db"))
            out["healed"] = "invalidate_cache"
        except Exception as e:
            out["heal_err"] = str(e)
    return out, problems


def _check_zvec_sidecar():
    """zvec 旁路健康（可选加速器；坏了不该拖垮主路径，但要有痕迹）。"""
    try:
        from pyassist import vdb
        ok = bool(vdb.available())
    except Exception as e:
        return {"available": False, "error": str(e)}, []
    if not ok:
        return {"available": False}, []
    try:
        s = vdb.stats()
        return {"available": True, "total": (s or {}).get("total", 0)}, []
    except Exception as e:
        # open/查询失败 = 旁路坏了（下次真实操作会走自愈隔离重建）
        return {"available": True, "error": str(e)[:120]}, ["zvec 旁路操作失败：%s" % e]


def check():
    """一次巡检：返回 {"ok", "sqlite", "zvec", "problems", "alerted"}。"""
    t0 = time.time()
    sq, sq_prob = _check_sqlite()
    zv, zv_prob = _check_zvec_sidecar()
    problems = sq_prob + zv_prob
    alerted = False
    if problems:
        text = "记忆库巡检发现 %d 项异常：\n- %s\n真相源 %s 条（引擎 %s）" % (
            len(problems), "\n- ".join(problems[:5]),
            sq.get("total"), sq.get("engine"))
        _alert("记忆巡检告警", text)
        alerted = True
    result = {
        "ok": not problems,
        "sqlite": sq,
        "zvec": zv,
        "problems": problems,
        "alerted": alerted,
        "sec": round(time.time() - t0, 2),
    }
    print("[memcheck] 巡检完成 ok=%s problems=%d total=%s"
          % (result["ok"], len(problems), sq.get("total")))
    return result


def main():
    """internal:memcheck 入口（可手动触发；NightOps 阶段直调 check()）。"""
    r = check()
    print("[memcheck] %s" % json.dumps(r, ensure_ascii=False))
    return r
