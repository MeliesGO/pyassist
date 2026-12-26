# pyext/goals.py —— 目标引擎注册表（主动智能：从「任务」到「目标」）。
# 调用方向：Python 内部模块（agent 的 goal_* 工具 / GoalScheduler 经内部通道读写），不跨进程。
# 存储：$HOME/state.db 的 state_kv[domain=goals]（与 Kotlin StateStore/GoalViewModel 共读；
#   旧 $HOME/goals.json 首次读取时幂等导入一次后只读保留）。
# 目标 = 标题 + 计划步骤（阶段，可绑验收标准/证据/卡点）+ 每步细分任务 tasks（可执行颗粒度，
#   各自带状态/验收标准/证据/卡点/截止 due）+ 进展备注（cap 20 条）+ 下一步 + 目标级卡点
#   + 时间线（cap 80 条）；每日推进（GoalScheduler 早间 agent 运行）读它决定今天做什么，
#   证据/卡点/下一步回流到这里。步骤有 tasks 时状态由任务自动汇总（全 done→done，任一开工→in_progress）。
import os
import re
import time

from pyext import statestore

REGISTRY = "goals.json"
_NOTES_CAP = 20
_TIMELINE_CAP = 80
_STEP_EVIDENCE_CAP = 8
_TASKS_CAP = 40
_ACCEPTANCE_MAX = 200
_EVIDENCE_SUMMARY_MAX = 300
_EVIDENCE_REF_MAX = 300
_EVIDENCE_KIND_MAX = 20
_BLOCKER_MAX = 200
_NEXT_ACTION_MAX = 200
_TASK_DUE_MAX = 32
_VALID_STATUS = ("pending", "in_progress", "done")
# ─── 自主面回收闸（P2-11）───
ACTIVE_CAP = 10      # 活跃目标硬上限：超出报错引导归档（归档目标不限量）
DAILY_PICK_CAP = 6   # 每日推进 prompt 精选上限（与 GoalScheduler.DAILY_PICK_CAP 双端同词）
STALE_DAYS = 14      # 超过该天数无新立/备注/证据/时间线更新 = 长期无进展，降频为每周一才进 prompt（同双端同词）


def _path():
    return os.path.join(os.environ.get("HOME", "."), REGISTRY)


def _ts(value, default=0):
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _clean_evidence_list(items):
    """证据条目清洗（坏数据跳过；只保留最近 _STEP_EVIDENCE_CAP 条）。"""
    out = []
    for e in items or []:
        if not isinstance(e, dict):
            continue
        summary = str(e.get("summary") or "").strip()[:_EVIDENCE_SUMMARY_MAX]
        if not summary:
            continue
        out.append({
            "ts": _ts(e.get("ts")),
            "kind": (str(e.get("kind") or "manual").strip() or "manual")[:_EVIDENCE_KIND_MAX],
            "summary": summary,
            "ref": str(e.get("ref") or "").strip()[:_EVIDENCE_REF_MAX],
        })
    return out[-_STEP_EVIDENCE_CAP:]


def _split_step_text(raw):
    """步骤/任务文本可写「内容｜验收标准」（全角/半角竖线均可），拆出验收标准。"""
    text = str(raw or "").strip()
    m = re.search(r"[｜|]", text)
    if not m:
        return text, ""
    left = text[:m.start()].strip()
    right = text[m.start() + 1:].strip()
    if not left or not right:
        return text, ""
    return left, right[:_ACCEPTANCE_MAX]


