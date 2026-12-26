# pyext/pursuit.py —— 追求引擎（目标驱动自治，docs/质变缺口研究.md ②）。
# 调用方向：ProactiveScheduler（晨/晚）/ 事件链 → internal:pursuit 通道 → main() →
#   morning_plan() / evening_review() / scan_opportunities() → chat_post 像伙伴一样汇报。
#
# 形态设计：工具执行指令，伙伴有追求。四段日循环：
#   晨（计划）→ 日（找机会执行）→ 晚（复盘汇报）→ 夜（调整明日）
# 与 GoalScheduler 的分工：GoalScheduler 用 agent 做「实事」（内部通道）；
# pursuit 用结构化模板做「汇报+计划」（persona_voice 包装，像朋友说）。
# N2 主动做事：scan 发现的低风险机会不再开口问「要不要推进」，而是经 B3 队列排
# internal:butler 执行单（幂等键每目标每天 1 单、窗口限白天）→ 管家 act() 干实事 →
# 先斩后奏汇报；入队失败才回退开口问（降级路径）。
import json
import os
import time

_STATE_FILE = "pursuit_state.json"


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def load():
    try:
        with open(_state_path(), "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def save(data):
    p = _state_path()
    tmp = p + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, p)
    except Exception as e:
        print("[pursuit] 状态写入失败（忽略）: %s" % e)


def _today(now=None):
    return time.strftime("%Y%m%d", time.localtime(now if now is not None else time.time()))


def _goals_summary():
    """活跃目标摘要（从 goals.py 读）。返回 [{id, title, detail, steps_done, steps_total, last_note}]"""
    try:
        from pyext import goals
        gs = goals.load()
    except Exception:
        return []
    out = []
    for g in gs:
        if g.get("status") != "active":
            continue
        plan = g.get("plan") or []
        done = sum(1 for s in plan if s.get("status") == "done")
        notes = g.get("notes") or []
        out.append({
            "id": g.get("id"),
            "title": g.get("title") or "",
            "detail": g.get("detail") or "",
            "steps_done": done,
            "steps_total": len(plan),
            "last_note": (notes[-1].get("text") if notes else ""),
        })
    return out


def _first_pending(g):
    """目标的第一个未完成步骤。"""
    try:
        from pyext import goals
        full = goals.get(g["id"]) or {}
        plan = full.get("plan") or []
        return next((s.get("text") for s in plan if s.get("status") != "done"), "")
    except Exception:
        return ""


def _progress_body(goals_summary):
    """进展正文（不带语气，说人话不报进度表）。"""
    if not goals_summary:
        return "今天没在目标上动，歇歇也挺好。"
    parts = []
    for g in goals_summary[:3]:
        title = g["title"][:15]
        prog = "%d/%d" % (g["steps_done"], g["steps_total"]) if g["steps_total"] else "刚起步"
        note = (g["last_note"] or "")[:20]
        if note:
            parts.append("「%s」推到 %s，%s" % (title, prog, note))
        else:
            parts.append("「%s」到了 %s" % (title, prog))
    return "今天在目标上动了动：" + "、".join(parts) + "。"


def _today_body(goals_summary):
    """晨间今日安排（说「今天可以先弄」，不是任务分派）。"""
    if not goals_summary:
        return "今天没有要赶的目标，想做什么随时说，我帮你立一个。"
    parts = []
    for g in goals_summary[:2]:
        pending = _first_pending(g)
        if pending:
            parts.append("「%s」的%s" % (g["title"][:12], pending[:20]))
        else:
            parts.append("「%s」再往前推推" % g["title"][:12])
    return "今天可以先弄" + "、".join(parts) + "。不着急，一件件来。"


def _tomorrow_body(goals_summary):
    """晚间明日计划（像朋友说「明天想接着弄」，不是任务分派）。"""
    if not goals_summary:
        return "明天不用惦记目标，轻松点。"
    parts = []
    for g in goals_summary[:3]:
        pending = _first_pending(g)
        if pending:
            parts.append("「%s」接着弄 %s" % (g["title"][:12], pending[:20]))
        else:
            parts.append("「%s」再往前推推" % g["title"][:12])
    return "明天想接着：" + "，".join(parts) + "。"


