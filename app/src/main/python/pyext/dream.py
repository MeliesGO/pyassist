# pyext/dream.py —— 睡眠式记忆巩固（Dreaming v1）。
# 调用方向：NightOps 主批（stages=dream）→ consolidate()；internal:dream 手动 → main()；
#   mindctx.S1 → cue_line() 注入次日提示；memdb.recall 读取侧自动跳过失效条目。
# 设计（可回溯/可修正/可遗忘）：
#   - 纯规则确定性，不调用 LLM（离线可跑、可单测、零 token）；
#   - 不删行只改 meta 生命周期字段（status/valid_from/valid_to/confidence/source/last_used/
#     superseded_by/dream_*），scan/管理面仍全量可见；restore_latest_dream() 可整批恢复；
#   - 改前快照 backups/dream_<时间>.json（保留最近 7 份），备份失败中止不动库；
#   - 批量 meta 更新单事务（memdb.update_meta_many）；重复跑幂等（无变化不写库不留备份）；
#   - 时效过期（通知/屏幕快照）、近重复合并、偏好/知识极性冲突裁决（新者胜出）；
#   - 产出次日提示 cues 写 state.db state_kv[dream_state] + dspace「dream」审计留痕。
#   - 验证码永不进提示（与 memhook._OTP_WORDS 单一来源）。
import json
import math
import os
import sqlite3
import time
from operator import mul

from pyext import memdb as _memdb
from pyext import statestore

STATE_DOMAIN = "dream_state"
STATE_FILE = "dream_state.json"
BACKUP_DIR = "backups"
BACKUP_PREFIX = "dream_"
BACKUP_KEEP = 7
VERSION = 1
_SCAN_LIMIT = 100000
_CUE_MAX = 5
_CUE_WINDOW_DAYS = 7.0
_CUE_FRESH_SEC = 36 * 3600
_CUE_KIND_BOOST = {
    "notify": 0.25, "mind": 0.20, "user_pref": 0.15,
    "knowledge": 0.10, "experience": 0.05,
}
_CUE_KINDS = tuple(_CUE_KIND_BOOST.keys())
_DEFAULT_CONFIDENCE = {
    "notify": 0.65, "user_pref": 0.85, "experience": 0.75,
    "knowledge": 0.80, "mind": 0.70, "screen_hv": 0.50,
}
_INACTIVE = ("expired", "superseded")
_MERGE_KINDS = ("experience", "knowledge", "user_pref")
_CONFLICT_KINDS = ("user_pref", "knowledge")
_FEATURE_KINDS = frozenset(_MERGE_KINDS) | frozenset(_CONFLICT_KINDS)
_NEAR_DUP_COS = 0.93
_CONFLICT_COS = 0.55
_CONFLICT_JACCARD = 0.30

# 通知记忆的时效（秒）：取件码短、账单中、日程/普通通知较长；uid 类事实不设 TTL。
_PKG_WORDS = ("取件码", "取件", "快递", "驿站", "丰巢", "菜鸟", "派件", "包裹")
_BILL_WORDS = ("账单", "还款", "扣款", "支出", "收入", "到账", "工资")
_SCHED_WORDS = ("会议", "日程", "预约", "面试", "开会", "航班", "车次", "值机")

_ANTONYM_PAIRS = (
    ("简短", "详细"), ("简短", "冗长"), ("简洁", "详细"), ("简洁", "啰嗦"),
    ("开启", "关闭"), ("打开", "关闭"), ("打开", "关上"),
    ("支持", "反对"), ("允许", "禁止"),
    ("增加", "减少"), ("提高", "降低"), ("提前", "推迟"),
    ("自动", "手动"), ("保留", "删除"), ("宽松", "严格"),
    ("本地", "云端"), ("早上", "晚上"), ("上午", "下午"),
)
_NEG_FALSE = ("不错", "不仅", "不过", "不管", "无论", "不同", "不断")
_NEG_MARKERS = (
    "不喜欢", "不要", "不用", "不能", "不可以", "不支持", "不允许", "不想",
    "别再", "别用", "别把", "禁止", "避免", "反对", "拒绝", "讨厌", "不",
)