def _clean_task(raw, old=None):
    """归一化单个细分任务（字符串或 dict）；同文本旧任务保留状态/证据/卡点/验收/截止。"""
    old = old if isinstance(old, dict) else {}
    if isinstance(raw, dict):
        text, acc_split = _split_step_text(raw.get("text"))
        acc_raw = raw.get("acceptance")
        acc = (old.get("acceptance") or acc_split) if acc_raw is None else acc_raw
        st_raw = raw.get("status")
        if st_raw in _VALID_STATUS:
            status = st_raw
        elif old.get("status") in _VALID_STATUS:
            status = old["status"]
        else:
            status = "pending"
        evidence = raw.get("evidence") if isinstance(raw.get("evidence"), list) else old.get("evidence")
        blocker = raw.get("blocker") if raw.get("blocker") is not None else old.get("blocker")
        due_raw = raw.get("due")
        due = old.get("due") if due_raw is None else due_raw
    else:
        text, acc_split = _split_step_text(raw)
        acc = acc_split if acc_split else old.get("acceptance")
        status = old.get("status") if old.get("status") in _VALID_STATUS else "pending"
        evidence = old.get("evidence")
        blocker = old.get("blocker")
        due = old.get("due")
    if not text:
        return None
    return {
        "text": text,
        "status": status,
        "acceptance": str(acc or "").strip()[:_ACCEPTANCE_MAX],
        "evidence": _clean_evidence_list(evidence),
        "blocker": str(blocker or "").strip()[:_BLOCKER_MAX],
        "due": str(due or "").strip()[:_TASK_DUE_MAX],
    }


def _normalize_tasks(tasks, old_tasks=None):
    """任务列表归一化（同文本旧任务保留进展；上限 _TASKS_CAP）。"""
    old_by_text = {}
    for t in old_tasks or []:
        if isinstance(t, dict) and str(t.get("text") or "").strip():
            old_by_text[str(t.get("text")).strip()] = t
    out = []
    for raw in tasks or []:
        if not isinstance(raw, (dict, str)):
            continue
        probe = _split_step_text(raw.get("text") if isinstance(raw, dict) else raw)[0]
        task = _clean_task(raw, old_by_text.get(probe))
        if task is not None:
            out.append(task)
    return out[:_TASKS_CAP]


def _prepare_step(raw, old=None):
    """归一化单个计划步骤（文本或 dict）；同文本旧步骤保留状态/证据/卡点/验收/任务。"""
    old = old if isinstance(old, dict) else {}
    if isinstance(raw, dict):
        text, acc_split = _split_step_text(raw.get("text"))
        acc_raw = raw.get("acceptance")
        if acc_raw is None:
            acc = old.get("acceptance") or acc_split
        else:
            acc = acc_raw
        acc = str(acc or "").strip()[:_ACCEPTANCE_MAX]
        st_raw = raw.get("status")
        if st_raw in _VALID_STATUS:
            status = st_raw
        elif old.get("status") in _VALID_STATUS:
            status = old["status"]
        else:
            status = "pending"
        evidence = raw.get("evidence") if isinstance(raw.get("evidence"), list) else old.get("evidence")
        blocker = raw.get("blocker") if raw.get("blocker") is not None else old.get("blocker")
        tasks_raw = raw.get("tasks") if "tasks" in raw else old.get("tasks")
    else:
        text, acc_split = _split_step_text(raw)
        acc = acc_split if acc_split else str(old.get("acceptance") or "")[:_ACCEPTANCE_MAX]
        status = old.get("status") if old.get("status") in _VALID_STATUS else "pending"
        evidence = old.get("evidence")
        blocker = old.get("blocker")
        tasks_raw = old.get("tasks")
    if not text:
        return None
    return {
        "text": text,
        "status": status,
        "acceptance": acc[:_ACCEPTANCE_MAX],
        "evidence": _clean_evidence_list(evidence),
        "blocker": str(blocker or "").strip()[:_BLOCKER_MAX],
        "tasks": _normalize_tasks(tasks_raw, old.get("tasks")),
    }


def _normalize_plan(steps, old_plan=None):
    old_by_text = {}
    for s in old_plan or []:
        if isinstance(s, dict) and str(s.get("text") or "").strip():
            old_by_text[str(s.get("text")).strip()] = s
    norm = []
    for raw in steps or []:
        if not isinstance(raw, (dict, str)):
            continue
        probe_text = _split_step_text(raw.get("text") if isinstance(raw, dict) else raw)[0]
        step = _prepare_step(raw, old_by_text.get(probe_text))
        if step is not None:
            norm.append(step)
    return norm