# ─── 晨间计划 ─────────────────────────────────────────────

def morning_plan(now=None):
    """晨间：读目标 → 今天该干什么 → 像伙伴一样说两句。返回 {"ok", "text", "silent"}。"""
    now = now if now is not None else time.time()
    goals_summary = _goals_summary()
    if goals_summary:
        body = "你那几个目标我帮你盯着呢。" + _today_body(goals_summary)
    else:
        body = "今天没有要赶的目标，想做什么随时说，我帮你立一个。"
    # 今天已说过 morning 就不再重复（proactive 眼色闸）；compose 会做语气包装
    try:
        from pyext import proactive
        return proactive.compose(
            "morning",
            payload={"what": body, "tasks": [g["title"] for g in goals_summary[:3]]},
            situation={}, style="warm", now=now)
    except Exception:
        return {"ok": True, "text": body[:300], "silent": False, "scene": "morning"}


# ─── 晚间复盘 ─────────────────────────────────────────────

def evening_review(now=None):
    """晚间复盘：今天推进了什么、明天做什么 → 像朋友一样说两句。返回 {"ok", "text", "silent"}。"""
    now = now if now is not None else time.time()
    goals_summary = _goals_summary()
    body = _progress_body(goals_summary) + _tomorrow_body(goals_summary)
    try:
        from pyext import proactive
        return proactive.compose("evening", payload={"what": body},
                                 situation={}, style="warm", now=now)
    except Exception:
        return {"ok": True, "text": body[:300], "silent": False, "scene": "evening"}


# ─── 找机会（日间自主推进）──────────────────────────────────

def scan_opportunities(now=None):
    """找机会：情境 × 目标 → 发现「现在可以推进」的机会（日间自主）。

    例：在通勤路上（commuting）+ 目标「学英语」→ 「路上时间可以听听力」
        在家（at_home）+ 目标「整理」→ 「现在有空，要整理吗？」
    返回 {"ok", "found": [...]}，不直接开口（由调用方决定）。
    found 条目：{goal, goal_id, pending, opportunity, kind}——goal_id/pending 供
    N2 自动执行单（main scan → B3 act）构造任务书与幂等键用。
    """
    now = now if now is not None else time.time()
    goals_summary = _goals_summary()
    if not goals_summary:
        return {"ok": True, "found": []}
    try:
        from pyext import situation
        snap = situation.snapshot(now)
    except Exception:
        snap = {}
    found = []
    # 情境 × 目标的匹配规则（简版）
    if "commuting" in snap or "at_home" in snap:
        for g in goals_summary[:2]:
            pending = ""
            try:
                from pyext import goals
                full = goals.get(g["id"]) or {}
                plan = full.get("plan") or []
                pending = next((s.get("text") for s in plan if s.get("status") != "done"), "")
            except Exception:
                pass
            if pending:
                found.append({
                    "goal": g["title"],
                    "goal_id": g["id"],
                    "pending": pending,
                    "opportunity": "这会儿有空，要不要接着弄「%s」？%s" % (g["title"][:15], pending[:20]),
                    "kind": "free_time"
                })
    return {"ok": True, "found": found}