def _home():
    return os.environ.get("HOME") or "."


def _num(v):
    if isinstance(v, bool):
        return None
    try:
        x = float(v)
    except Exception:
        return None
    if math.isnan(x) or math.isinf(x):
        return None
    return x


def _meta_dict(meta):
    return dict(meta) if isinstance(meta, dict) else {}


def _meta_active(meta):
    status = str((meta or {}).get("status") or "active").strip().lower()
    return status not in _INACTIVE


def _default_confidence(kind):
    return _DEFAULT_CONFIDENCE.get(kind or "knowledge", 0.70)


def _confidence(entry):
    meta = entry.get("meta") or {}
    conf = _num(meta.get("confidence"))
    if conf is None:
        return _default_confidence(entry.get("kind"))
    return max(0.0, min(1.0, conf))


def _source_of(meta, kind):
    for key in ("source", "src", "via"):
        v = meta.get(key)
        if isinstance(v, str) and v.strip():
            return v.strip()[:40]
    return kind or "knowledge"


def enrich_fields(entry, meta, now):
    """缺失的生命周期/来源元数据补全（纯函数；已有值不覆盖，幂等）。"""
    meta = _meta_dict(meta)
    kind = entry.get("kind") or "knowledge"
    created = _num(entry.get("created_at")) or _num(entry.get("updated_at")) or now
    updated = _num(entry.get("updated_at")) or created
    fields = {}
    if _num(meta.get("valid_from")) is None:
        fields["valid_from"] = created
    if _num(meta.get("last_used")) is None:
        fields["last_used"] = max(created, updated)
    if not (isinstance(meta.get("source"), str) and meta.get("source").strip()):
        fields["source"] = _source_of(meta, kind)
    conf = _num(meta.get("confidence"))
    if conf is None or conf < 0.0 or conf > 1.0:
        fields["confidence"] = _default_confidence(kind)
    if not (isinstance(meta.get("status"), str) and meta.get("status").strip()):
        fields["status"] = "active"
    ver = _num(meta.get("dream_version"))
    if ver is None or ver < VERSION:
        fields["dream_version"] = VERSION
    return fields


def ttl_seconds(kind, content):
    """记忆时效（秒）；None=不按时间过期（偏好/知识/经验/心智摘要长期有效）。"""
    if kind == "notify":
        c = content or ""
        if any(w in c for w in _PKG_WORDS):
            return 7 * 86400
        if any(w in c for w in _BILL_WORDS):
            return 30 * 86400
        if any(w in c for w in _SCHED_WORDS):
            return 14 * 86400
        return 14 * 86400
    if kind == "screen_hv":
        return 30 * 86400
    return None


def _expiry_reason(entry, meta, now):
    vt = _num(meta.get("valid_to"))
    if vt is not None and vt > 0:
        return "valid_to" if vt <= now else None
    ttl = ttl_seconds(entry.get("kind"), entry.get("content"))
    if not ttl:
        return None
    base = (_num(meta.get("valid_from"))
            or _num(entry.get("created_at"))
            or _num(entry.get("updated_at"))
            or now)
    return "ttl" if now - base > ttl else None


def _has_negation(text):
    t = (text or "")
    for w in _NEG_FALSE:
        t = t.replace(w, "")
    return any(m in t for m in _NEG_MARKERS)


def _similarity(a, b):
    cos = sum(map(mul, a.get("vec") or (), b.get("vec") or ()))
    ak, bk = a.get("kws") or set(), b.get("kws") or set()
    union = len(ak | bk)
    jac = len(ak & bk) / (union or 1)
    return cos, jac


