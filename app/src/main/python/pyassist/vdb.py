# pyassist/vdb.py —— 向量数据库对外 API：空间隔离（agent/script:<id>/webapp:<appId>/shared:<名>）+ 每空间配额。
# 调用方向：Python → Kotlin（VectorDbApi）→ zvec；zvec native 不可用（非 arm64）时 available()=False，
# 调用方应回退（pyext/memdb 已自带 SQLite 兜底，普通脚本建议直接用 pyext.memdb 而不是本模块）。
#
# 空间解析：显式 space 参数优先；缺省 = 当前脚本私有空间 script:<id>（无脚本身份时 shared:default）；
# 容器内脚本用 webapp_space() 拿容器私有空间（与 JS 桥 vdb_* 同源）。
# 召回：recall 单路（vec 或 query 任选）；recall_fused 双路融合（与 Kotlin recallText 同权重阈值）。
# 嵌入：复用 pyext.memdb._embed（唯一嵌入实现，跨引擎向量可比）；也允许调用方自带 vec（P4 云端 embedding）。
import hashlib
import json
import time

from . import _bridge


def _v():
    return _bridge.get_bridge().vdb


def available():
    """zvec native 是否可用（非 arm64 设备 False；此时请回退 pyext.memdb 的 SQLite 实现）。"""
    try:
        return bool(_v().available())
    except Exception:
        return False


def engine_info():
    """引擎信息（版本等），排障用。"""
    try:
        return {"available": available(), "version": _v().version() if available() else ""}
    except Exception as e:
        return {"available": False, "error": str(e)}


def default_space():
    """缺省空间：当前脚本 → script:<id>；无脚本身份（桌面测试/交互）→ shared:default。"""
    sid = int(_bridge.extras().get("__script_id") or 0)
    return "script:%d" % sid if sid > 0 else "shared:default"


def webapp_space():
    """WebApp 容器内脚本的私有空间（与 JS 桥 vdb_* 固定空间同源）：从 extras 的 __webapp_dir
    推导 appId（容器目录名）→ webapp:<消毒名>，消毒规则与 Kotlin VectorDbQuota.webappSpace
    严格一致（白名单外字符逐字折 _、总长截 64）——页面与容器脚本共享同一条语义层。
    非容器环境（库脚本/桌面测试）返回 None，调用方应回退 default_space() 或跳过。"""
    import os
    import re
    d = (_bridge.extras().get("__webapp_dir") or "").rstrip("/")
    if not d:
        return None
    app_id = os.path.basename(d)
    safe = re.sub(r"[^A-Za-z0-9_.:\-\u4e00-\u9fff]", "_", app_id.strip()) or "_"
    return ("webapp:" + safe)[:64]


def recall_fused(query, space=None, topk=5, min_score=0.12):
    """语义+全文双路融合召回（稠密 0.7 + FTS max 归一 0.3，与 Kotlin VectorDbApi.recallText
    同权重同阈值——同一向量空间，双端排序语义一致）。无特征查询返回 []（同 memdb 守卫）。
    返回 [{pk, score, kind, content, meta, hits, updated_at}]，score=融合相似度降序，meta 已解析为 dict。"""
    q = (query or "").strip()
    from pyext import embedder
    from pyext.memdb import _features
    if not _features(q):
        return []
    qv = list(embedder.embed(q, space=space, record_binding=False))   # 召回不钉绑定（#L11）
    fetch = max(int(topk) * 2, 6)
    dense, fts = {}, {}
    for r in recall(vec=qv, space=space, topk=fetch):
        # zvec 稠密 score 是余弦距离（0=完全相同）→ 相似度 clamp [0,1]
        dense[r["pk"]] = (r, max(0.0, 1.0 - float(r.get("score") or 1.0)))
    for r in recall(query=q, space=space, topk=fetch):
        fts[r["pk"]] = (r, float(r.get("score") or 0.0))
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
        if score < min_score:
            continue
        meta = r.get("meta")
        if isinstance(meta, str):
            try:
                meta = json.loads(meta) if meta else {}
            except Exception:
                meta = {}
        out.append({"pk": pk, "score": round(score, 3), "kind": r.get("kind") or "knowledge",
                    "content": r.get("content") or "", "meta": meta or {},
                    "hits": int(r.get("hits") or 0), "updated_at": int(r.get("updated_at") or 0)})
    out.sort(key=lambda x: -x["score"])
    return out[:max(1, int(topk))]


