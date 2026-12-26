# dspace.py —— 数据空间（DataSpace）：跨脚本共享的时序数据沉淀与查询（Phase 1 数据中枢）。
# 一行 = 一个时刻的 JSON dict 快照（如 {"kg": 72.5}），按 space 分组、ts 排序。
# 存储：$HOME/dataspace.db（SQLite 单文件，标准库 sqlite3，零新依赖）；
# 主进程面板数据源（type=dataspace）经 android.database.sqlite 只读查询同一文件——
# 故不用 WAL（只读连接在 WAL 下要建 -shm 可能失败），靠默认回滚日志 + busy_timeout 共存。
#
# 用法：
#   from pyext import dspace
#   dspace.append("weight", {"kg": 72.5})                    # 记一条（自动打时间戳）
#   dspace.query("weight", since="-7d")                      # 最近 7 天，旧→新
#   dspace.stats("weight", "kg", since="-30d")               # {"count","sum","avg","min","max"}
#   dspace.daily("weight", "kg", days=30)                    # 按天聚合（本地时区）
#   dspace.spaces()                                          # 全部空间一览
#   dspace.delete("weight", before="-90d")                   # 清旧数据（before 缺省删整库）
import json
import os
import re
import sqlite3
import time

_REL_RE = re.compile(r"^-(\d+)([smhdw])$")
_UNIT_SEC = {"s": 1, "m": 60, "h": 3600, "d": 86400, "w": 604800}
_LIMIT_MAX = 5000


def _db():
    """打开库（每次新建连接：解释器常驻多线程共用，连接不跨线程；busy_timeout 防写竞争）。"""
    path = os.path.join(os.environ.get("HOME", "."), "dataspace.db")
    conn = sqlite3.connect(path, timeout=3.0)
    conn.execute(
        "CREATE TABLE IF NOT EXISTS entries ("
        "id INTEGER PRIMARY KEY AUTOINCREMENT, "
        "space TEXT NOT NULL, "
        "ts INTEGER NOT NULL, "
        "data TEXT NOT NULL)"
    )
    conn.execute("CREATE INDEX IF NOT EXISTS idx_entries_space_ts ON entries(space, ts)")
    return conn


def _ts_ms(v):
    """时间参数归一：None→None；数字=epoch 毫秒；"-7d/-12h/..."字符串=相对当前往前。非法抛 ValueError。"""
    if v is None:
        return None
    if isinstance(v, (int, float)):
        return int(v)
    s = str(v).strip()
    m = _REL_RE.match(s)
    if not m:
        raise ValueError("时间参数须为 epoch 毫秒或负数相对串(如 -7d)，收到: %s" % s)
    return int(time.time() * 1000 - int(m.group(1)) * _UNIT_SEC[m.group(2)] * 1000)


def append(space, data, ts=None):
    """记一条数据。data 必须是 dict（字段供过滤/投影/统计）；ts 缺省当前毫秒。返回行 id。"""
    if not isinstance(space, str) or not space.strip():
        raise ValueError("space 不能为空")
    if not isinstance(data, dict):
        raise ValueError("data 必须是 dict 字典，收到: %s" % type(data).__name__)
    ts_ms = int(ts) if ts is not None else int(time.time() * 1000)
    conn = _db()
    try:
        cur = conn.execute(
            "INSERT INTO entries(space, ts, data) VALUES(?,?,?)",
            (space.strip(), ts_ms, json.dumps(data, ensure_ascii=False)),
        )
        conn.commit()
        return cur.lastrowid
    finally:
        conn.close()