def conflict_reason(a, b):
    """同 kind 两条记忆是否语义冲突（纯函数）：高相似 + 极性相反/反义词对。
    保守：阈值不足或仅共享主题（喜欢猫 vs 喜欢狗）判不冲突。"""
    if a.get("kind") != b.get("kind"):
        return None
    cos, jac = _similarity(a, b)
    if cos < _CONFLICT_COS or jac < _CONFLICT_JACCARD:
        return None
    ta, tb = a.get("content") or "", b.get("content") or ""
    if _has_negation(ta) != _has_negation(tb):
        return "polarity"
    for p, q in _ANTONYM_PAIRS:
        if ((p in ta and q not in ta and q in tb and p not in tb)
                or (q in ta and p not in ta and p in tb and q not in tb)):
            return "antonym:%s/%s" % (p, q)
    return None


def _prep_entry(entry, meta):
    kind = entry.get("kind") or "knowledge"
    content = entry.get("content") or ""
    out = {
        "id": int(entry["id"]),
        "kind": kind,
        "content": content,
        "meta": meta,
        "hits": _num(entry.get("hits")) or 0.0,
        "updated_at": _num(entry.get("updated_at")) or 0.0,
        "created_at": _num(entry.get("created_at")) or 0.0,
        "vec": (),
        "kws": set(),
    }
    if kind in _FEATURE_KINDS:
        out["kws"] = set(_memdb._features(content).keys())
        out["vec"] = tuple(_memdb._embed(content))
    return out


def _final_winner(rid, superseded):
    seen = set()
    cur = rid
    while cur in superseded and cur not in seen:
        seen.add(cur)
        cur = superseded[cur][0]
    return cur


def _otp_words():
    try:
        from pyext import memhook
        return memhook._OTP_WORDS
    except Exception:
        return ("验证码", "校验码")


def _build_cues(entries, now):
    """次日提示候选（纯函数）：近期+高置信+命中优先，最多 5 条，OTP 永不上。"""
    otp = _otp_words()
    scored = []
    seen = set()
    for e in entries:
        kind = e.get("kind") or "knowledge"
        content = (e.get("content") or "").strip()
        if kind not in _CUE_KINDS or not content:
            continue
        if any(w in content for w in otp):
            continue
        meta = e.get("meta") or {}
        activity = max(
            _num(meta.get("last_used")) or 0.0,
            _num(e.get("updated_at")) or 0.0,
            _num(e.get("created_at")) or 0.0,
            _num(meta.get("valid_from")) or 0.0,
        ) or now
        age_days = max(0.0, (now - activity) / 86400.0)
        if age_days > _CUE_WINDOW_DAYS:
            continue
        key = " ".join(content.lower().split())
        if key in seen:
            continue
        seen.add(key)
        score = (_confidence(e) + _CUE_KIND_BOOST.get(kind, 0.0)
                 + min(_num(e.get("hits")) or 0.0, 5.0) * 0.04 - age_days * 0.03)
        scored.append((score, activity, int(e["id"]), kind, content))
    scored.sort(key=lambda x: (-x[0], -x[1], x[2]))
    return [{"id": rid, "kind": kind, "text": content[:80], "score": round(score, 3)}
            for score, _act, rid, kind, content in scored[:_CUE_MAX]]


