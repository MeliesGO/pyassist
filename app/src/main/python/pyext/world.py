# pyext/world.py —— 世界模型 Entity 层（E1，docs/Entity层调研报告 2026-10-06）。
# 调用方向：internal:nightops "world" 阶段（:py 进程夜批）+ 宿主测试直调；无 Kotlin 方向调用。
#
# 数据源与存储：
#   读 files/dataspace.db 的 notify/timeline 空间（Kotlin 感知面持续写入，游标制增量）
#   写 files/world.db 四表：
#     entities         实体（entity_id="<type>:<规范名>" 主键，幂等 upsert）
#     entity_state     状态键值（msg_count/dur_s/last_seen/last_text…，PyBus expireAt 同款先例）
#     entity_mentions  提及（指回 dspace 行，Provenance 天然成立；30 天滚动裁剪）
#     meta             游标（notify_last_ts / timeline_last_ts）
#
# 实体类型 V1（按真机 7~14 天数据实证取舍——调研报告 §二）：
#   conversation 微信会话（通知 title=联系人/群备注名；V1 不猜人/群，E3 再判别）
#   org          短信发件方组织（纯数字营销号/ROM 噪声过滤）
#   app          timeline pkg（dur_s 使用时长累计）
#   place        timeline 位置网格聚类（~110m cell，名字人工锚定）
# 明确不做（数据里零信号）：Project/Document/Website/Account——等数据长出来再建。
#
# 幂等与重建：实体 upsert 幂等；增量靠游标 +1（同毫秒尾部行可能被跳过，与 mind.py 同款取舍）；
# full=True 清库重建（world 本来就从事件账可推导——reconstructable 纪律）。零 LLM。

import json
import os
import sqlite3
import time

WORLD_DB = "world.db"
SPACE_DB = "dataspace.db"
PRUNE_DAYS = 30
_WECHAT = "com.tencent.mm"
_SMS = "com.android.mms"
_BATCH_LIMIT = 5000          # 单批上限（纯规则零 LLM，一晚即可追平数日积压；超出隔夜续跑）


def _p(home, name):
    return os.path.join(home, name)


def _world(home):
    """打开/初始化 world.db（四表 schema 幂等）。"""
    db = sqlite3.connect(_p(home, WORLD_DB), timeout=5)
    db.executescript("""
CREATE TABLE IF NOT EXISTS entities(
  entity_id TEXT PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL,
  aliases TEXT NOT NULL DEFAULT '[]', first_seen INTEGER NOT NULL,
  last_seen INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'active');
CREATE TABLE IF NOT EXISTS entity_state(
  entity_id TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL,
  ts INTEGER NOT NULL, expire_at INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(entity_id, key));
CREATE TABLE IF NOT EXISTS entity_mentions(
  entity_id TEXT NOT NULL, space TEXT NOT NULL, ts INTEGER NOT NULL,
  brief TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_mentions_entity ON entity_mentions(entity_id, ts);
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
""")
    return db


def _space_rows(home, space, since):
    """读 dspace 一个空间的增量行（复用 pyext.dspace.query 单点；积压超批隔夜续跑）。"""
    try:
        from pyext import dspace
        return dspace.query(space, since=since, limit=_BATCH_LIMIT, order="asc")
    except Exception:
        return []


def _upsert_entity(db, entity_id, etype, name, ts):
    row = db.execute("SELECT last_seen FROM entities WHERE entity_id=?", (entity_id,)).fetchone()
    if row is None:
        db.execute(
            "INSERT INTO entities(entity_id,type,name,first_seen,last_seen) VALUES(?,?,?,?,?)",
            (entity_id, etype, name, ts, ts))
    else:
        db.execute("UPDATE entities SET last_seen=MAX(last_seen,?) WHERE entity_id=?", (ts, entity_id))