def _space(space):
    return (space or "").strip() or default_space()


def _embed_vec(content, vec, space=None):
    """vec 缺省走 embedder 路由（webapp:/shared: 且云端已配置 → 云端语义向量；其余本地哈希 256 维）；
    自带 vec 时按 list 透传（调用方自带语义向量/迁移场景）。"""
    if vec is not None:
        return list(vec)
    from pyext import embedder
    return list(embedder.embed(content, space=space))


def remember(content, kind="knowledge", meta=None, space=None, pk=None, vec=None, hits=0):
    """写入/更新一条向量记忆。pk 缺省 = 内容 MD5 前 16 位（同内容天然去重，不会膨胀）。
    返回 {"ok":bool, "pk":str, "rejected_quota":bool}；配额策略 reject 的空间超限返回 rejected_quota=True。"""
    content = (content or "").strip()[:500]
    if not content:
        return {"ok": False, "error": "内容为空"}
    if pk is None:
        pk = hashlib.md5(content.encode("utf-8")).hexdigest()[:16]
    v = _embed_vec(content, vec, space=_space(space))
    r = _v().remember(pk, _space(space), (kind or "knowledge").strip() or "knowledge",
                      content, json.dumps(meta or {}, ensure_ascii=False),
                      int(hits), int(time.time()), json.dumps([float(x) for x in v]))
    return {"ok": r == "ok", "pk": pk, "rejected_quota": r == "rejected_quota"}


def recall(query=None, vec=None, space=None, topk=5):
    """混合召回（稠密向量/全文检索至少给一个，都给则两路各自返回由调用方融合——见 pyext.memdb）。
    返回 [{pk, score, space, kind, content, meta, hits, updated_at}]；
    注意 zvec 稠密 score 是余弦距离（0=完全相同），FTS score 越大越相关。"""
    if vec is None and not (query or "").strip():
        return []
    vec_json = json.dumps([float(x) for x in vec]) if vec is not None else None
    return json.loads(_v().recall(vec_json, (query or "").strip() or None, _space(space), int(topk)))


def forget(pks, space=None):
    """按主键删除（单 pk 字符串或列表均可）。返回实际删除条数。"""
    if isinstance(pks, str):
        pks = [pks]
    if not pks:
        return 0
    return int(_v().forget(json.dumps(list(pks)), _space(space) if space else None))


def invalidate_cache():
    """Kotlin 侧 VectorDbApi 进程级句柄缓存全部失效（破坏性维护——整目录删除重建**前**调用，
    close 后再删目录，防写已解除链接的文件；跨进程陈旧由缓存项的目录指纹比对自愈）。
    best-effort：无桥/旧版桥静默忽略。"""
    try:
        _v().invalidateCache()
    except Exception:
        pass


def set_quota(space, max_entries=500, policy="evict_lru"):
    """配置空间配额：policy=reject（超限拒写）| evict_lru（淘汰最久未命中且最旧的）。"""
    _v().setSpaceQuota(_space(space), int(max_entries), policy)
    return {"ok": True}


def quotas():
    """全部空间配额配置与计数快照（{space:{maxEntries,policy,count}}）。"""
    return json.loads(_v().spaceQuotas())


def spaces():
    """全部已知空间清单（含未配额的）：[{space,maxEntries,policy,count,customized}]，
    count=-1 表示尚未统计。管理面板/工具「看有哪些库」用。"""
    return json.loads(_v().spaceList())


def stats():
    """引擎总量统计（精确 doc_count）。"""
    return json.loads(_v().stats())


def scan(space=None, kind=None, limit=500):
    """全量扫描空间条目（条件筛选在调用侧做；复习到期/错题本/统计类场景）。
    返回 [{pk, kind, content, meta, hits, updated_at}]（meta 解析为 dict；updated_at 降序）。"""
    raw = _v().scan(_space(space), (kind or "").strip() or None, None, int(limit))
    out = []
    for r in json.loads(raw):
        meta = r.get("meta")
        if isinstance(meta, str):
            try:
                meta = json.loads(meta) if meta else {}
            except Exception:
                meta = {}
        r["meta"] = meta or {}
        out.append(r)
    return out


def batch_upsert(docs):
    """迁移/批量导入专用：[{pk,space,kind,content,meta,hits,updated_at,vec}]，
    不逐条落盘（收尾统一 flush），同 pk 覆盖幂等。返回写入条数。"""
    return int(_v().batchUpsert(json.dumps(docs, ensure_ascii=False)))
