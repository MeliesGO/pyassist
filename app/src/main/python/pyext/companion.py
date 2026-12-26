# pyext/companion.py —— 贴心朋友·回访（主动形态 ⑤，docs/主动形态研究.md）。
# 调用方向：ProactiveScheduler/agent 提及承诺 → internal:companion 通道 → main() →
#   add_followup() / due_followups() → proactive.compose() 像朋友一样回访。
#
# 形态设计：真朋友记得你提过的事，过几天回访「上次说的那个…想得怎么样了」。
# 三类回访：
#   promise（你说「我再想想/改天弄」）→ 2-3 天后回访
#   task（我做了/挂了什么）→ 1 天后回访「那个…还好用吗」
#   question（你问了但没结论）→ 3 天后回访「上次那个问题…」
import os
import time

from pyext import statestore

_STATE_FILE = "companion_state.json"
# 各类回访延迟（秒）；宁可晚不早（朋友不催）
DELAYS = {
    "promise": 2 * 86400,   # 你说「再想想」→ 2 天后
    "task": 1 * 86400,      # 做完事 → 1 天后问体验
    "question": 3 * 86400,  # 悬而未决 → 3 天后
}
# 最多同时挂几个待回访（防堆积）
MAX_PENDING = 10


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def load():
    try:
        d = statestore.get_json("companion_state", _state_path(), {"items": []})
        return d if isinstance(d, dict) else {"items": []}
    except Exception:
        return {"items": []}


def save(data):
    try:
        statestore.put_json("companion_state", data)
    except Exception as e:
        print("[companion] 状态写入失败（忽略）: %s" % e)


def add_followup(kind, text, now=None, delay_sec=None):
    """记一个待回访事项。kind: promise/task/question。text: 你提到的事。"""
    now = now if now is not None else time.time()
    text = (text or "").strip()[:120]
    if not text:
        return {"ok": False, "error": "空事项"}
    kind = kind if kind in DELAYS else "promise"
    delay = delay_sec if delay_sec is not None else DELAYS[kind]
    data = load()
    items = data.get("items") or []
    # 去重：同 text 已在待办则只延后，不重复
    for it in items:
        if it.get("text") == text and not it.get("done"):
            it["due"] = now + delay
            save(data)
            return {"ok": True, "action": "deferred", "due": it["due"]}
    if len([i for i in items if not i.get("done")]) >= MAX_PENDING:
        # 超上限：挤掉最早的未完成
        items = [i for i in items if i.get("done") or i.get("due", 0) > now]
    items.append({
        "kind": kind, "text": text, "due": now + delay,
        "created": now, "done": False, "asked": 0
    })
    data["items"] = items[-30:]  # 留最近 30 条
    save(data)
    return {"ok": True, "action": "added", "due": now + delay}


def due_followups(now=None):
    """到期该回访的事项（未完成且 due ≤ now）。返回 list，按 due 旧→新。"""
    now = now if now is not None else time.time()
    items = (load().get("items") or [])
    due = [i for i in items if not i.get("done") and float(i.get("due") or 0) <= now]
    due.sort(key=lambda x: float(x.get("due") or 0))
    return due


def mark_done(text, now=None):
    """标记已回访/已解决（用户回应后清）。"""
    data = load()
    for it in data.get("items") or []:
        if it.get("text") == text:
            it["done"] = True
            it["resolved_at"] = now if now is not None else time.time()
            save(data)
            return True
    return False


def mark_asked(text, now=None):
    """已问过一次（防同一件事反复催）。"""
    data = load()
    for it in data.get("items") or []:
        if it.get("text") == text and not it.get("done"):
            it["asked"] = int(it.get("asked") or 0) + 1
            # 问过 2 次还没下文就别再催了（朋友不唠叨）
            if it["asked"] >= 2:
                it["done"] = True
            save(data)
            return it.get("asked")
    return 0


def _revisit_body(item):
    """回访正文（不带语气，persona_voice.render 会包装）。"""
    kind = item.get("kind") or "promise"
    text = item.get("text") or ""
    if kind == "promise":
        return "上次你说「%s」，想得怎么样了？不急，就是提一句。" % text[:30]
    if kind == "task":
        return "昨天帮你弄的「%s」，还好用吗？有啥要调的随时说。" % text[:30]
    if kind == "question":
        return "上次聊到「%s」，后来有结论了吗？需要我再查查看？" % text[:30]
    return "对了，「%s」那个事，你这边咋样了？" % text[:30]


def compose_revisit(item, style="warm", now=None):
    """端到端：到期事项 → 朋友口吻回访文本。返回 str 或 None。"""
    body = _revisit_body(item)
    try:
        from pyext import persona_voice as pv
        from pyext import situation as sit
        text = pv.render(body, scene="revisit", style=style,
                         context_line=sit.context_line(now))
    except Exception:
        text = body
    return text[:300] if text.strip() else None


def pending_summary(now=None):
    """给晨间/复盘用的待回访摘要（≤3 条，说人话）。"""
    items = [i for i in (load().get("items") or []) if not i.get("done")]
    if not items:
        return ""
    lines = [str(i.get("text") or "")[:25] for i in items[:3] if i.get("text")]
    if not lines:
        return ""
    return "、".join(lines)


# ─── main：internal:companion 通道 ─────────────────────────
# extras 契议：
#   {"action": "add", "kind": "promise|task|question", "text": "..."}
#   {"action": "due"}        → 到期回访（走 chat_post，每次最多 1 条防唠叨）
#   {"action": "summary"}    → 待回访摘要（晨间注入用）
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "due").strip()

    if action == "add":
        r = add_followup(
            (extras.get("kind") or "promise").strip(),
            extras.get("text") or ""
        )
        print("[companion] 记下待回访：%s" % r)
    elif action == "due":
        now = time.time()
        due = due_followups(now)
        if not due:
            print("[companion] 暂无到期回访")
            return
        # 每次只回访 1 条（朋友不唠叨）
        item = due[0]
        text = compose_revisit(item, now=now)
        if text:
            try:
                from pyassist import _bridge
                result = _bridge.get_bridge().chat.post(text, "朋友·回访", False)
                import json as _json
                try:
                    res = _json.loads(result) if isinstance(result, str) else {}
                except Exception:
                    res = {}
                if res.get("ok"):
                    mark_asked(item.get("text"), now=now)
                    print("[companion] 回访开口成功：%s" % text[:60])
                else:
                    print("[companion] chat_post 返回失败：%s | 文本=%s" % (res, text[:40]))
            except Exception as e:
                import traceback
                print("[companion] 回访异常：%s\n%s" % (e, traceback.format_exc()))
    elif action == "summary":
        s = pending_summary()
        if s:
            print("[companion] %s" % s)
    else:
        print("[companion] 未知 action=%s" % action)