def _ensure_shape(g):
    """旧目标向前兼容：补齐 2.0/2.1 字段（不写盘；首次变更时随 _save 落库）。
    旧目标缺 timeline 时用已有 notes 播种，保证时间线不断层。"""
    if not isinstance(g.get("plan"), list):
        g["plan"] = []
    for s in g["plan"]:
        if not isinstance(s, dict):
            continue
        if s.get("status") not in _VALID_STATUS:
            s["status"] = "pending"
        if not isinstance(s.get("acceptance"), str):
            s["acceptance"] = str(s.get("acceptance") or "")[:_ACCEPTANCE_MAX]
        s["evidence"] = _clean_evidence_list(s.get("evidence"))
        if not isinstance(s.get("blocker"), str):
            s["blocker"] = str(s.get("blocker") or "")[:_BLOCKER_MAX]
        s["tasks"] = _normalize_tasks(s.get("tasks"))
    if not isinstance(g.get("notes"), list):
        g["notes"] = []
    if not isinstance(g.get("timeline"), list):
        tl = []
        for n in g["notes"]:
            if isinstance(n, dict) and str(n.get("text") or "").strip():
                tl.append({"ts": _ts(n.get("ts")), "type": "note",
                           "text": str(n.get("text") or "")[:300]})
        g["timeline"] = tl[-_TIMELINE_CAP:]
    if not isinstance(g.get("next_action"), str):
        g["next_action"] = str(g.get("next_action") or "")[:_NEXT_ACTION_MAX]
    g["next_action_at"] = _ts(g.get("next_action_at"))
    if not isinstance(g.get("blocker"), str):
        g["blocker"] = str(g.get("blocker") or "")[:_BLOCKER_MAX]
    g["created_at"] = _ts(g.get("created_at"))
    g["archived_at"] = _ts(g.get("archived_at"))
    return g


def _append_timeline(g, typ, text, action=None, step_index=None, task_index=None):
    tl = g.get("timeline") if isinstance(g.get("timeline"), list) else []
    ev = {"ts": int(time.time()), "type": typ, "text": str(text or "")[:300]}
    if action:
        ev["action"] = action
    if step_index is not None:
        ev["step_index"] = int(step_index)
    if task_index is not None:
        ev["task_index"] = int(task_index)
    tl.append(ev)
    g["timeline"] = tl[-_TIMELINE_CAP:]


def load():
    """读全部目标（库内缺失时从旧 goals.json 一次性导入；损坏/缺失返回 []）。"""
    try:
        data = statestore.get_json("goals", _path(), [])
        return [_ensure_shape(g) for g in data if isinstance(g, dict) and g.get("id")]
    except Exception:
        return []


def _save(goals):
    statestore.put_json("goals", goals)


def list_active():
    """活跃目标清单（status=active）。"""
    return [g for g in load() if g.get("status") == "active"]


def get(goal_id):
    """按 id 取目标（无则 None）。"""
    for g in load():
        if g.get("id") == goal_id:
            return g
    return None


def _norm_title(t):
    """标题归一化（去全部空白 + 小写）：同名/近重复判定用。"""
    return re.sub(r"\s+", "", (t or "")).lower()


def _find_dup(goals_list, title):
    """活跃目标里的同名/近重复（归一化相等或互相包含）；返回目标 dict 或 None。"""
    nt = _norm_title(title)
    if not nt:
        return None
    for g in goals_list:
        if g.get("status") != "active":
            continue
        ng = _norm_title(g.get("title"))
        if ng and (ng == nt or nt in ng or ng in nt):
            return g
    return None


def add(title, detail="", steps=None):
    """立目标：title 必填；steps=计划步骤文本/对象列表（可带验收标准与 tasks 细分任务；全部 pending）。
    返回新建目标 dict。自主面回收闸：活跃目标硬上限 ACTIVE_CAP（超出报错引导归档）；
    同名/近重复活跃目标不新建，转 update（detail 非空覆盖、steps 非空整表替换计划），
    返回带 merged=True。"""
    title = (title or "").strip()
    if not title:
        return {"ok": False, "error": "title 不能为空"}
    detail = (detail or "").strip()
    plan = _normalize_plan(steps)
    goals = load()
    dup = _find_dup(goals, title)
    if dup is not None:
        if detail:
            dup["detail"] = detail
        if plan:
            dup["plan"] = plan
            _append_timeline(dup, "plan", "合并更新计划：%d 步" % len(plan))
        _save(goals)
        return {"ok": True, "goal": dup, "merged": True,
                "message": "已存在同名活跃目标「%s」（%s），已按 update 合并未新建"
                           % (dup.get("title"), dup.get("id"))}
    if len([g for g in goals if g.get("status") == "active"]) >= ACTIVE_CAP:
        return {"ok": False, "error": "活跃目标已达上限 %d 个，未新建；请先 goal_archive 归档"
                                      "已完成/放弃的目标，或与既有目标合并后再立" % ACTIVE_CAP}
    now = int(time.time())
    gid = "g_%d" % int(time.time() * 1000)
    existing_ids = {g.get("id") for g in goals}
    while gid in existing_ids:
        gid = "g_%d" % (int(gid[2:]) + 1)  # 毫秒撞号（快速连续立目标）时顺延保唯一
    goal = _ensure_shape({
        "id": gid, "title": title, "detail": detail,
        "status": "active", "plan": plan, "notes": [],
        "next_action": "", "next_action_at": 0, "blocker": "",
        "timeline": [{"ts": now, "type": "create", "text": "立目标：%s" % title}],
        "created_at": now, "archived_at": 0,
    })
    goals.append(goal)
    _save(goals)
    return {"ok": True, "goal": goal}


