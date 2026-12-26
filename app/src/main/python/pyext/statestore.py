"""pyext/statestore.py —— 跨进程共享状态库（$HOME/state.db）。

调用方向：Python 内部模块（goals/proactive/companion/lab 等）→ 本模块 → SQLite；
主进程 Kotlin 侧镜像 data/StateStore.kt（同一 state_kv / state_migrations schema）。
旧 JSON 文件只在某 domain 首次读取时导入一次，之后不再读写旧文件。
"""
import copy
import json
import os
import sqlite3
import time

DB_NAME = "state.db"
_DEFAULT_UNSET = object()


def _db_path():
    return os.path.join(os.environ.get("HOME") or ".", DB_NAME)


def _connect():
    path = _db_path()
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    conn = sqlite3.connect(path, timeout=5.0, isolation_level=None)
    conn.execute("PRAGMA busy_timeout=5000")
    conn.execute(
        "CREATE TABLE IF NOT EXISTS state_kv ("
        "domain TEXT PRIMARY KEY NOT NULL,"
        "value_json TEXT NOT NULL,"
        "updated_at INTEGER NOT NULL)"
    )
    conn.execute(
        "CREATE TABLE IF NOT EXISTS state_migrations ("
        "domain TEXT PRIMARY KEY NOT NULL,"
        "source_path TEXT NOT NULL,"
        "imported_at INTEGER NOT NULL)"
    )
    return conn


def _legacy_value(legacy_path, default):
    if not legacy_path or not os.path.isfile(legacy_path):
        return copy.deepcopy(default)
    try:
        with open(legacy_path, encoding="utf-8") as f:
            parsed = json.load(f)
    except Exception:
        return copy.deepcopy(default)
    if isinstance(default, list) and not isinstance(parsed, list):
        return copy.deepcopy(default)
    if isinstance(default, dict) and not isinstance(parsed, dict):
        return copy.deepcopy(default)
    return parsed


def _select(conn, domain):
    row = conn.execute(
        "SELECT value_json FROM state_kv WHERE domain=?", (domain,)
    ).fetchone()
    return row[0] if row else None


def _parse(text, default):
    try:
        return json.loads(text)
    except Exception:
        return copy.deepcopy(default)


def _import_locked(conn, domain, legacy_path, default):
    initial = _legacy_value(legacy_path, default)
    now = int(time.time() * 1000)
    conn.execute(
        "INSERT OR IGNORE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
        (domain, json.dumps(initial, ensure_ascii=False), now),
    )
    if legacy_path and os.path.isfile(legacy_path):
        conn.execute(
            "INSERT OR IGNORE INTO state_migrations(domain, source_path, imported_at)"
            " VALUES(?,?,?)",
            (domain, os.path.abspath(legacy_path), now),
        )
    return _select(conn, domain) or json.dumps(initial, ensure_ascii=False)


def get_json(domain, legacy_path=None, default=_DEFAULT_UNSET):
    """读 domain JSON；不存在时从旧 JSON 文件幂等导入一次并落库。"""
    default = [] if default is _DEFAULT_UNSET else default
    conn = _connect()
    try:
        text = _select(conn, domain)
        if text is not None:
            return _parse(text, default)
        conn.execute("BEGIN IMMEDIATE")
        try:
            text = _select(conn, domain)
            if text is None:
                text = _import_locked(conn, domain, legacy_path, default)
            conn.execute("COMMIT")
        except Exception:
            conn.execute("ROLLBACK")
            raise
        return _parse(text, default)
    finally:
        conn.close()


def put_json(domain, value):
    """覆盖写 domain JSON（单写入口）。"""
    conn = _connect()
    try:
        conn.execute(
            "INSERT OR REPLACE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
            (domain, json.dumps(value, ensure_ascii=False), int(time.time() * 1000)),
        )
    finally:
        conn.close()


def mutate_json(domain, fn, legacy_path=None, default=_DEFAULT_UNSET):
    """事务内读-改-写：fn(current) 返回新值（返回 None 表示中止且不写入）。"""
    default = [] if default is _DEFAULT_UNSET else default
    conn = _connect()
    try:
        conn.execute("BEGIN IMMEDIATE")
        try:
            text = _select(conn, domain)
            if text is None:
                text = _import_locked(conn, domain, legacy_path, default)
            current = _parse(text, default)
            updated = fn(current)
            if updated is None:
                conn.execute("ROLLBACK")
                return current
            conn.execute(
                "INSERT OR REPLACE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
                (domain, json.dumps(updated, ensure_ascii=False), int(time.time() * 1000)),
            )
            conn.execute("COMMIT")
            return updated
        except Exception:
            conn.execute("ROLLBACK")
            raise
    finally:
        conn.close()


def has_migration(domain):
    conn = _connect()
    try:
        return conn.execute(
            "SELECT 1 FROM state_migrations WHERE domain=? LIMIT 1", (domain,)
        ).fetchone() is not None
    finally:
        conn.close()