def query(space, since=None, until=None, where=None, fields=None, limit=500, order="asc"):
    """查原始行，返回 [{"ts": 毫秒, **data 字段}, ...]。
    since/until 同 append 的时间归一（epoch 毫秒或 -N 单位串）；where={字段: 值} 等值过滤（内存过滤）；
    fields=[...] 只保留指定字段；limit 上限 5000；order="asc"(旧→新)|"desc"。"""
    if order not in ("asc", "desc"):
        raise ValueError('order 只能是 "asc" 或 "desc"')
    since_ms, until_ms = _ts_ms(since), _ts_ms(until)
    n = max(1, min(int(limit), _LIMIT_MAX))
    conn = _db()
    try:
        sql = "SELECT ts, data FROM entries WHERE space = ?"
        args = [space.strip() if isinstance(space, str) else space]
        if since_ms is not None:
            sql += " AND ts >= ?"
            args.append(since_ms)
        if until_ms is not None:
            sql += " AND ts <= ?"
            args.append(until_ms)
        sql += " ORDER BY ts " + ("ASC" if order == "asc" else "DESC") + " LIMIT ?"
        args.append(n)
        out = []
        for ts, data_json in conn.execute(sql, args):
            try:
                row = json.loads(data_json)
            except Exception:
                continue
            if not isinstance(row, dict):
                continue
            if where and any(row.get(k) != v for k, v in dict(where).items()):
                continue
            if fields:
                row = {k: v for k, v in row.items() if k in set(fields)}
            out.append(dict(row, ts=ts))
        return out
    finally:
        conn.close()


def _agg(values):
    """一组数值 → {count,sum,avg,min,max}（空组 count=0 其余 None）。"""
    if not values:
        return {"count": 0, "sum": None, "avg": None, "min": None, "max": None}
    return {"count": len(values), "sum": sum(values), "avg": sum(values) / len(values),
            "min": min(values), "max": max(values)}


def _numeric(rows, field):
    """抽出可统计的数值（field 缺失/非数值的行跳过）。"""
    return [r[field] for r in rows
            if isinstance(r.get(field), (int, float)) and not isinstance(r.get(field), bool)]


def stats(space, field, since=None):
    """字段统计：{"count","sum","avg","min","max"}（count=有效数值行数，非数值行忽略）。"""
    rows = query(space, since=since, limit=_LIMIT_MAX)
    return _agg(_numeric(rows, field))


def daily(space, field, days=30):
    """按天聚合（本地时区，最近 N 天含今天，无数据的天不产出），旧→新：
    [{"day": "2026-09-01", "count", "sum", "avg", "min", "max"}, ...]"""
    now = time.localtime()
    start = time.mktime((now.tm_year, now.tm_mon, now.tm_mday, 0, 0, 0, 0, 0, -1)) - (int(days) - 1) * 86400
    rows = query(space, since=int(start * 1000), limit=_LIMIT_MAX)
    buckets = {}
    for r in rows:
        day = time.strftime("%Y-%m-%d", time.localtime(r["ts"] / 1000.0))
        buckets.setdefault(day, []).append(r)
    out = []
    for day in sorted(buckets):
        agg = _agg(_numeric(buckets[day], field))
        out.append(dict(agg, day=day))
    return out


def spaces():
    """全部空间一览：[{"space", "count", "last_ts"}, ...]（按行数降序）。"""
    conn = _db()
    try:
        return [
            {"space": s, "count": c, "last_ts": last}
            for s, c, last in conn.execute(
                "SELECT space, COUNT(*), MAX(ts) FROM entries GROUP BY space ORDER BY COUNT(*) DESC"
            )
        ]
    finally:
        conn.close()


def delete(space, before=None):
    """删数据：before 缺省=删整个空间；before="-90d"/epoch 毫秒=只删该时刻前的旧行。返回删除行数。"""
    before_ms = _ts_ms(before)
    conn = _db()
    try:
        if before_ms is None:
            cur = conn.execute("DELETE FROM entries WHERE space = ?", (space.strip() if isinstance(space, str) else space,))
        else:
            cur = conn.execute("DELETE FROM entries WHERE space = ? AND ts < ?", (space.strip() if isinstance(space, str) else space, before_ms))
        conn.commit()
        return cur.rowcount
    finally:
        conn.close()
