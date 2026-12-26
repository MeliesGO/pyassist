# pyext/memdb.py —— Agent 持久化向量记忆库（纯标准库：sqlite3 + 哈希嵌入，零第三方依赖）。
# 调用方向：Python 内部模块（agent.py 工具/主循环、assistant.py 召回调用），不跨进程。
# 存储：$HOME/agent_memory.db（:py 进程 HOME = App filesDir，随 App 持久化、随卸载清除）。
# 检索：字符 n-gram 哈希嵌入（256 维、确定性、离线可用）+ 关键词重合加权，余弦相似度暴力扫描。
# 性能（兜底升级）：向量与打分辅字段驻进程级内存缓存（_VecCache，按库路径共享，首次召回全量
#      装载、remember/forget 增量维护），SQLite 只做持久化与 top-k 正文回取；打分循环用
#      map(mul) 纯 Python 最快形态，万条级单次召回 <300ms（旧逐行 BLOB 解码千条级即破百毫秒）。
import hashlib
import json
import math
import os
import re
import sqlite3
import threading
import time
from array import array
from operator import mul

from .brutevec import BruteVecIndex

_DIM = 256
# 相关性阈值：哈希嵌入对无关中文短文本的余弦值通常 <0.1，低于此视为不相关（召回宁缺毋滥）
_MIN_SCORE = 0.12
# keyword 批删单次上限（P0 止血）：LIKE 无界批删曾可一次清空真相源（无备份不可恢复），
# 超上限拒删并回报命中数，逼调用方收窄关键词或按 id 分批。
_MAX_FORGET_BATCH = 20


def _features(text):
    """文本特征提取：CJK 字符二元组（+单字半权）+ ASCII 词元，用于嵌入与关键词重合度。"""
    t = (text or "").lower()
    feats = {}
    cjk = re.findall(r"[\u4e00-\u9fff]", t)
    for ch in cjk:
        feats[ch] = feats.get(ch, 0) + 0.5
    for i in range(len(cjk) - 1):
        g = cjk[i] + cjk[i + 1]
        feats[g] = feats.get(g, 0) + 1.0
    for w in re.findall(r"[a-z0-9_]+", t):
        feats[w] = feats.get(w, 0) + 1.0
    return feats


def _embed(text):
    """哈希嵌入：特征经 md5 投影到 256 维（±1 符号随机投影），TF 加权后 L2 归一化。
    确定性（无模型文件、离线可用、跨次启动一致）；对中文短文本词汇语义区分度足够。"""
    feats = _features(text)
    vec = [0.0] * _DIM
    for f, w in feats.items():
        h = int.from_bytes(hashlib.md5(f.encode("utf-8")).digest()[:8], "little")
        vec[h % _DIM] += (1.0 if (h >> 62) & 1 else -1.0) * w
    norm = math.sqrt(sum(v * v for v in vec)) or 1.0
    return array("f", [v / norm for v in vec])


# 生命周期失效状态（Dream 只改 meta 不删行；召回跳过这些状态）
_INACTIVE_STATUSES = ("expired", "superseded")


def _meta_state(meta_json):
    """meta 热路径预解析：返回 (反馈权重, 是否有效)。
    - completed：成功 +0.05 / 失败 -0.05（任务成败）
    - user_adj：赞踩调权（飞轮 P0，feedback.py 写入；累积 clamp [-0.4,+0.4]）
    - status：expired/superseded → 无效（Dream 睡眠式记忆巩固写入，scan/管理面仍可见可恢复）
    缺键或坏 JSON → (0.0, True)。"""
    try:
        d = json.loads(meta_json) if meta_json else {}
    except Exception:
        return 0.0, True
    if not isinstance(d, dict):
        return 0.0, True
    adj = 0.0
    c = d.get("completed")
    if c is True:
        adj += 0.05
    elif c is False:
        adj -= 0.05
    try:
        u = float(d.get("user_adj") or 0)
        adj += max(-0.4, min(0.4, u))
    except Exception:
        pass
    status = str(d.get("status") or "active").strip().lower()
    return adj, status not in _INACTIVE_STATUSES