def _bump(db, entity_id, key, delta, ts):
    """数值状态累加（msg_count/dur_s…）；游标保证每行只处理一次，故 += 无重复计数。"""
    row = db.execute("SELECT value FROM entity_state WHERE entity_id=? AND key=?",
                     (entity_id, key)).fetchone()
    cur = int(row[0]) if row else 0
    db.execute(
        "INSERT INTO entity_state(entity_id,key,value,ts) VALUES(?,?,?,?) "
        "ON CONFLICT(entity_id,key) DO UPDATE SET value=excluded.value, ts=excluded.ts",
        (entity_id, key, str(cur + delta), ts))


def _set_state(db, entity_id, key, value, ts):
    db.execute(
        "INSERT INTO entity_state(entity_id,key,value,ts) VALUES(?,?,?,?) "
        "ON CONFLICT(entity_id,key) DO UPDATE SET value=excluded.value, ts=excluded.ts",
        (entity_id, key, str(value)[:120], ts))


def _mention(db, entity_id, space, ts, brief):
    db.execute("INSERT INTO entity_mentions(entity_id,space,ts,brief) VALUES(?,?,?,?)",
               (entity_id, space, ts, str(brief)[:80]))


import re as _re

_SENDER_RE = _re.compile(r"^([^:：\s]{1,20})\s*[:：]\s*(.*)", _re.S)   # 冒号前空格容忍（"洋葱鹿 : 内容"形态）


def _split_wechat(text, title):
    """微信通知文本 → (kind, sender, body)。
    实证（真机 12 会话）：群消息带 "[N条]发言人: 内容" 前缀且 发言人≠会话名；
    单聊合并态 "[N条]联系人: …" 的前缀恰为会话名本身、未合并态无前缀。
    返回 kind: "group"（发言人≠会话名，sender 可信）| "chat" | "unknown"。"""
    t2 = _re.sub(r"^\[\d+条\]", "", text).strip()
    m = _SENDER_RE.match(t2)
    sender = m.group(1).strip() if m else ""
    body = m.group(2).strip() if m else t2
    if sender and sender != title:
        return "group", sender, body
    if sender:
        return "chat", "", body
    return "unknown", "", t2


def _extract_notify(db, rows):
    """notify 行 → conversation（微信，群判别+Person 抽取+提问信号）+ org（短信发件方，噪声过滤）。"""
    n = 0
    for row in rows:
        ts = int(row.get("ts") or 0)
        try:
            d = dict(row)
        except Exception:
            continue
        pkg = d.get("package") or d.get("pkg") or ""
        title = (d.get("title") or "").strip()
        text = (d.get("text") or "").strip()
        if pkg == _WECHAT and title:
            kind, sender, body = _split_wechat(text, title)
            eid = "conversation:%s" % title
            _upsert_entity(db, eid, "conversation", title, ts)
            _bump(db, eid, "msg_count", 1, ts)
            _set_state(db, eid, "last_text", body or text, ts)
            if kind == "group":
                _set_state(db, eid, "kind", "group", ts)
                _set_state(db, eid, "last_sender", sender, ts)
                # 群发言人 → Person 实体（跨会话归并靠同名；别名锚定走 world_rename）
                pid = "person:%s" % sender
                _upsert_entity(db, pid, "person", sender, ts)
                _bump(db, pid, "msg_count", 1, ts)
                _mention(db, pid, "notify", ts, "在 %s 发言" % title[:20])
            if body and body[-1] in "？?":
                _set_state(db, eid, "last_question", (("%s: " % sender) if (kind == "group" and sender) else "") + body[:60], ts)
            _mention(db, eid, "notify", ts, text)
            n += 1
        elif pkg == _SMS and title:
            # 噪声过滤：纯数字营销号（含 "..." 截断形态）、ROM 自身通知；具名组织（联通/京东/阿里云…）保留
            if title.rstrip(".…").isdigit() or "正在运行" in title:
                continue
            eid = "org:%s" % title
            _upsert_entity(db, eid, "org", title, ts)
            _bump(db, eid, "msg_count", 1, ts)
            _mention(db, eid, "notify", ts, text)
            n += 1
    return n


