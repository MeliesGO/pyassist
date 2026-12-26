# pyext/rapport.py —— 好感度引擎（galgame 式关系成长，docs/质变缺口研究.md ③）。
# 调用方向：proactive/companion/persona_voice 及反馈链路 → 增减好感度/读关系状态。
# 存储：$HOME/rapport_state.json（好感度/阶段/共同经历/情绪/互动统计）。
#
# 形态设计（galgame 式）：
#   好感度（affection）——0-100 数值，靠互动积累，不是写死标签
#   阶段（stage）——陌生→认识→熟悉→信任→亲密→知心，好感度到阈值自动进化
#   成长触发——点赞/采纳/完成目标/共同经历/长时间陪伴 → 涨
#   衰减触发——忽略/踩/长期不理 → 跌（缓慢）
#   关系展示——「跟你有 47 点好感（熟悉）」，不是写死「老朋友」
import json
import os
import time

_STATE_FILE = "rapport_state.json"

# ─── 好感度系统（galgame 式）────────────────────────────

# 阶段阈值（好感度达到即升级）
STAGES = [
    (0,   "陌生",   "刚认识"),
    (20,  "认识",   "有点熟了"),
    (50,  "熟悉",   "比较熟了"),
    (100, "信任",   "信任你"),
    (200, "亲密",   "关系亲近"),
    (400, "知心",   "知心朋友"),
]
# 好感度上限
MAX_AFFECTION = 1000

# ─── 成长/衰减规则 ─────────────────────────────────────

# 涨好感的行为（reason → delta）
GAIN_RULES = {
    "thumbs_up": 3,        # 赞
    "proposal_adopt": 5,   # 采纳建议
    "goal_progress": 2,    # 目标推进
    "shared_task": 4,      # 共同完成任务
    "shared_discover": 3,  # 共同发现
    "shared_moment": 6,    # 特别时刻
    "interaction": 1,      # 日常互动（每天上限）
    "streak": 2,           # 连续陪伴
    "revisit_reply": 2,    # 回访有回应
}
# 跌好感的行为
LOSE_RULES = {
    "thumbs_down": -2,     # 踩
    "proposal_ignore": -1, # 忽略建议
    "neglect": -1,         # 长期不理（每天最多 -1）
}
# 每日涨好感上限（防灌水）
DAILY_GAIN_CAP = 20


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
        print("[rapport] 状态写入失败（忽略）: %s" % e)


def _today(now=None):
    return time.strftime("%Y%m%d", time.localtime(now if now is not None else time.time()))


# ─── 核心：好感度增减 ─────────────────────────────────

def add_affection(reason, delta=None, now=None):
    """涨好感（galgame 式）。reason 对应 GAIN_RULES 键，delta 可覆盖默认值。
    返回 {"ok", "affection", "delta", "stage", "leveled_up"}。
    """
    now = now if now is not None else time.time()
    d = delta if delta is not None else GAIN_RULES.get(reason, 1)
    d = max(0, int(d))
    if d == 0:
        return {"ok": True, "affection": get_affection(now), "delta": 0}
    data = load()
    # 每日上限
    today = _today(now)
    day_gain = int(data.get("day_gain") or 0)
    if data.get("day") != today:
        day_gain = 0
        data["day"] = today
    if day_gain >= DAILY_GAIN_CAP:
        return {"ok": True, "affection": get_affection(now), "delta": 0, "reason": "每日上限"}
    d = min(d, DAILY_GAIN_CAP - day_gain)
    data["day_gain"] = day_gain + d
    old = int(data.get("affection") or 0)
    new = min(MAX_AFFECTION, old + d)
    data["affection"] = new
    save(data)
    old_stage = stage_of(old)
    new_stage = stage_of(new)
    return {
        "ok": True, "affection": new, "delta": d,
        "stage": new_stage, "leveled_up": new_stage != old_stage
    }


def lose_affection(reason, delta=None, now=None):
    """跌好感。reason 对应 LOSE_RULES 键。"""
    now = now if now is not None else time.time()
    d = delta if delta is not None else LOSE_RULES.get(reason, -1)
    d = min(0, int(d))
    if d == 0:
        return {"ok": True, "affection": get_affection(now), "delta": 0}
    data = load()
    old = int(data.get("affection") or 0)
    new = max(0, old + d)
    data["affection"] = new
    save(data)
    return {
        "ok": True, "affection": new, "delta": d,
        "stage": stage_of(new), "leveled_up": False
    }