def _plan(entries, now):
    """巩固计划（纯函数）：返回 updates/统计/cues，不改库。"""
    updates = {}

    def touch(rid, fields):
        if fields:
            updates.setdefault(rid, {}).update(fields)

    enriched_ids = []
    expired_ids = []
    prepared = []
    for e in entries:
        meta = _meta_dict(e.get("meta"))
        rid = int(e["id"])
        if not _meta_active(meta):
            continue
        fields = enrich_fields(e, meta, now)
        if fields:
            enriched_ids.append(rid)
            touch(rid, fields)
            meta = dict(meta)
            meta.update(fields)
        reason = _expiry_reason(e, meta, now)
        if reason:
            expired_ids.append(rid)
            touch(rid, {
                "status": "expired", "valid_to": now, "dream_reason": reason,
                "dreamed_at": now, "dream_version": VERSION,
            })
            continue
        prepared.append(_prep_entry(e, meta))

    by_kind = {}
    for p in prepared:
        by_kind.setdefault(p["kind"], []).append(p)

    # 1) 冲突裁决：同 kind 高相似且极性相反 → 旧者被新者替代（新者胜出）
    conflict_losers = {}
    conflicts = []
    for kind in _CONFLICT_KINDS:
        arr = sorted(by_kind.get(kind, []),
                     key=lambda x: (x["updated_at"], x["created_at"], x["id"]))
        for i, older in enumerate(arr):
            for newer in arr[i + 1:]:
                reason = conflict_reason(older, newer)
                if reason:
                    conflict_losers[older["id"]] = (newer["id"], reason)
                    conflicts.append({"loser": older["id"], "winner": newer["id"],
                                      "reason": reason})
                    break
    for loser, (_w, reason) in conflict_losers.items():
        winner = _final_winner(loser, conflict_losers)
        touch(loser, {
            "status": "superseded", "superseded_by": winner, "valid_to": now,
            "dream_reason": "conflict:%s" % reason, "dreamed_at": now,
            "dream_version": VERSION,
        })

    # 2) 近重复合并：仅经验/知识/偏好，余弦 ≥0.93；存活者按置信/命中/新近选
    merge_losers = {}
    merges = []
    merged_from_winner = {}
    for kind in _MERGE_KINDS:
        arr = [p for p in sorted(by_kind.get(kind, []), key=lambda x: x["id"])
               if p["id"] not in conflict_losers]
        clusters = []
        for p in arr:
            placed = False
            for cl in clusters:
                cos, _jac = _similarity(p, cl[0])
                if cos >= _NEAR_DUP_COS:
                    cl.append(p)
                    placed = True
                    break
            if not placed:
                clusters.append([p])
        for cl in clusters:
            if len(cl) < 2:
                continue
            winner = max(cl, key=lambda x: (
                _confidence(x), x["hits"], x["updated_at"], x["created_at"], x["id"]))
            loser_ids = sorted(p["id"] for p in cl if p["id"] != winner["id"])
            if not loser_ids:
                continue
            for lid in loser_ids:
                merge_losers[lid] = winner["id"]
                touch(lid, {
                    "status": "superseded", "superseded_by": winner["id"],
                    "valid_to": now, "dream_reason": "near_duplicate",
                    "dreamed_at": now, "dream_version": VERSION,
                })
            merged_from_winner[winner["id"]] = loser_ids
            merges.append({"winner": winner["id"], "losers": loser_ids})

    # 冲突败者若其「胜者」又在近重合并中落败：superseded_by 追到最终存活者，不留悬挂指针
    chain = {k: v[0] for k, v in conflict_losers.items()}
    chain.update(merge_losers)
    for loser in conflict_losers:
        final = _final_winner(loser, {k: (v, "") for k, v in chain.items()})
        if final != conflict_losers[loser][0]:
            touch(loser, {"superseded_by": final})

    final_active = []
    for p in prepared:
        if p["id"] in conflict_losers or p["id"] in merge_losers:
            continue
        final_active.append(p)

    for wid, loser_ids in merged_from_winner.items():
        src = next((p for p in prepared if p["id"] == wid), None)
        existing = ((src or {}).get("meta") or {}).get("dream_merged_from") \
            if src is not None else None
        merged_from = list(existing) if isinstance(existing, list) else []
        merged_from.extend(loser_ids)
        cleaned = sorted({int(x) for x in merged_from
                          if isinstance(x, (int, float)) and not isinstance(x, bool)})[-20:]
        touch(wid, {"dream_merged_from": cleaned, "dreamed_at": now,
                    "dream_version": VERSION})

    cues = _build_cues(final_active, now)
    return {
        "updates": updates,
        "enriched": enriched_ids,
        "expired_ids": expired_ids,
        "conflicts": conflicts,
        "merged_losers": merge_losers,
        "merges": merges,
        "cues": cues,
        "active_after": final_active,
    }


def _backup_dir():
    return os.path.join(_home(), BACKUP_DIR)