def _meta_adj(meta_json):
    """meta 反馈权重（兼容旧调用/测试）：见 _meta_state。"""
    return _meta_state(meta_json)[0]


class _VecCache:
    """进程级向量缓存（按库路径共享，同库多 MemoryDB 实例不各存一份）：
    index = 暴力向量索引（ANN 缝，见 pyext/brutevec.py）；info[id] = (kind, 关键词集合,
    反馈权重, 生命周期有效标记)。打分/过滤只需这四样，content/meta 正文召回出 top-k 后才回
    SQLite 取。data_version = 装载时的 PRAGMA data_version（跨进程新鲜度指纹，见 _ensure_loaded）。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.index = BruteVecIndex()
        self.info = {}
        self.loaded = False
        self.data_version = None


_VEC_CACHES = {}
_VEC_CACHES_LOCK = threading.Lock()


def _vec_cache(path):
    """按库绝对路径取进程级缓存（不存在则建）。"""
    with _VEC_CACHES_LOCK:
        c = _VEC_CACHES.get(path)
        if c is None:
            c = _VecCache()
            _VEC_CACHES[path] = c
        return c


def invalidate_cache(path):
    """库文件被旁路直改（memdistill 影子库清理等不经 MemoryDB 的删除）后整缓存作废，
    下次召回全量重载；否则旁路删除的条目会作为幽灵留在缓存里可被召回。"""
    with _VEC_CACHES_LOCK:
        _VEC_CACHES.pop(os.path.abspath(path), None)


class MemoryDB:
    """持久化向量记忆库：kind 分类（knowledge=领域知识 / experience=任务经验 / preference=用户偏好）、
    内容去重更新、混合检索（余弦 0.75 + 关键词重合 0.25）、命中计数、按 id/关键词删除。"""

    def __init__(self, path):
        self._lock = threading.Lock()
        self._path = os.path.abspath(path)  # 进程级缓存按库路径共享（规范化防同库两份）
        # :py 进程内单例多线程共用（check_same_thread=False + 全操作串锁）
        self._conn = sqlite3.connect(path, check_same_thread=False)
        with self._lock, self._conn:
            self._conn.execute(
                "CREATE TABLE IF NOT EXISTS memories ("
                "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                "kind TEXT NOT NULL,"
                "content TEXT NOT NULL UNIQUE,"
                "meta TEXT,"
                "vec BLOB NOT NULL,"
                "kws TEXT NOT NULL,"
                "hits INTEGER DEFAULT 0,"
                "created_at REAL, updated_at REAL)")
            self._conn.execute("CREATE INDEX IF NOT EXISTS idx_memories_kind ON memories(kind)")

    def _data_version(self):
        """PRAGMA data_version：本连接「看到」的库版本号——**别的连接**写入才变，
        本连接自己的写不变。跨进程新鲜度指纹（主进程 UI 删除/MCP 写入、memdistill 旁路删除
        全是别的连接——旧实现缓存永不感知 → 幽灵条目召空文，P1-1）。"""
        try:
            return self._conn.execute("PRAGMA data_version").fetchone()[0]
        except Exception:
            return None

    def _ensure_loaded(self, cache):
        """首次召回全量装载向量缓存（调用方须持 cache.lock）；此后由 remember/forget 增量维护。
        跨进程新鲜度：data_version 变了（外部连接写过库）→ 整缓存作废重载，
        否则旁路删除的条目会以幽灵形式留在缓存（召回出空文），外部写入不可见。"""
        if cache.loaded:
            v = self._data_version()
            if v is None or cache.data_version == v:
                return
            cache.index.clear()
            cache.info.clear()
            cache.loaded = False
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, kind, meta, vec, kws FROM memories ORDER BY id").fetchall()
        for rid, k, meta_json, vb, kb in rows:
            v = array("f")
            v.frombytes(vb)
            cache.index.add(rid, v)
            adj, active = _meta_state(meta_json)
            cache.info[rid] = (k, frozenset((kb or "").split()), adj, active)
        cache.loaded = True
        cache.data_version = self._data_version()

    def _cache_write(self, rid, kind, meta_json, vec_bytes, kws):
        """写入后增量维护缓存（仅已装载时；未装载由首次召回全量装载自然覆盖）。"""
        cache = _vec_cache(self._path)
        with cache.lock:
            if cache.loaded:
                v = array("f")
                v.frombytes(vec_bytes)
                cache.index.add(rid, v)
                adj, active = _meta_state(meta_json)
                cache.info[rid] = (kind, frozenset(kws.split()), adj, active)

    def remember(self, kind, content, meta=None):
        """写入/更新一条记忆（内容完全一致则原条更新，防重复沉淀膨胀）。"""
        content = (content or "").strip()[:500]
        if not content:
            return {"ok": False, "error": "内容为空"}
        kind = (kind or "knowledge").strip() or "knowledge"
        vec = _embed(content).tobytes()
        kws = " ".join(_features(content).keys())
        now = time.time()
        meta_json = json.dumps(meta or {}, ensure_ascii=False)
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT id FROM memories WHERE content = ?", (content,)).fetchone()
            if row:
                self._conn.execute(
                    "UPDATE memories SET kind=?, meta=?, vec=?, kws=?, updated_at=? WHERE id=?",
                    (kind, meta_json, vec, kws, now, row[0]))
                rid, updated = row[0], True
            else:
                cur = self._conn.execute(
                    "INSERT INTO memories(kind, content, meta, vec, kws, created_at, updated_at)"
                    " VALUES (?,?,?,?,?,?,?)",
                    (kind, content, meta_json, vec, kws, now, now))
                rid, updated = cur.lastrowid, False
        self._cache_write(rid, kind, meta_json, vec, kws)
        return {"ok": True, "id": rid, "updated": updated}

    def recall(self, query, kind=None, top_k=5, min_score=_MIN_SCORE):
        """语义检索：返回 [{id, kind, score, content, meta, hits, updated_at}]（无关返回空表，
        调用方静默跳过注入）。
        打分公式与旧逐行实现严格一致（余弦 0.75 + 关键词重合 0.25 + completed 反馈 ±0.05），
        差异只在数据来自进程级内存缓存：向量/kind/关键词/反馈权重装载时一次备齐，
        SQLite 不再逐行解码，只在 top-k 出来后回取 content/meta 正文。"""
        feats = _features(query)
        if not feats:
            return []
        qv = tuple(_embed(query))
        qk = set(feats.keys())
        cache = _vec_cache(self._path)
        with cache.lock:
            self._ensure_loaded(cache)
            scored = []
            for rid, v in cache.index.items():
                k, kk, adj, active = cache.info[rid]
                if not active or (kind and k != kind):
                    continue
                cos = sum(map(mul, qv, v))
                overlap = len(qk & kk) / (len(qk | kk) or 1)
                # P2 反馈闭环：任务成败回写进 meta（completed），同相似度下成功经验优先、失败降权
                score = 0.75 * cos + 0.25 * overlap + adj
                if score >= min_score:
                    scored.append((rid, score, k))
            scored.sort(key=lambda x: -x[1])
            top = scored[:max(1, top_k)]
        if not top:
            return []
        ids = [t[0] for t in top]
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, content, meta, hits, COALESCE(updated_at, created_at, 0) FROM memories WHERE id IN (%s)"
                % ",".join("?" * len(ids)), ids).fetchall()
        by_id = {r[0]: (r[1], r[2], r[3], r[4]) for r in rows}
        out = []
        for rid, score, k in top:
            content, meta_json, hits, uat = by_id.get(rid, ("", None, 0, 0))
            try:
                meta = json.loads(meta_json) if meta_json else {}
            except Exception:
                meta = {}
            out.append({"id": rid, "kind": k, "score": round(score, 3),
                        "content": content, "meta": meta, "hits": hits, "updated_at": uat})
        with self._lock, self._conn:
            self._conn.executemany(
                "UPDATE memories SET hits = hits + 1 WHERE id = ?",
                [(t["id"],) for t in out])
        return out

    def forget(self, memory_id=None, keyword=None):
        """删除记忆：memory_id 精确删；否则按关键词模糊删（content 或特征含关键词的条目全删）。
        keyword 是字面匹配（% _ \\ 已转义，不作通配符）；单次命中 >_MAX_FORGET_BATCH 拒删并回报 matched。"""
        with self._lock, self._conn:
            if memory_id is not None:
                cur = self._conn.execute("DELETE FROM memories WHERE id = ?", (int(memory_id),))
                deleted = [int(memory_id)] if cur.rowcount else []
            else:
                kw = (keyword or "").strip()
                if not kw:
                    return {"ok": False, "error": "缺 id 或 keyword"}
                # 字面匹配：转义 LIKE 通配符（防 "%" / "_" 意外全表批删），ESCAPE '\' 配对
                esc = kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                pat = "%" + esc + "%"
                deleted = [r[0] for r in self._conn.execute(
                    "SELECT id FROM memories WHERE content LIKE ? ESCAPE '\\' OR kws LIKE ? ESCAPE '\\'",
                    (pat, pat))]
                if len(deleted) > _MAX_FORGET_BATCH:
                    return {"ok": False,
                            "error": "关键词命中 %d 条，超过单次上限 %d——请用更精确关键词或按 id 分批删"
                                     % (len(deleted), _MAX_FORGET_BATCH),
                            "matched": len(deleted)}
                if deleted:
                    self._conn.execute(
                        "DELETE FROM memories WHERE id IN (%s)"
                        % ",".join("?" * len(deleted)), deleted)
        if deleted:
            cache = _vec_cache(self._path)
            with cache.lock:
                for rid in deleted:
                    cache.index.remove(rid)
                    cache.info.pop(rid, None)
        return {"ok": True, "deleted": len(deleted)}

    def forget_contents(self, contents):
        """按内容精确批量删除（zvec 双删保温的对称键：本库以 content 为唯一键）。
        缓存增量维护（仅已装载时）；返回实际删除条数。"""
        cs = list(dict.fromkeys(c for c in contents if c))
        if not cs:
            return 0
        with self._lock, self._conn:
            deleted = [r[0] for r in self._conn.execute(
                "SELECT id FROM memories WHERE content IN (%s)"
                % ",".join("?" * len(cs)), cs)]
            if deleted:
                self._conn.execute(
                    "DELETE FROM memories WHERE id IN (%s)"
                    % ",".join("?" * len(deleted)), deleted)
        if deleted:
            cache = _vec_cache(self._path)
            with cache.lock:
                for rid in deleted:
                    cache.index.remove(rid)
                    cache.info.pop(rid, None)
        return len(deleted)

    def adjust_feedback(self, memory_id, delta):
        """赞踩调权（飞轮 P0）：meta.user_adj += delta（clamp [-0.4,+0.4]）。
        返回 {"ok","user_adj"} 或 {"ok":False}。反馈写回 feedback.py 调用。"""
        try:
            rid = int(memory_id)
        except Exception:
            return {"ok": False, "error": "id 非法"}
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT meta FROM memories WHERE id = ?", (rid,)).fetchone()
            if not row:
                return {"ok": False, "error": "记忆不存在"}
            try:
                meta = json.loads(row[0]) if row[0] else {}
            except Exception:
                meta = {}
            if not isinstance(meta, dict):
                meta = {}
            try:
                cur = float(meta.get("user_adj") or 0)
            except Exception:
                cur = 0.0
            new = max(-0.4, min(0.4, cur + float(delta)))
            meta["user_adj"] = new
            meta_json = json.dumps(meta, ensure_ascii=False)
            self._conn.execute(
                "UPDATE memories SET meta=?, updated_at=? WHERE id=?",
                (meta_json, time.time(), rid))
        # 缓存热路径调权（仅已装载时）
        cache = _vec_cache(self._path)
        with cache.lock:
            info = cache.info.get(rid)
            if info:
                k, kws = info[0], info[1]
                adj, active = _meta_state(meta_json)
                cache.info[rid] = (k, kws, adj, active)
        return {"ok": True, "user_adj": new}

    def update_meta_many(self, updates, touch=False, replace=False):
        """批量改 meta（单事务全成或全败；Dream 生命周期写入/恢复用）：
        updates = [(id, fields_dict)]；replace=False 合并字段（值为 None 删键），
        replace=True 整份替换旧 meta；touch=False 保留 updated_at（元数据变更不制造热更新）。
        已装载缓存增量刷新有效标记/反馈权重（向量与关键词不变）；返回实际更新条数。"""
        pairs = [(int(rid), fields if isinstance(fields, dict) else {})
                 for rid, fields in (updates or [])]
        if not pairs:
            return 0
        now = time.time()
        updated = []
        with self._lock, self._conn:
            for rid, fields in pairs:
                row = self._conn.execute(
                    "SELECT meta FROM memories WHERE id = ?", (rid,)).fetchone()
                if not row:
                    continue
                try:
                    cur = json.loads(row[0]) if row[0] else {}
                except Exception:
                    cur = {}
                if not isinstance(cur, dict):
                    cur = {}
                if replace:
                    meta = dict(fields)
                else:
                    meta = dict(cur)
                    for k, v in fields.items():
                        if v is None:
                            meta.pop(k, None)
                        else:
                            meta[k] = v
                meta_json = json.dumps(meta, ensure_ascii=False)
                if touch:
                    self._conn.execute(
                        "UPDATE memories SET meta=?, updated_at=? WHERE id=?",
                        (meta_json, now, rid))
                else:
                    self._conn.execute(
                        "UPDATE memories SET meta=? WHERE id=?", (meta_json, rid))
                updated.append((rid, meta_json))
        if updated:
            cache = _vec_cache(self._path)
            with cache.lock:
                if cache.loaded:
                    for rid, meta_json in updated:
                        info = cache.info.get(rid)
                        if not info:
                            continue
                        adj, active = _meta_state(meta_json)
                        cache.info[rid] = (info[0], info[1], adj, active)
        return len(updated)

    def content_by_digest(self, digest):
        """md5(content)[:16]（vdb.remember 缺省 pk 形态）反查内容，无匹配返回 None。
        全表扫一次（双删保温的 pk→内容键推导用，删除非热路径）。"""
        with self._lock:
            rows = self._conn.execute("SELECT content FROM memories").fetchall()
        for (c,) in rows:
            if hashlib.md5(c.encode("utf-8")).hexdigest()[:16] == digest:
                return c
        return None

    def stats(self):
        """规模统计（分类计数 + 总量），管理面板/工具展示用。"""
        with self._lock:
            rows = self._conn.execute(
                "SELECT kind, COUNT(*) FROM memories GROUP BY kind").fetchall()
        by_kind = {k: c for k, c in rows}
        return {"ok": True, "total": sum(by_kind.values()), "by_kind": by_kind}

    def scan(self, kind=None, limit=500):
        """浏览条目（vdb.scan 的 SQLite 通道）：updated_at 降序，kind 可选过滤（含失效条目，
        管理/审计/恢复必须看得见；召回侧由 _meta_state 过滤）。
        返回 [{id, kind, content, meta(dict), hits, updated_at, created_at}]（不做向量检索，纯列表）。"""
        with self._lock:
            sql = ("SELECT id, kind, content, meta, hits, "
                   "COALESCE(updated_at, created_at, 0), COALESCE(created_at, updated_at, 0) "
                   "FROM memories")
            args = []
            if kind:
                sql += " WHERE kind = ?"
                args.append(kind)
            sql += " ORDER BY COALESCE(updated_at, created_at, 0) DESC LIMIT ?"
            args.append(int(limit))
            rows = self._conn.execute(sql, args).fetchall()
        out = []
        for rid, k, content, meta_json, hits, uat, cat in rows:
            try:
                meta = json.loads(meta_json) if meta_json else {}
            except Exception:
                meta = {}
            out.append({"id": rid, "kind": k, "content": content,
                        "meta": meta, "hits": hits, "updated_at": uat,
                        "created_at": cat})
        return out


_DB = None


def _zvec_ok():
    """zvec 引擎是否可用（arm64 + .so 齐备）；桌面/宿主测试环境无桥，自动 False。"""
    try:
        from pyassist import vdb
        return vdb.available()
    except Exception:
        return False


def health():
    """引擎健康快照（向量记忆页/排障用）：真相源规模 + zvec 旁路状态。"""
    home = os.environ.get("HOME", ".")
    db_path = os.path.join(home, "agent_memory.db")
    try:
        s = MemoryDB(db_path).stats()
        total, by_kind = s.get("total", 0), s.get("by_kind", {})
    except Exception as e:
        total, by_kind = -1, {"error": str(e)}
    zv = False
    try:
        from pyassist import vdb
        zv = bool(vdb.available())
    except Exception:
        zv = False
    return {
        "ok": True,
        "engine": "sqlite+brutevec",
        "db_path": db_path,
        "total": total,
        "by_kind": by_kind,
        "zvec_available": zv,
        "zvec_role": "optional",  # 真相源=SQLite，zvec 仅可选旁路（P0 换底）
    }


class ZvecMemoryDB:
    """与 MemoryDB 同接口的 zvec 后端（P1）。固定写 Agent 全局空间（space="agent"）。
    recall = 稠密（余弦距离→相似度 0.7）+ FTS（ngram 归一化 0.3）双路融合，
    反馈权重（completed±0.05）与阈值语义对齐 SQLite 版，调用方无感切换。
    P2 双写保温：remember 同步写旧 SQLite（best-effort），降级时新旧记忆都在。
    P2 回收闸：forget 对称双删（影子库同内容/迁移 id 条目 best-effort 同步删）——
    否则降级回 SQLite 时「已忘记」的记忆复活，且影子库只增不减。"""

    _SPACE = "agent"
    _SHADOW = None  # 双写保温的旧引擎实例（MemoryDB，懒加载）

    @classmethod
    def _sqlite_shadow(cls):
        if cls._SHADOW is None:
            import os
            cls._SHADOW = MemoryDB(os.path.join(os.environ.get("HOME", "."), "agent_memory.db"))
        return cls._SHADOW

    def remember(self, kind, content, meta=None):
        from pyassist import vdb
        r = vdb.remember(content, kind=kind, meta=meta, space=self._SPACE)
        if r.get("rejected_quota"):
            return {"ok": False, "error": "空间配额已满"}
        if not r.get("ok"):
            return {"ok": False, "error": r.get("error") or "写入失败"}
        # 双写保温（同内容 SQLite 去重不膨胀；异常不影响主路径）
        try:
            self._sqlite_shadow().remember(kind, content, meta)
        except Exception:
            pass
        return {"ok": True, "id": r.get("pk"), "updated": True}

    def recall(self, query, kind=None, top_k=5, min_score=_MIN_SCORE):
        from pyassist import vdb
        feats = _features(query)
        if not feats:
            return []
        qv = list(_embed(query))
        fetch = max(top_k * 2, 6)
        dense, fts = {}, {}
        try:
            for r in vdb.recall(vec=qv, space=self._SPACE, topk=fetch):
                # zvec 稠密 score 是余弦距离（0=完全相同）→ 相似度（clamp 到 [0,1]）
                dense[r["pk"]] = (r, max(0.0, 1.0 - float(r.get("score") or 1.0)))
            for r in vdb.recall(query=query, space=self._SPACE, topk=fetch):
                fts[r["pk"]] = (r, float(r.get("score") or 0.0))
        except Exception as e:
            print("[memdb] zvec 召回异常（本次返回空）: %s" % e)
            return []
        max_fts = max((s for _, s in fts.values()), default=0.0)
        merged = {}
        for pk, (r, sim) in dense.items():
            merged[pk] = [r, 0.7 * sim]
        for pk, (r, fs) in fts.items():
            norm = fs / max_fts if max_fts > 0 else 0.0
            if pk in merged:
                merged[pk][1] += 0.3 * norm
            else:
                merged[pk] = [r, 0.3 * norm]
        out = []
        for pk, (r, score) in merged.items():
            meta = r.get("meta")
            if isinstance(meta, str):
                try:
                    meta = json.loads(meta) if meta else {}
                except Exception:
                    meta = {}
            meta = meta or {}
            # P2 反馈闭环（与 SQLite 版同语义）：成功经验加分、失败降权 + 赞踩调权
            if meta.get("completed") is True:
                score += 0.05
            elif meta.get("completed") is False:
                score -= 0.05
            try:
                score += max(-0.4, min(0.4, float(meta.get("user_adj") or 0)))
            except Exception:
                pass
            if kind and (r.get("kind") or "knowledge") != kind:
                continue
            if score >= min_score:
                out.append({"id": pk, "kind": r.get("kind") or "knowledge",
                            "score": round(score, 3), "content": r.get("content") or "", "meta": meta})
        out.sort(key=lambda x: -x["score"])
        return out[:max(1, top_k)]

    def _shadow_forget(self, pks=None, contents=None):
        """双删保温（remember 双写的对称面）：zvec 已删条目 best-effort 同步删 SQLite 影子，
        失败只记日志不影响主路径。删除键：影子库以 content 为唯一键——优先按内容精确删；
        仅知 pk 时按形态推导：m<数字>（一次性迁移 pk=m<原 id>）直对影子行 id；
        16 位十六进制（vdb.remember 缺省 pk=md5(content)[:16]）全表反查内容后按内容删；
        其余形态（obs_* 等直写 vdb、不在影子库的条目）跳过。"""
        try:
            shadow = self._sqlite_shadow()
            n = 0
            cs = [c for c in (contents or []) if c]
            if cs:
                n += shadow.forget_contents(cs)
            for pk in pks or []:
                pk = str(pk)
                m = re.fullmatch(r"m(\d+)", pk)
                if m:
                    n += shadow.forget(memory_id=int(m.group(1))).get("deleted") or 0
                elif re.fullmatch(r"[0-9a-f]{16}", pk):
                    c = shadow.content_by_digest(pk)
                    if c is not None:
                        n += shadow.forget_contents([c])
            if n:
                print("[memdb] 影子库同步删除 %d 条" % n)
        except Exception as e:
            print("[memdb] 影子库同步删除失败（忽略，不影响主路径）: %s" % e)

    def forget(self, memory_id=None, keyword=None):
        from pyassist import vdb
        if memory_id is not None:
            pk = str(memory_id)
            n = vdb.forget([pk], space=self._SPACE)
            self._shadow_forget(pks=[pk])  # 对称双删：影子不同删则降级时「已忘记」记忆复活
            return {"ok": True, "deleted": n}
        kw = (keyword or "").strip()
        if not kw:
            return {"ok": False, "error": "缺 id 或 keyword"}
        # 关键词模糊删：FTS 召回 + content 子串复核（防 FTS 泛化误删不相关条目）
        hits = [r for r in self.recall(kw, top_k=100, min_score=0.0) if kw in (r.get("content") or "")]
        n = vdb.forget([r["id"] for r in hits], space=self._SPACE) if hits else 0
        self._shadow_forget(contents=[r.get("content") or "" for r in hits])  # 对称双删
        return {"ok": True, "deleted": n}

    def adjust_feedback(self, memory_id, delta):
        """赞踩调权（飞轮 P0）：读 meta → user_adj += delta（clamp [-0.4,+0.4]）→ 回写。
        zvec 侧经 vdb.remember upsert（同 pk 覆盖 meta）；影子库同调。"""
        pk = str(memory_id)
        try:
            from pyassist import vdb
            # 读当前 meta（vdb_scan/scan 里有；这里直接查 scan_by_pk 或 recall）
            hits = vdb.scan(space=self._SPACE, limit=200) or []
            row = next((r for r in hits if str(r.get("pk")) == pk), None)
            if not row:
                return {"ok": False, "error": "记忆不存在"}
            try:
                meta = json.loads(row.get("meta") or "{}") if isinstance(row.get("meta"), str) else (row.get("meta") or {})
            except Exception:
                meta = {}
            if not isinstance(meta, dict):
                meta = {}
            try:
                cur = float(meta.get("user_adj") or 0)
            except Exception:
                cur = 0.0
            new = max(-0.4, min(0.4, cur + float(delta)))
            meta["user_adj"] = new
            # 同 pk upsert 覆盖 meta（保留 content/kind）
            r = vdb.remember(
                row.get("content") or "", kind=row.get("kind") or "knowledge",
                meta=meta, space=self._SPACE, pk=pk)
            if not r.get("ok"):
                return {"ok": False, "error": r.get("error") or "回写失败"}
            # 影子保温
            try:
                self._sqlite_shadow().adjust_feedback(memory_id, delta)
            except Exception:
                pass
            return {"ok": True, "user_adj": new}
        except Exception as e:
            return {"ok": False, "error": str(e)}

    def stats(self):
        from pyassist import vdb
        try:
            s = vdb.stats()
            return {"ok": True, "total": s.get("total", 0), "by_kind": {}}
        except Exception as e:
            return {"ok": False, "error": str(e)}


_MIGRATION_MARKER = ".zvec_migrated"


def _migrate_to_zvec():
    """SQLite → zvec 一次性迁移：vec BLOB 直接复用（同为 256 维哈希嵌入，免重嵌）。
    幂等（pk=m<原id> upsert 覆盖）；原库保留作降级数据不删；失败留痕下次启动重试。"""
    import os
    home = os.environ.get("HOME", ".")
    marker = os.path.join(home, _MIGRATION_MARKER)
    src = os.path.join(home, "agent_memory.db")
    if os.path.exists(marker) or not os.path.exists(src):
        return
    try:
        conn = sqlite3.connect(src)
        rows = conn.execute(
            "SELECT id, kind, content, meta, vec, hits, created_at, updated_at FROM memories").fetchall()
        conn.close()
        from pyassist import vdb
        total = 0
        chunk = 100
        for i in range(0, len(rows), chunk):
            docs = []
            for rid, kind, content, meta, vb, hits, cat, uat in rows[i:i + chunk]:
                v = array("f")
                v.frombytes(vb)
                docs.append({"pk": "m%d" % rid, "space": "agent", "kind": kind or "knowledge",
                             "content": content or "", "meta": meta or "",
                             "hits": int(hits or 0), "updated_at": int(uat or cat or 0),
                             "vec": [float(x) for x in v]})
            vdb.batch_upsert(docs)
            total += len(docs)
        with open(marker, "w") as f:
            f.write(str(total))
        print("[memdb] SQLite → zvec 迁移完成：%d 条" % total)
    except Exception as e:
        print("[memdb] 迁移失败（下次启动重试）: %s" % e)


def db():
    """:py 进程内单例（懒加载）。P0 换底（2026-10-15）：**SQLite+BruteVec 恒为真相源**，
    zvec 降为可选旁路不再当主引擎——zvec del-log/segment 修复发（del.0 失踪 open 必死、
    91/131 segment、双进程 LOCK 崩坏），而本库规模（604 条/256 维）暴力检索毫秒级，
    没必要扛 HNSW 的脆。调用方不感知（接口一致）。
    历史：曾按 zvec 可用性切换 ZvecMemoryDB；影子库 agent_memory.db 即今日真相源。"""
    global _DB
    if _DB is None:
        _DB = MemoryDB(os.path.join(os.environ.get("HOME", "."), "agent_memory.db"))
        print("[memdb] 引擎：sqlite+brutevec（真相源，zvec 旁路弃用）")
    return _DB
