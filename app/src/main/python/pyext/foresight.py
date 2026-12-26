# pyext/foresight.py —— 预见（主动形态研究 §二维度3「预见」）：事没发生先想到。
# 调用方向：ProactiveScheduler 每小时/每 30 分钟 → internal:foresight 通道 → main() →
#   check_upcoming() → proactive.compose("meeting_soon"/"urgent_remind") 破窗/提醒。
#
# 形态设计：工具只响应，人会想着将来。三类预见：
#   meeting（日程/会议临近）→ 提前 15min/1h 破窗
#   promise（你定的时间约定）→ 提前 30min 提醒
#   custom（用户设的前瞻项）→ 按设定时间提醒
# 数据源：前瞻项自存（foresight_state.json）+ 记忆里的「时间约定」（best-effort）。
import json
import os
import time

_STATE_FILE = "foresight_state.json"
# 提前提醒的分层（秒）：meeting 15min/1h，promise 30min
LEAD_MEETING_URGENT = 15 * 60     # 15 分钟内 = 破窗
LEAD_MEETING_NORMAL = 60 * 60     # 1 小时内 = 正常提醒
LEAD_PROMISE = 30 * 60            # 30 分钟内 = 提醒


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def load():
    try:
        with open(_state_path(), "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {"items": []}
    except Exception:
        return {"items": []}


def save(data):
    p = _state_path()
    tmp = p + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, p)
    except Exception as e:
        print("[foresight] 状态写入失败（忽略）: %s" % e)


def add_item(kind, text, at_ts, now=None, lead_sec=None):
    """记一个前瞻事项。kind: meeting/promise/custom。at_ts: 到点时刻（epoch 秒）。

    lead_sec：提前提醒秒数（None=按 kind 默认）。
    """
    now = now if now is not None else time.time()
    text = (text or "").strip()[:80]
    if not text:
        return {"ok": False, "error": "空事项"}
    try:
        at_ts = float(at_ts)
    except Exception:
        return {"ok": False, "error": "时间非法"}
    kind = kind if kind in ("meeting", "promise", "custom") else "custom"
    data = load()
    items = data.get("items") or []
    # 去重
    for it in items:
        if it.get("text") == text and not it.get("done") and abs(float(it.get("at") or 0) - at_ts) < 60:
            return {"ok": True, "action": "exists"}
    items.append({
        "kind": kind, "text": text, "at": at_ts, "created": now,
        "lead": lead_sec, "notified_urgent": False, "notified_normal": False, "done": False
    })
    data["items"] = items[-50:]
    save(data)
    return {"ok": True, "action": "added", "at": at_ts}


def _lead_for(item):
    if item.get("lead"):
        return float(item["lead"])
    kind = item.get("kind") or "custom"
    return LEAD_PROMISE if kind == "promise" else LEAD_MEETING_NORMAL


def check_upcoming(now=None):
    """检查临近事项，返回该提醒的列表。每项：{item, level}（urgent/normal）。

    只返回「到提醒窗口且还没提醒过该级别」的项。
    """
    now = now if now is not None else time.time()
    items = (load().get("items") or [])
    due = []
    for it in items:
        if it.get("done"):
            continue
        at = float(it.get("at") or 0)
        if at <= 0:
            continue
        lead = _lead_for(it)
        until = at - now
        # 已过时不提醒
        if until < -60:
            continue
        # 紧急窗口（15 分钟内）→ 破窗
        if until <= LEAD_MEETING_URGENT:
            if not it.get("notified_urgent"):
                due.append({"item": it, "level": "urgent"})
            # 已破窗则不再降级普通提醒
        # 普通窗口（lead 内）→ 提醒
        elif until <= lead and not it.get("notified_normal"):
            due.append({"item": it, "level": "normal"})
    return due


def mark_notified(text, level, now=None):
    """标记已提醒（防重复）。"""
    data = load()
    for it in data.get("items") or []:
        if it.get("text") == text and not it.get("done"):
            if level == "urgent":
                it["notified_urgent"] = True
            else:
                it["notified_normal"] = True
            save(data)
            return True
    return False