def _extract_timeline(db, rows):
    """timeline 行 → app（dur_s 累计）+ place（网格 ~110m）。"""
    n = 0
    for row in rows:
        ts = int(row.get("ts") or 0)
        try:
            d = dict(row)
        except Exception:
            continue
        typ = d.get("type")
        if typ == "app":
            pkg = (d.get("pkg") or "").strip()
            if not pkg:
                continue
            eid = "app:%s" % pkg
            _upsert_entity(db, eid, "app", pkg, ts)
            _bump(db, eid, "dur_s", int(d.get("dur_s") or 0), ts)
            _bump(db, eid, "open_count", 1, ts)
            _mention(db, eid, "timeline", ts, "%ss" % (d.get("dur_s") or 0))
            n += 1
        elif typ == "loc":
            try:
                lat, lng = float(d.get("lat")) / 1e6, float(d.get("lng")) / 1e6
            except (TypeError, ValueError):
                continue
            cell = "%s,%s" % (round(lat, 3), round(lng, 3))   # ~110m 网格
            eid = "place:%s" % cell
            _upsert_entity(db, eid, "place", cell, ts)
            _bump(db, eid, "visits", 1, ts)
            _set_state(db, eid, "last_coord", "%s,%s" % (lat, lng), ts)
            _mention(db, eid, "timeline", ts, cell)
            n += 1
    return n


def rename(entity_id, new_name, home=None):
    """重命名实体（人工锚定）：name 换新、旧名进 aliases（身份 entity_id 不变，mentions/状态全保留）。
    用途：把地点网格标成「家/公司」、给会话改可读备注名。new_name 空或与原名相同则忽略。"""
    new_name = (new_name or "").strip()
    if not new_name:
        return {"ok": False, "error": "new_name 为空"}
    home = home or os.environ.get("HOME", ".")
    db = _world(home)
    try:
        row = db.execute("SELECT name, aliases FROM entities WHERE entity_id=?", (entity_id,)).fetchone()
        if row is None:
            return {"ok": False, "error": "实体不存在: %s" % entity_id}
        old, aliases = row[0], json.loads(row[1] or "[]")
        if new_name == old:
            return {"ok": True, "entity_id": entity_id, "name": old}
        for a in (old, new_name):
            if a in aliases:
                aliases.remove(a)
        if old:
            aliases.insert(0, old)
        db.execute("UPDATE entities SET name=?, aliases=? WHERE entity_id=?",
                   (new_name, json.dumps(aliases, ensure_ascii=False), entity_id))
        db.commit()
        return {"ok": True, "entity_id": entity_id, "name": new_name, "aliases": aliases}
    finally:
        db.close()


def backfill(home=None, full=False):
    """夜批入口：游标制增量抽取（full=True 清库重建）。返回统计 dict（nightops 留痕用）。"""
    home = home or os.environ.get("HOME", ".")
    t0 = time.time()
    if full:
        try:
            os.remove(_p(home, WORLD_DB))
        except OSError:
            pass
    db = _world(home)
    try:
        meta = dict(db.execute("SELECT key,value FROM meta"))
        out = {"ok": True}
        for space, extractor in (("notify", _extract_notify), ("timeline", _extract_timeline)):
            cursor = int(meta.get("%s_last_ts" % space) or 0)
            rows = _space_rows(home, space, cursor + 1)
            if not rows:
                out[space] = {"new": 0}
                continue
            n = extractor(db, rows)
            max_ts = max(int(r.get("ts") or 0) for r in rows)
            db.execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                       ("%s_last_ts" % space, str(max_ts)))
            out[space] = {"new": n, "rows": len(rows)}
        # 提及滚动裁剪（实体/状态永存，提及只留 30 天）
        cutoff = int(time.time() * 1000) - PRUNE_DAYS * 86400_000
        db.execute("DELETE FROM entity_mentions WHERE ts < ?", (cutoff,))
        db.commit()
        out["sec"] = round(time.time() - t0, 1)
        out.update(stats(home))
        return out
    finally:
        db.close()