def _last_activity(g):
    """最近活动时间（秒）：created_at / 最后一条备注 / 时间线最新事件取大（与 Kotlin
    GoalScheduler.lastActivitySec 同规则；证据/卡点/下一步都会刷新活跃度）。"""
    ts = _ts(g.get("created_at"))
    notes = g.get("notes") or []
    if notes:
        try:
            ts = max(ts, _ts(notes[-1].get("ts")))
        except Exception:
            pass
    timeline = g.get("timeline") or []
    for ev in timeline:
        if isinstance(ev, dict):
            ts = max(ts, _ts(ev.get("ts")))
    return ts


def is_stale(g, now=None):
    """长期无进展判定：距今 ≥ STALE_DAYS 天无任何活动（新立/备注/证据/卡点/计划更新）。"""
    now = int(now if now is not None else time.time())
    return now - _last_activity(g) >= STALE_DAYS * 86400


def daily_pick(goals_list=None, now=None):
    """每日推进精选（与 Kotlin GoalScheduler.selectDaily 双端同构，改动必须同步）：
    新鲜目标（STALE_DAYS 内有进展或新立）每日都进、按最近活跃倒序优先；
    长期无进展目标降频——仅周一进清单、按最久未动优先（先浮出的先提示归档）；
    总量 ≤ DAILY_PICK_CAP。goals_list=None 时读活跃目标；返回目标 dict 列表（可为空）。"""
    now = int(now if now is not None else time.time())
    items = [g for g in (goals_list if goals_list is not None else list_active())
             if g.get("status") == "active"]
    fresh = sorted((g for g in items if not is_stale(g, now)), key=_last_activity, reverse=True)
    stale = sorted((g for g in items if is_stale(g, now)), key=_last_activity)
    monday = time.localtime(now).tm_wday == 0
    return (fresh + (stale if monday else []))[:DAILY_PICK_CAP]


def _mutate(goal_id, fn):
    """读-改-写原子化（fn(goal) 返回错误 dict 则中止）。"""
    goals = load()
    for g in goals:
        if g.get("id") == goal_id:
            _ensure_shape(g)
            err = fn(g)
            if err:
                return err
            _save(goals)
            return {"ok": True, "goal": g}
    return {"ok": False, "error": "目标不存在: %s" % goal_id}


def _recompute_step_status(g, step, step_index):
    """步骤有细分任务时按任务汇总状态（全 done→done；任一开工/完成→in_progress；全 pending→pending）。"""
    tasks = step.get("tasks") or []
    if not tasks:
        return
    old = step.get("status", "pending")
    if all(t.get("status") == "done" for t in tasks):
        new = "done"
    elif any(t.get("status") in ("done", "in_progress") for t in tasks):
        new = "in_progress"
    else:
        new = "pending"
    if new == old:
        return
    step["status"] = new
    label = {"done": "完成", "in_progress": "进行中", "pending": "回到待办"}.get(new, new)
    _append_timeline(g, "step", "步骤%d 汇总%s：%s" % (step_index + 1, label, step.get("text") or ""),
                     action=new, step_index=step_index)
    if new == "done" and step.get("blocker"):
        step["blocker"] = ""
        _append_timeline(g, "blocker", "步骤%d 完成，卡点解除" % (step_index + 1), step_index=step_index)