def _write_backup(changed_entries, now):
    bdir = _backup_dir()
    os.makedirs(bdir, exist_ok=True)
    stamp = time.strftime("%Y%m%d_%H%M%S", time.localtime(now))
    base = os.path.join(bdir, "%s%s" % (BACKUP_PREFIX, stamp))
    path = base + ".json"
    i = 1
    while os.path.exists(path):
        path = "%s_%d.json" % (base, i)
        i += 1
    tmp = path + ".tmp"
    payload = {"version": VERSION, "at": now, "entries": changed_entries}
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False)
    os.replace(tmp, path)
    return path


def _rotate_backups(keep=BACKUP_KEEP):
    """只轮转 dream_*.json，保留最近 keep 份；不碰其他备份文件。"""
    bdir = _backup_dir()
    try:
        names = sorted(n for n in os.listdir(bdir)
                       if n.startswith(BACKUP_PREFIX) and n.endswith(".json"))
    except Exception:
        return
    for name in names[:-keep] if keep > 0 else names:
        try:
            os.remove(os.path.join(bdir, name))
        except Exception as e:
            print("[dream] 旧快照删除失败（忽略）: %s" % e)


def _load_state():
    """只读 dream_state（不触发 statestore 默认落库；库不存在直接 {}）。"""
    path = os.path.join(_home(), "state.db")
    if not os.path.exists(path):
        return {}
    conn = None
    try:
        conn = sqlite3.connect(path)
        row = conn.execute(
            "SELECT value_json FROM state_kv WHERE domain=?", (STATE_DOMAIN,)).fetchone()
        if not row:
            return {}
        d = json.loads(row[0])
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}
    finally:
        if conn is not None:
            conn.close()


def load_state():
    """读当前梦境状态（无则 {}）。"""
    return _load_state()


def cue_line(now=None, max_age_sec=_CUE_FRESH_SEC, budget=50):
    """次日提示注入行：最近一次梦境巩固足够新鲜且产出 cues → 「记忆提示：…」（≤budget 字）。"""
    now = now if now is not None else time.time()
    state = _load_state()
    if not state:
        return ""
    run_at = _num(state.get("run_at"))
    if not run_at or now - run_at > max_age_sec or run_at - now > 3600:
        return ""
    texts = []
    for c in state.get("cues") or []:
        if isinstance(c, dict):
            t = str(c.get("text") or "").strip()
        elif isinstance(c, str):
            t = c.strip()
        else:
            t = ""
        if t:
            texts.append(t)
    if not texts:
        return ""
    return ("记忆提示：" + "；".join(texts[:3]))[:budget]


def _entry_snapshot(e):
    meta = e.get("meta")
    return {
        "id": int(e["id"]),
        "kind": e.get("kind"),
        "content": e.get("content"),
        "meta": _meta_dict(meta),
    }