def _enqueue_act(found, now=None):
    """N2 主动做事：机会 → 低风险自动执行单（经 B3 队列，先斩后奏）。

    把 free_time 机会排成 internal:butler 的 act 执行单：管家稍后用 ACT_TOOLS 自主区
    白名单自动干实事 → report_action 汇报——不再开口问「要不要推进」。
    纪律（质变缺口研究v2 N2 红线）：必须走 B3（幂等键=每目标每天最多 1 单、窗口限白天
    不深夜打扰、不重试——机会单过期作废），不能绕过直跑；高危动作执行单内仍走 submit_proposal。
    返回 True=已入队；False=入队失败（调用方回退开口路径）。
    """
    if not found:
        return False
    it = found[0]  # 每轮 scan 只动 1 件（宁缺毋滥）
    gid = str(it.get("goal_id") or "")
    if not gid:
        return False
    day = time.strftime("%Y%m%d", time.localtime(now if now is not None else time.time()))
    task = ("自主推进目标「%s」的下一步：%s。只做低危动作（试跑/纠错/整理/记录），"
            "做完用 goal_update 写一条进展备注（具体数字或结论）；需要机主决定或办不了的，"
            "用 submit_proposal 说明卡点。" % (it.get("goal") or "", (it.get("pending") or "")[:60]))
    extras = json.dumps({"action": "act", "task": task, "scene": "pursuit"},
                        ensure_ascii=False)
    try:
        from pyassist import _bridge
        res = _bridge.get_bridge().agent.jobEnqueue(
            "task", "internal:butler", "管家·动手：%s" % (it.get("goal") or "")[:12],
            0,              # delaySec：尽快（仍受窗口约束）
            8 * 60, 22 * 60,  # 窗口 08:00-22:00：深夜入队的单白天再跑
            0, 60,          # retry=0（机会单过期作废）、backoff 无意义
            "pursuit_act:%s:%s" % (gid, day),  # 幂等：每目标每天最多 1 单
            "", extras,
        )
        obj = json.loads(res) if isinstance(res, str) else {}
        if obj.get("ok"):
            print("[pursuit] 已排执行单 job=%s 目标=%s（先做后说）"
                  % (obj.get("id"), (it.get("goal") or "")[:12]))
            return True
        print("[pursuit] 执行单入队失败：%s" % obj.get("error"))
        return False
    except Exception as e:
        print("[pursuit] 执行单入队异常（回退开口）: %s" % e)
        return False


# ─── 追求状态（给晨间/复盘/对话用）────────────────────────

def pursuit_summary(now=None):
    """追求总览：几目标、推进度、最近进展（给 morning_body/pending_summary 用）。"""
    gs = _goals_summary()
    if not gs:
        return ""
    lines = []
    for g in gs[:3]:
        prog = "%d/%d" % (g["steps_done"], g["steps_total"]) if g["steps_total"] else "起步"
        lines.append("「%s」%s" % (g["title"][:15], prog))
    return "推进中： " + "；".join(lines)


# ─── main：internal:pursuit 通道 ─────────────────────────
# extras 契议：
#   {"action": "morning"}    → 晨间计划汇报
#   {"action": "evening"}    → 晚间复盘汇报
#   {"action": "scan"}       → 找机会（日间，silent 试探）
#   {"action": "summary"}    → 追求总览（打印）
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "evening").strip()

    if action == "morning":
        r = morning_plan()
        _emit(r)
    elif action == "evening":
        r = evening_review()
        _emit(r)
    elif action == "scan":
        r = scan_opportunities()
        found = r.get("found") or []
        if found:
            # N2：低风险机会先动手（B3 执行单 → 管家 act → 先斩后奏汇报），
            # 入队失败才回退开口问（降级路径，宁缺毋滥同旧）
            if _enqueue_act(found):
                return
            try:
                from pyext import proactive
                pr = proactive.compose("remind", payload={"what": found[0]["opportunity"]},
                                       situation={}, now=time.time())
                if pr.get("ok"):
                    _emit(pr)
            except Exception as e:
                print("[pursuit] 机会开口失败（忽略）: %s" % e)
        else:
            print("[pursuit] 暂无推进机会")
    elif action == "summary":
        print("[pursuit] %s" % pursuit_summary())
    else:
        print("[pursuit] 未知 action=%s" % action)


def _emit(r):
    """把 compose 结果发到聊天。"""
    if not r.get("ok"):
        print("[pursuit] 不开口：%s" % r.get("reason"))
        return
    try:
        from pyassist import _bridge
        src = "追求·%s" % (r.get("scene") or "goal")
        result = _bridge.get_bridge().chat.post(r["text"], src, bool(r.get("silent")))
        import json as _json
        try:
            res = _json.loads(result) if isinstance(result, str) else {}
        except Exception:
            res = {}
        if res.get("ok"):
            print("[pursuit] 开口成功：%s" % r["text"][:60])
        else:
            print("[pursuit] chat_post 返回失败：%s" % res)
    except Exception as e:
        import traceback
        print("[pursuit] 开口异常：%s\n%s" % (e, traceback.format_exc()))