def get_affection(now=None):
    """当前好感度（0-1000）。"""
    return int(load().get("affection") or 0)


def stage_of(affection):
    """好感度 → 阶段名（阈值取最后一个命中的）。"""
    result = STAGES[0][1]
    for threshold, name, _ in STAGES:
        if affection >= threshold:
            result = name
    return result


def stage_info(affection=None):
    """阶段详情：{"name", "desc", "next", "progress"}（到下一级的进度 0-1）。"""
    if affection is None:
        affection = get_affection()
    name, desc, next_threshold = "", "", 0
    for i, (threshold, n, d) in enumerate(STAGES):
        if affection >= threshold:
            name, desc = n, d
            if i + 1 < len(STAGES):
                next_threshold = STAGES[i + 1][0]
    if next_threshold <= 0:
        return {"name": name, "desc": desc, "next": None, "progress": 1.0}
    progress = (affection - STAGES[-2][0]) / max(1, next_threshold - STAGES[-2][0]) if next_threshold else 0
    # 更精确的进度：当前阶段起点到下一级
    current_start = 0
    for threshold, n, _ in STAGES:
        if affection >= threshold:
            current_start = threshold
    progress = (affection - current_start) / max(1, next_threshold - current_start)
    return {"name": name, "desc": desc, "next": next_threshold, "progress": min(1.0, max(0.0, progress))}


def relationship_display(now=None):
    """关系展示文本（galgame 式：好感度 + 阶段）。如「好感 47 · 熟悉」"""
    aff = get_affection(now)
    stage = stage_of(aff)
    return "好感 %d · %s" % (aff, stage)


def relationship_summary(now=None):
    """关系状态一行（心智层 S5 注入用，≤100 字符）：「认识（47/200，共同经历 3 次）」。
    陌生阶段（好感 0）→ 空串（不注入）；知心（无下一级）省略 /next。
    注意：next 由 STAGES 直算，不用 stage_info（其 next 在末级有残留 quirk）。"""
    aff = get_affection(now)
    if aff <= 0:
        return ""
    stage, nxt = STAGES[0][1], None
    for threshold, name, _desc in STAGES:
        if aff >= threshold:
            stage = name
        else:
            nxt = threshold
            break
    shared_n = len(load().get("shared") or [])
    base = "%s（%d/%d" % (stage, aff, nxt) if nxt else "%s（%d" % (stage, aff)
    if shared_n:
        base += "，共同经历 %d 次" % shared_n
    return base + "）"


# ─── 共同经历（好感度成长素材）────────────────────────

def add_shared(text, kind="task", now=None):
    """记共同经历并涨好感。kind: task/discover/moment（对应 GAIN_RULES）。"""
    now = now if now is not None else time.time()
    text = (text or "").strip()[:80]
    if not text:
        return {"ok": False, "error": "空经历"}
    data = load()
    shared = data.get("shared") or []
    for s in shared:
        if s.get("text") == text:
            return {"ok": True, "action": "exists"}
    shared.append({"text": text, "kind": kind, "ts": now})
    data["shared"] = shared[-50:]
    save(data)
    # 涨好感
    reason = "shared_%s" % kind if "shared_%s" % kind in GAIN_RULES else "shared_task"
    r = add_affection(reason, now=now)
    return {"ok": True, "action": "added", "affection": r.get("affection"), "leveled_up": r.get("leveled_up")}


def recent_shared(n=3, now=None):
    shared = (load().get("shared") or [])
    shared.sort(key=lambda x: -float(x.get("ts") or 0))
    return shared[:n]


def shared_line(n=1):
    items = recent_shared(n)
    if not items:
        return ""
    return "上次一起弄的「%s」" % items[0].get("text", "")[:20]


# ─── 互动统计 ─────────────────────────────────────────