def set_plan(goal_id, steps):
    """整表替换计划（steps=[{"text","status","acceptance","evidence","blocker","tasks"}] 或字符串）；
    非法状态归一 pending；同文本旧步骤保留证据/卡点/验收标准/细分任务，避免重排丢进展。"""
    def _m(g):
        norm = _normalize_plan(steps, g.get("plan") or [])
        if not norm:
            return {"ok": False, "error": "steps 为空或无有效步骤"}
        g["plan"] = norm
        _append_timeline(g, "plan", "调整计划：%d 步" % len(norm))
        return None
    return _mutate(goal_id, _m)


def set_tasks(goal_id, step_index, tasks):
    """整表替换某步骤的细分任务（tasks=[{text,status,acceptance,due,blocker}] 或字符串）；
    同文本旧任务保留证据/卡点/验收/截止；步骤状态按任务汇总。"""
    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= step_index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (step_index, len(plan))}
        step = plan[step_index]
        norm = _normalize_tasks(tasks, step.get("tasks"))
        if not norm:
            return {"ok": False, "error": "tasks 为空或无有效细分任务"}
        step["tasks"] = norm[:_TASKS_CAP]
        _append_timeline(g, "plan", "步骤%d 调整细分任务：%d 项" % (step_index + 1, len(step["tasks"])),
                         step_index=step_index)
        _recompute_step_status(g, step, step_index)
        return None
    return _mutate(goal_id, _m)


def add_tasks(goal_id, step_index, tasks):
    """向某步骤追加细分任务（同文本去重；上限 _TASKS_CAP；步骤状态重新汇总）。"""
    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= step_index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (step_index, len(plan))}
        step = plan[step_index]
        existing = _normalize_tasks(step.get("tasks"))
        seen = {t["text"] for t in existing}
        added = 0
        for raw in tasks or []:
            if not isinstance(raw, (dict, str)):
                continue
            task = _clean_task(raw)
            if task is not None and task["text"] not in seen:
                existing.append(task)
                seen.add(task["text"])
                added += 1
        if added == 0:
            return {"ok": False, "error": "add_tasks 没有新增有效任务（为空或与现有任务文本重复）"}
        step["tasks"] = existing[:_TASKS_CAP]
        _append_timeline(g, "plan", "步骤%d 新增细分任务：%d 项" % (step_index + 1, added),
                         step_index=step_index)
        _recompute_step_status(g, step, step_index)
        return None
    return _mutate(goal_id, _m)


def update_step(goal_id, index, status):
    """更新某一步状态（index 0 起；status=pending|in_progress|done）。done 会清除该步卡点。
    步骤若已拆分 tasks，必须更新 task_index 对应任务，步骤状态由任务自动汇总。"""
    if status not in _VALID_STATUS:
        return {"ok": False, "error": "status 须为 pending/in_progress/done"}

    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (index, len(plan))}
        step = plan[index]
        tasks = step.get("tasks") or []
        if tasks:
            return {"ok": False, "error": "步骤%d 已拆分 %d 个细分任务，请用 step_index+task_index 更新任务状态"
                                          % (index + 1, len(tasks))}
        old = step.get("status", "pending")
        if old != status:
            step["status"] = status
            label = {"done": "完成", "in_progress": "开始", "pending": "回到待办"}.get(status, status)
            _append_timeline(g, "step", "步骤%d %s：%s" % (index + 1, label, step.get("text") or ""),
                             action=status, step_index=index)
            if status == "done" and step.get("blocker"):
                step["blocker"] = ""
                _append_timeline(g, "blocker", "步骤%d 完成，卡点解除" % (index + 1), step_index=index)
        return None
    return _mutate(goal_id, _m)


def _task_mutate(goal_id, step_index, task_index, fn):
    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= step_index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (step_index, len(plan))}
        step = plan[step_index]
        tasks = step.get("tasks") or []
        if not (0 <= task_index < len(tasks)):
            return {"ok": False, "error": "任务序号越界: %d（步骤%d 共 %d 项）"
                                          % (task_index, step_index + 1, len(tasks))}
        err = fn(g, step, tasks, tasks[task_index], step_index, task_index)
        if err:
            return err
        _recompute_step_status(g, step, step_index)
        return None
    return _mutate(goal_id, _m)


