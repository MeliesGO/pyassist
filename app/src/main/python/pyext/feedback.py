# pyext/feedback.py —— 反馈→记忆写回（飞轮 P0，docs/飞轮闭环施工方案.md）。
# 调用方向：Kotlin AiChatViewModel.setFeedback → internal:feedback 通道 → main() →
#   on_thumbs() / on_proposal() → memdb.adjust_feedback / playbook.upsert。
# 这是飞轮最后一环：赞/踩/采纳真的改记忆与手册，下次 recall 注入的排序/内容随之变化。
#
# 设计（方案§五）：调权微调不覆盖语义（±0.1/0.15，clamp ±0.4）；只找相关记忆，不盲改全库。
# best-effort：任何异常不影响主流程（反馈写 UI 已完成，写回失败只记日志）。
import time

# 赞踩调权步长（微调排序，不覆盖语义）
THUMBS_UP_DELTA = 0.1
THUMBS_DOWN_DELTA = -0.15
# 踩到低于此分 → 直接删（用户明确说不要）
DELETE_THRESHOLD = -0.3


def _snippet(text, n=40):
    s = (text or "").strip().replace("\n", " ")
    return s[:n]


def on_thumbs(content, score, task="", now=None):
    """赞（score>0）/踩（score<0）→ 调权相关记忆。

    content：被赞/踩的对话内容（或任务文本）
    score：+1 赞 / -1 踩
    task：当前任务上下文（可空，用于提升 recall 命中）
    返回 {"ok", "adjusted", "deleted", "saved"} 统计。
    """
    now = now if now is not None else time.time()
    try:
        score = int(score)
    except Exception:
        score = 0
    if score == 0:
        return {"ok": True, "adjusted": 0, "deleted": 0, "saved": 0, "note": "无正负"}
    delta = THUMBS_UP_DELTA if score > 0 else THUMBS_DOWN_DELTA

    from pyext import memdb
    query = (task or "").strip() or _snippet(content, 60)
    stats = {"ok": True, "adjusted": 0, "deleted": 0, "saved": 0}

    # ① 找相关记忆（用任务/内容做查询，top 3 够——只调最相关的，不盲改）
    hits = []
    try:
        hits = memdb.db().recall(query, top_k=3, min_score=0.12) or []
    except Exception as e:
        print("[feedback] recall 失败（忽略）: %s" % e)

    for r in hits:
        mid = r.get("id")
        if mid is None:
            continue
        try:
            res = memdb.db().adjust_feedback(mid, delta)
            if res.get("ok"):
                stats["adjusted"] += 1
                # 踩到阈值 → 删（用户明确不要这类）
                if score < 0 and (res.get("user_adj") or 0) <= DELETE_THRESHOLD:
                    memdb.db().forget(memory_id=mid)
                    stats["deleted"] += 1
        except Exception as e:
            print("[feedback] adjust id=%s 失败（忽略）: %s" % (mid, e))

    # ② 赞且没找到相关记忆 → 存一条 user_pref（它的偏好值得记）
    if score > 0 and not hits:
        try:
            body = _snippet(content, 120)
            if body and len(body) > 6:
                memdb.db().remember(
                    "user_pref",
                    "用户偏好：%s" % body,
                    {"src": "thumbs_up", "ts": now}
                )
                stats["saved"] += 1
        except Exception as e:
            print("[feedback] 偏好沉淀失败（忽略）: %s" % e)

    print("[feedback] 赞踩写回：score=%s adjusted=%d deleted=%d saved=%d" % (
        score, stats["adjusted"], stats["deleted"], stats["saved"]))
    return stats


def on_proposal(task, adopted, now=None):
    """提案采纳/忽略 → 写 user_pref 进操作手册（adopted=True）或记 rejected（False）。

    task：提案的自然语言指令（采纳后 agent 会执行的那句）
    adopted：True=采纳 / False=忽略
    """
    now = now if now is not None else time.time()
    task = (task or "").strip()
    if not task:
        return {"ok": True, "note": "空任务"}
    try:
        from pyext import playbook
        if adopted:
            # 采纳 = 这是他想要的 → 记 user_pref（下次同类自动带入）
            text = "用户偏好：%s" % _snippet(task, 50)
            stats = playbook.merge_ops([{"action": "add", "cat": "user_pref", "text": text}],
                                       src="feedback")
            print("[feedback] 提案采纳→手册 user_pref：%s" % stats)
            # 同时写一条 memory（双写：手册管打法，记忆管事实）
            try:
                from pyext import memdb
                memdb.db().remember("user_pref", text, {"src": "proposal_adopted", "ts": now})
            except Exception:
                pass
            return {"ok": True, "action": "adopted", "playbook": stats}
        else:
            # 忽略 = 这类方向他不要 → 记入 proactive 被拒（今天不再提同类）
            try:
                from pyext import proactive
                scene = "proposal_" + _snippet(task, 20)
                proactive.mark_rejected(scene, now=now)
            except Exception:
                pass
            print("[feedback] 提案忽略→今日不再提同类")
            return {"ok": True, "action": "ignored"}
    except Exception as e:
        print("[feedback] 提案写回失败（忽略）: %s" % e)
        return {"ok": False, "error": str(e)}


# ─── main：internal:feedback 通道 ─────────────────────────
# extras 契约：
#   {"kind": "thumbs", "content": "...", "score": "1|-1", "task": "..."}
#   {"kind": "proposal", "task": "...", "adopted": "1|0"}
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    kind = (extras.get("kind") or "").strip()
    if kind == "thumbs":
        on_thumbs(
            content=extras.get("content") or "",
            score=int(extras.get("score") or 0),
            task=extras.get("task") or ""
        )
    elif kind == "proposal":
        on_proposal(
            task=extras.get("task") or "",
            adopted=(extras.get("adopted") or "").strip() in ("1", "true", "yes")
        )
    else:
        print("[feedback] 未知 kind=%s，忽略" % kind)