def mark_done(text):
    data = load()
    for it in data.get("items") or []:
        if it.get("text") == text:
            it["done"] = True
            save(data)
            return True
    return False


def _body_for(item, level):
    """预见正文（不带语气）。"""
    kind = item.get("kind") or "custom"
    text = item.get("text") or ""
    at = float(item.get("at") or 0)
    until_min = max(1, int((at - time.time()) / 60))
    if kind == "meeting":
        if level == "urgent":
            return "会议「%s」还有 %d 分钟就要开了！" % (text[:20], until_min)
        return "提醒：「%s」快到了（约 %d 分钟后）。" % (text[:20], until_min)
    if kind == "promise":
        return "你定的「%s」快到时间了（%d 分钟后）。" % (text[:20], until_min)
    return "「%s」快到了（%d 分钟后）。" % (text[:20], until_min)


def sync_calendar(now=None, hours=24):
    """日历集成：读系统日历未来 N 小时的事件，自动建前瞻项（见/预见数据源）。

    返回 {"ok", "added", "skipped"}。已有的同名同期事项跳过（去重）。
    """
    now = now if now is not None else time.time()
    try:
        from pyassist import _bridge
        raw = _bridge.get_bridge().calendar.imminentEvents(hours)
    except Exception as e:
        print("[foresight] 日历读取失败（忽略）: %s" % e)
        return {"ok": False, "error": str(e)}
    try:
        events = json.loads(raw) if raw else []
    except Exception:
        events = []
    if not isinstance(events, list):
        events = []
    added = 0
    for ev in events:
        if not isinstance(ev, dict):
            continue
        title = (ev.get("title") or "").strip()
        dtstart = float(ev.get("dtstart") or 0)
        if not title or dtstart <= 0:
            continue
        r = add_item("meeting", title, at_ts=dtstart / 1000.0, now=now)
        if r.get("action") == "added":
            added += 1
    return {"ok": True, "added": added, "skipped": len(events) - added}


# ─── main：internal:foresight 通道 ─────────────────────────
# extras 契议：
#   {"action": "check"}                    → 检查临近事项并提醒/破窗
#   {"action": "add", "kind":"meeting", "text":"周会", "at": "1730000000"}
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "check").strip()

    if action == "add":
        r = add_item(
            (extras.get("kind") or "custom").strip(),
            extras.get("text") or "",
            extras.get("at") or 0
        )
        print("[foresight] 记下前瞻：%s" % r)
    elif action == "check":
        now = time.time()
        # 先同步日历（预见数据源），再检查临近
        try:
            sync_result = sync_calendar(now=now)
            if sync_result.get("added"):
                print("[foresight] 日历同步：%d 个新事件入前瞻" % sync_result["added"])
        except Exception as e:
            print("[foresight] 日历同步失败（忽略）: %s" % e)
        due = check_upcoming(now)
        if not due:
            print("[foresight] 暂无临近事项")
            return
        for d in due:
            item = d["item"]
            level = d["level"]
            body = _body_for(item, level)
            if level == "urgent":
                # 破窗：悬浮通知
                try:
                    from pyext import proactive
                    title = "会议提醒" if item.get("kind") == "meeting" else "时间提醒"
                    proactive.alert(title, body, now=now)
                    mark_notified(item.get("text"), "urgent", now=now)
                except Exception as e:
                    print("[foresight] 破窗失败（忽略）: %s" % e)
            else:
                # 普通：聊天提醒
                try:
                    from pyext import proactive
                    r = proactive.compose(
                        "remind", payload={"what": body}, situation={}, now=now, force=True
                    )
                    if r.get("ok"):
                        from pyassist import _bridge
                        _bridge.get_bridge().chat.post(r["text"], "主动·预见", bool(r.get("silent")))
                        mark_notified(item.get("text"), "normal", now=now)
                        print("[foresight] 前瞻提醒：%s" % body[:50])
                except Exception as e:
                    print("[foresight] 提醒失败（忽略）: %s" % e)
    else:
        print("[foresight] 未知 action=%s" % action)