def update_task(goal_id, step_index, task_index, status):
    """更新某步骤下细分任务状态；完成后清除任务卡点，并自动汇总步骤状态。"""
    if status not in _VALID_STATUS:
        return {"ok": False, "error": "status 须为 pending/in_progress/done"}

    def fn(g, step, tasks, task, si, ti):
        old = task.get("status", "pending")
        if old != status:
            task["status"] = status
            label = {"done": "完成", "in_progress": "开始", "pending": "回到待办"}.get(status, status)
            _append_timeline(g, "task", "任务%d.%d %s：%s"
                             % (si + 1, ti + 1, label, task.get("text") or ""),
                             action=status, step_index=si, task_index=ti)
            if status == "done" and task.get("blocker"):
                task["blocker"] = ""
                _append_timeline(g, "blocker", "任务%d.%d 完成，卡点解除" % (si + 1, ti + 1),
                                 step_index=si, task_index=ti)
        return None
    return _task_mutate(goal_id, step_index, task_index, fn)


def set_acceptance(goal_id, index, acceptance):
    """给某一步绑定/更新可验证验收标准（空串清除）。"""
    acc = str(acceptance or "").strip()[:_ACCEPTANCE_MAX]

    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (index, len(plan))}
        step = plan[index]
        if (step.get("acceptance") or "") != acc:
            step["acceptance"] = acc
            _append_timeline(g, "plan",
                             ("步骤%d 验收标准：%s" % (index + 1, acc)) if acc
                             else "步骤%d 清除验收标准" % (index + 1),
                             step_index=index)
        return None
    return _mutate(goal_id, _m)


def set_task_acceptance(goal_id, step_index, task_index, acceptance):
    """给某细分任务绑定/更新验收标准（空串清除）。"""
    acc = str(acceptance or "").strip()[:_ACCEPTANCE_MAX]

    def fn(g, step, tasks, task, si, ti):
        if (task.get("acceptance") or "") != acc:
            task["acceptance"] = acc
            _append_timeline(g, "plan",
                             ("任务%d.%d 验收标准：%s" % (si + 1, ti + 1, acc)) if acc
                             else "任务%d.%d 清除验收标准" % (si + 1, ti + 1),
                             step_index=si, task_index=ti)
        return None
    return _task_mutate(goal_id, step_index, task_index, fn)


def record_evidence(goal_id, index, kind, summary, ref=""):
    """把验收/执行证据写回某一步（cap 8 条/步；pending 步骤自动转 in_progress）。
    kind 建议 metric/run/query/artifact/web/screenshot/manual/note；summary 写具体数字结论。"""
    summary = str(summary or "").strip()[:_EVIDENCE_SUMMARY_MAX]
    if not summary:
        return {"ok": False, "error": "evidence.summary 不能为空"}
    kind = (str(kind or "").strip() or "manual")[:_EVIDENCE_KIND_MAX]
    ref = str(ref or "").strip()[:_EVIDENCE_REF_MAX]

    def _m(g):
        plan = g.get("plan") or []
        if not (0 <= index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (index, len(plan))}
        step = plan[index]
        ev = _clean_evidence_list(step.get("evidence"))
        ev.append({"ts": int(time.time()), "kind": kind, "summary": summary, "ref": ref})
        step["evidence"] = ev[-_STEP_EVIDENCE_CAP:]
        if step.get("status") == "pending":
            step["status"] = "in_progress"
            _append_timeline(g, "step", "步骤%d 开始：%s" % (index + 1, step.get("text") or ""),
                             action="in_progress", step_index=index)
        _append_timeline(g, "evidence",
                         "步骤%d 证据[%s]：%s" % (index + 1, kind, summary),
                         step_index=index, action=kind)
        return None
    return _mutate(goal_id, _m)