def _top(db, etype, key, n):
    """某类型实体按数值状态键降序 Top N（(entity_id, name, value)）。name 取实体名（锚定名优先）。"""
    return [(r[0], r[1], int(r[2])) for r in db.execute(
        "SELECT e.entity_id, e.name, s.value FROM entities e "
        "JOIN entity_state s ON s.entity_id=e.entity_id AND s.key=? "
        "WHERE e.type=? ORDER BY CAST(s.value AS INTEGER) DESC LIMIT ?", (key, etype, n))]


def world_state(home=None):
    """世界状态一次聚合（agent 工具 world_state 的底座）：实体 Top（最近来往会话/App 时长/
    常去地点/组织）+ 心智关注与开环（mind_now）+ 电量。零参数零 LLM，一次调用替代翻历史。"""
    home = home or os.environ.get("HOME", ".")
    out = {"ok": True}
    if os.path.exists(_p(home, WORLD_DB)):
        db = sqlite3.connect(_p(home, WORLD_DB), timeout=5)
        try:
            chats = []
            for eid, name, cnt in _top(db, "conversation", "msg_count", 6):
                st = {k: v for k, v in db.execute(
                    "SELECT key,value FROM entity_state WHERE entity_id=?", (eid,))}
                chats.append({"name": name, "msg_count": cnt,
                              "kind": st.get("kind") or "",
                              "last_sender": (st.get("last_sender") or "")[:12],
                              "last_question": (st.get("last_question") or "")[:40]})
            out["recent_chats"] = chats
            out["people"] = [{"name": n, "msg_count": c} for _e, n, c in _top(db, "person", "msg_count", 5)]
            out["apps_top"] = [{"name": n, "minutes": int(v) // 60} for _e, n, v in _top(db, "app", "dur_s", 5)]
            out["places"] = [{"name": n, "visits": v} for _e, n, v in _top(db, "place", "visits", 5)]
            out["orgs"] = [n for _e, n, _v in _top(db, "org", "msg_count", 5)]
        finally:
            db.close()
    try:
        from pyext import statestore
        mn = statestore.get_json("mind_now", _p(home, "mind_now.json"), {})
        if isinstance(mn, dict):
            out["attention"] = (mn.get("attention") or [])[:5]
            out["open_loops"] = mn.get("open_loops") or []
            out["now"] = (mn.get("now") or "")[:40]
    except Exception:
        pass
    try:
        from pyassist import battery as _py_battery
        out["battery"] = _py_battery.battery()
    except Exception:
        pass   # 宿主测试/无桥上下文：电量缺省
    return out


def stats(home=None):
    """只读体检：各类型实体数 + Top 会话（world_state 工具/反思用）。"""
    home = home or os.environ.get("HOME", ".")
    if not os.path.exists(_p(home, WORLD_DB)):
        return {"ok": True, "empty": True}
    db = sqlite3.connect(_p(home, WORLD_DB), timeout=5)
    try:
        by_type = dict(db.execute("SELECT type, COUNT(*) FROM entities GROUP BY type"))
        top = [{"entity_id": r[0], "name": r[1], "msg_count": int(r[2])}
               for r in db.execute(
                   "SELECT e.entity_id, e.name, s.value FROM entities e "
                   "JOIN entity_state s ON s.entity_id=e.entity_id AND s.key='msg_count' "
                   "WHERE e.type='conversation' ORDER BY CAST(s.value AS INTEGER) DESC LIMIT 8")]
        mentions = db.execute("SELECT COUNT(*) FROM entity_mentions").fetchone()[0]
        return {"ok": True, "by_type": by_type, "top_conversations": top, "mentions": mentions}
    finally:
        db.close()