def consolidate(now=None):
    """睡眠式巩固主流程（NightOps dream 阶段）：过期/补全/冲突/近重合并 → 次日提示 + 审计。"""
    now = float(now) if now is not None else time.time()
    db = _memdb.db()
    entries = db.scan(limit=_SCAN_LIMIT)
    plan = _plan(entries, now)
    changed_ids = sorted(plan["updates"].keys())
    backup_name = ""
    updated = 0

    if changed_ids:
        by_id = {int(e["id"]): e for e in entries}
        snap = [_entry_snapshot(by_id[rid]) for rid in changed_ids if rid in by_id]
        try:
            backup_path = _write_backup(snap, now)
            backup_name = os.path.basename(backup_path)
        except Exception as e:
            print("[dream] 快照备份失败，中止巩固: %s" % e)
            raise RuntimeError("梦境快照备份失败，中止巩固: %s" % e)
        try:
            _rotate_backups()
        except Exception as e:
            print("[dream] 快照轮转失败（忽略）: %s" % e)
        updated = db.update_meta_many(
            [(rid, plan["updates"][rid]) for rid in changed_ids], touch=False)

    report = {
        "ok": True,
        "version": VERSION,
        "scanned": len(entries),
        "active": len(plan["active_after"]),
        "enriched": len(plan["enriched"]),
        "expired": len(plan["expired_ids"]),
        "conflicts": len(plan["conflicts"]),
        "merged": len(plan["merged_losers"]),
        "changed": updated,
        "cues": len(plan["cues"]),
        "backup": backup_name,
        "updated_ids": changed_ids,
    }

    run_day = time.strftime("%Y%m%d", time.localtime(now))
    prev = _load_state()
    history = prev.get("history") if isinstance(prev.get("history"), list) else []
    history = [h for h in history if isinstance(h, dict)][-13:]
    history.append({
        "at": now, "day": run_day, "scanned": report["scanned"],
        "changed": updated, "expired": report["expired"],
        "conflicts": report["conflicts"], "merged": report["merged"],
        "cues": report["cues"],
    })
    state = {
        "version": VERSION,
        "run_at": now,
        "run_day": run_day,
        "report": {k: report[k] for k in (
            "scanned", "active", "enriched", "expired", "conflicts",
            "merged", "changed", "cues", "backup")},
        "cues": plan["cues"],
        "history": history[-14:],
    }
    state_saved = True
    try:
        statestore.put_json(STATE_DOMAIN, state)
    except Exception as e:
        state_saved = False
        print("[dream] 状态写入失败（忽略）: %s" % e)
    report["state_saved"] = state_saved

    try:
        from pyext import dspace
        dspace.append("dream", {
            "at": now, "scanned": report["scanned"], "changed": updated,
            "expired": report["expired"], "conflicts": report["conflicts"],
            "merged": report["merged"], "cues": report["cues"],
            "backup": backup_name, "changed_ids": changed_ids[:100],
        }, ts=int(now * 1000))
    except Exception as e:
        print("[dream] 审计留痕失败（忽略）: %s" % e)

    print("[dream] 梦境巩固完成：扫描 %d → 更新 %d（过期 %d / 冲突 %d / 合并 %d），提示 %d 条"
          % (report["scanned"], updated, report["expired"], report["conflicts"],
             report["merged"], report["cues"]))
    return report


def restore_latest_dream(now=None):
    """恢复最近一份梦前快照（整份 meta 还原，不删新条目；返回恢复条数）。"""
    bdir = _backup_dir()
    try:
        names = sorted(n for n in os.listdir(bdir)
                       if n.startswith(BACKUP_PREFIX) and n.endswith(".json"))
    except Exception:
        names = []
    if not names:
        return {"ok": False, "error": "无梦境快照", "restored": 0}
    path = os.path.join(bdir, names[-1])
    try:
        with open(path, encoding="utf-8") as f:
            payload = json.load(f)
    except Exception as e:
        return {"ok": False, "error": "快照读取失败：%s" % e, "restored": 0}
    snap_entries = payload.get("entries") if isinstance(payload, dict) else []
    db = _memdb.db()
    current = {int(e["id"]): e for e in db.scan(limit=_SCAN_LIMIT)}
    updates = []
    for old in snap_entries or []:
        if not isinstance(old, dict) or old.get("id") is None:
            continue
        rid = int(old["id"])
        cur = current.get(rid)
        if not cur or (cur.get("content") or "") != (old.get("content") or ""):
            continue
        updates.append((rid, _meta_dict(old.get("meta"))))
    restored = db.update_meta_many(updates, touch=False, replace=True) if updates else 0
    print("[dream] 快照恢复：%s → %d 条" % (names[-1], restored))
    return {"ok": True, "restored": restored, "backup": names[-1]}


def main():
    """internal:dream 手动入口（runner.run_internal 调用；NightOps 阶段直调 consolidate）。"""
    r = consolidate()
    print("[dream] %s" % json.dumps(
        {k: r.get(k) for k in ("scanned", "active", "enriched", "expired",
                               "conflicts", "merged", "changed", "cues", "backup")},
        ensure_ascii=False))
    return r