def record_task_evidence(goal_id, step_index, task_index, kind, summary, ref=""):
    """把验收/执行证据写回某细分任务（cap 8 条/任务；pending 自动转 in_progress 并汇总步骤）。"""
    summary = str(summary or "").strip()[:_EVIDENCE_SUMMARY_MAX]
    if not summary:
        return {"ok": False, "error": "evidence.summary 不能为空"}
    kind = (str(kind or "").strip() or "manual")[:_EVIDENCE_KIND_MAX]
    ref = str(ref or "").strip()[:_EVIDENCE_REF_MAX]

    def fn(g, step, tasks, task, si, ti):
        ev = _clean_evidence_list(task.get("evidence"))
        ev.append({"ts": int(time.time()), "kind": kind, "summary": summary, "ref": ref})
        task["evidence"] = ev[-_STEP_EVIDENCE_CAP:]
        if task.get("status") == "pending":
            task["status"] = "in_progress"
            _append_timeline(g, "task", "任务%d.%d 开始：%s"
                             % (si + 1, ti + 1, task.get("text") or ""),
                             action="in_progress", step_index=si, task_index=ti)
        _append_timeline(g, "evidence",
                         "任务%d.%d 证据[%s]：%s" % (si + 1, ti + 1, kind, summary),
                         step_index=si, task_index=ti, action=kind)
        return None
    return _task_mutate(goal_id, step_index, task_index, fn)


def set_blocker(goal_id, text, index=None):
    """设置/解除卡点：index 给定=某步卡点；index=None=整个目标卡点；空串清除。"""
    text = str(text or "").strip()[:_BLOCKER_MAX]

    def _m(g):
        if index is None:
            g["blocker"] = text
            _append_timeline(g, "blocker", ("目标卡点：%s" % text) if text else "目标卡点已解除")
            return None
        plan = g.get("plan") or []
        if not (0 <= index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (index, len(plan))}
        step = plan[index]
        old = step.get("blocker") or ""
        if old != text:
            step["blocker"] = text
            _append_timeline(g, "blocker",
                             ("步骤%d 卡点：%s" % (index + 1, text)) if text
                             else "步骤%d 卡点已解除" % (index + 1),
                             step_index=index)
        return None
    return _mutate(goal_id, _m)


def set_task_blocker(goal_id, step_index, task_index, text):
    """设置/解除某细分任务卡点（空串清除）。"""
    text = str(text or "").strip()[:_BLOCKER_MAX]

    def fn(g, step, tasks, task, si, ti):
        old = task.get("blocker") or ""
        if old != text:
            task["blocker"] = text
            _append_timeline(g, "blocker",
                             ("任务%d.%d 卡点：%s" % (si + 1, ti + 1, text)) if text
                             else "任务%d.%d 卡点已解除" % (si + 1, ti + 1),
                             step_index=si, task_index=ti)
        return None
    return _task_mutate(goal_id, step_index, task_index, fn)


def set_next_action(goal_id, text):
    """钉下一步/明日第一步（空串清除；晚间复盘与晨间推进都读它）。"""
    text = str(text or "").strip()[:_NEXT_ACTION_MAX]

    def _m(g):
        old = g.get("next_action") or ""
        if old != text:
            g["next_action"] = text
            g["next_action_at"] = int(time.time()) if text else 0
            _append_timeline(g, "plan", ("下一步：%s" % text) if text else "清除下一步")
        return None
    return _mutate(goal_id, _m)


def append_note(goal_id, text):
    """加一条进展备注（cap 20，最旧的挤出；同步进时间线）。"""
    text = (text or "").strip()[:300]
    if not text:
        return {"ok": False, "error": "备注不能为空"}

    def _m(g):
        notes = g.get("notes") or []
        ts = int(time.time())
        notes.append({"ts": ts, "text": text})
        g["notes"] = notes[-_NOTES_CAP:]
        tl = g.get("timeline") if isinstance(g.get("timeline"), list) else []
        tl.append({"ts": ts, "type": "note", "text": text})
        g["timeline"] = tl[-_TIMELINE_CAP:]
        return None
    return _mutate(goal_id, _m)


def archive(goal_id, done=True):
    """归档目标（status=archived_done|archived）；活跃清单不再出现，历史保留可查。"""
    def _m(g):
        g["status"] = "archived_done" if done else "archived"
        g["archived_at"] = int(time.time())
        _append_timeline(g, "archive", "达成归档：%s" % (g.get("title") or "") if done
                         else "放弃归档：%s" % (g.get("title") or ""))
        return None
    return _mutate(goal_id, _m)