def touch_interaction(now=None):
    """记一次互动（涨好感 + 统计）。"""
    now = now if now is not None else time.time()
    data = load()
    data["interactions"] = int(data.get("interactions") or 0) + 1
    if not data.get("first_seen"):
        data["first_seen"] = now
    save(data)
    return add_affection("interaction", now=now)


def touch_streak(now=None):
    """连续陪伴（每天至少一次互动）→ 涨好感。"""
    now = now if now is not None else time.time()
    data = load()
    today = _today(now)
    last_day = data.get("streak_day")
    if last_day == today:
        return {"ok": True, "note": "今日已记"}
    data["streak_day"] = today
    data["streak"] = int(data.get("streak") or 0) + (1 if last_day and _next_day(last_day) == today else 0)
    if not last_day:
        data["streak"] = 1
    save(data)
    return add_affection("streak", now=now)


def _next_day(day_str):
    try:
        t = time.mktime(time.strptime(day_str, "%Y%m%d")) + 86400
        return time.strftime("%Y%m%d", time.localtime(t))
    except Exception:
        return ""


# ─── 情绪模式 ─────────────────────────────────────────

def record_mood(mood, trigger="", now=None):
    now = now if now is not None else time.time()
    data = load()
    moods = data.get("moods") or []
    moods.append({"mood": (mood or "放松")[:20], "trigger": (trigger or "")[:30], "ts": now})
    data["moods"] = moods[-50:]
    save(data)


def current_mood_hint(now=None):
    now = now if now is not None else time.time()
    data = load()
    moods = data.get("moods") or []
    if not moods:
        return ""
    last_mood = moods[-1].get("mood") or ""
    lt = time.localtime(now)
    hour = lt.tm_hour
    weekday = lt.tm_wday
    if hour >= 23 or hour < 5:
        return "最近辛苦了，注意休息"
    if weekday >= 5:
        return "周末愉快"
    if last_mood == "疲惫":
        return "最近似乎有点累"
    return ""


# ─── 关系点缀（给主动消息/对话用）──────────────────────

def rapport_bits(n=1):
    """给主动消息的关系点缀（共同经历/情绪/好感阶段）。返回 list[str]。"""
    bits = []
    sl = shared_line(n)
    if sl:
        bits.append(sl)
    # 好感阶段（galgame 式）
    rd = relationship_display()
    if rd:
        bits.append("（%s）" % rd)
    return bits[:n]


# ─── main：internal:rapport 通道 ─────────────────────────
# extras 契议：
#   {"action": "gain", "reason": "thumbs_up", "delta": "3"}
#   {"action": "lose", "reason": "thumbs_down", "delta": "-2"}
#   {"action": "shared_add", "text": "…", "kind": "task"}
#   {"action": "touch"}   → 记一次互动
#   {"action": "streak"}  → 连续陪伴
#   {"action": "summary"} → 打印关系总览
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "summary").strip()

    if action == "gain":
        r = add_affection(extras.get("reason") or "interaction",
                          int(extras.get("delta") or 0) or None)
        print("[rapport] 好感 +%s → %s（%s）%s" % (
            r.get("delta"), r.get("affection"), r.get("stage"),
            " ⬆️升级！" if r.get("leveled_up") else ""))
    elif action == "lose":
        r = lose_affection(extras.get("reason") or "neglect",
                           int(extras.get("delta") or 0) or None)
        print("[rapport] 好感 %s → %s（%s）" % (r.get("delta"), r.get("affection"), r.get("stage")))
    elif action == "shared_add":
        r = add_shared(extras.get("text") or "", (extras.get("kind") or "task").strip())
        print("[rapport] 共同经历：%s" % r)
    elif action == "touch":
        r = touch_interaction()
        print("[rapport] 互动 +%s → %s" % (r.get("delta"), r.get("affection")))
    elif action == "streak":
        r = touch_streak()
        print("[rapport] 陪伴：%s" % r)
    elif action == "summary":
        info = stage_info()
        print("[rapport] %s | 阶段：%s（%s）| 共同经历 %d | 互动 %d 次" % (
            relationship_display(), info["name"], info["desc"],
            len(load().get("shared") or []), int(load().get("interactions") or 0)))
    else:
        print("[rapport] 未知 action=%s" % action)
