# pyext/memdistill.py —— agent 私有记忆结构清理（internal:memdistill 通道，每 3 天夜间）。
# 调用方向：Kotlin MemDistillScheduler → ExecutionBus "internal:memdistill" → runner.run_internal → 本模块 main()。
#
# S1b 降级：LLM 聚类压缩环节已移除（召回注入上限 240 字符，「压缩省注入 token」的理由不成立；
# 经验沉淀收窄为只记失败后记忆量级大降），蒸馏回归纯结构清理，流程（严格按序，任一步异常 →
# 不动数据、通知报错、写运行日志）：
#   1. 前置检查：vdb 不可用（桌面/非 arm64）→ 记日志退出，不炸调度
#   2. 快照备份：_scan_all(space="agent") 全量导出 $HOME/backups/agent_memory_<yyyymmdd>.json
#      （当天覆盖；只留最近 5 份轮转防无限膨胀，恢复入口 restore_latest() 供脚本/agent 调用）；
#      备份失败 → 中止不清理
#   3. 过期清理（留存策略不动）：observer 的 obs_<yyyymmdd> 归档快照删 30 天前的
#      （obs_latest 每日覆盖不动；obs_* 由 observer 直写 vdb、不在 SQLite 影子库，无需影子同步；
#      knowledge/preference 永不动；experience 不按龄删，只参与去重）
#   4. 去重：精确重复（同 kind 同 content，全 kind 收敛）+ 近重复（哈希向量余弦 ≥0.90，
#      仅 experience——knowledge/preference 是人工策展不做近重合并）；存活者取 hits 最高
#      （并列取 updated_at 最新），其余 vdb.forget + SQLite 影子库按内容同步删（best-effort）
#   4.5 playbook 操作手册淘汰（P1 ACE：久未命中且低命中条目移除，文件缺失=空表跳过）
#   5. 报告：notify「记忆清理完成：扫描 X 条 → 去重 Y 条（精确 A/近重 B）→ 过期快照 Z 条」
import json
import math
import os
import re
import sqlite3
import time

from pyassist import vdb

from . import memdb

SPACE = "agent"
_OBS_KEEP_DAYS = 30          # observer obs_<日期> 归档快照保留 30 天
_NEARDUP_SIM = 0.90          # 近重复判定阈值（哈希向量余弦；实测插入 1 词 ≈0.82 不收、尾部加字 ≈0.92 收）
_NOTIFY_ID = 1005            # 通知 id（脚本 1001 / MCP 1002 / BootReceiver 1004 / 场景 3000+ 之外的固定槽位）
_BACKUP_KEEP = 5             # 清理备份只留最近 5 份（轮转防无限膨胀；D2 回收闸）
_SCAN_PAGE = 2000            # 清理扫描首页大小（小库一次拿全）
_SCAN_HARD = 5000            # 引擎 nativeScan maxResults 天花板（超出须改 zvec 桥，本项不动）


# ─── 纯函数（宿主单测直调，无桥依赖） ───

def _obs_pks_expired(entries, now):
    """observer 的 obs_<yyyymmdd> 归档快照中 30 天前的 pk（obs_latest 每日覆盖不动；日期序=字符串序）。"""
    cutoff = time.strftime("%Y%m%d", time.localtime(now - _OBS_KEEP_DAYS * 86400))
    out = []
    for e in entries:
        m = re.fullmatch(r"obs_(\d{8})", str(e.get("pk") or ""))
        if m and m.group(1) < cutoff:
            out.append("obs_" + m.group(1))
    return out


def _cosine(a, b):
    """余弦相似度（零向量归 0）。"""
    dot = na = nb = 0.0
    for x, y in zip(a, b):
        dot += x * y
        na += x * x
        nb += y * y
    if na <= 0 or nb <= 0:
        return 0.0
    return dot / (math.sqrt(na) * math.sqrt(nb))


def _cluster(entries, sim_threshold=_NEARDUP_SIM):
    """贪心单遍聚类：每条与既有簇代表（首条）向量比余弦，≥阈值归簇否则开新簇。
    返回 [ [entry, ...], ... ]（含单条簇，调用方跳过）；自用规模几百条无性能问题。"""
    clusters = []  # [(代表向量, [entry...])]
    for e in entries:
        v = list(memdb._embed(e.get("content") or ""))
        hit = None
        for rep, members in clusters:
            if _cosine(v, rep) >= sim_threshold:
                hit = members
                break
        if hit is None:
            clusters.append((v, [e]))
        else:
            hit.append(e)
    return [members for _, members in clusters]


def _survivor(group):
    """一组重复条目的存活者：hits 最高优先（被召回命中最多的最有价值），并列取 updated_at 最新。"""
    return max(group, key=lambda e: (int(e.get("hits") or 0), int(e.get("updated_at") or 0)))


def _exact_dup_groups(entries):
    """精确重复分组：同 kind 同 content（strip 后）的条目归一组，≥2 条才算重复。全 kind 参与。"""
    by = {}
    for e in entries:
        c = (e.get("content") or "").strip()
        if not c:
            continue
        by.setdefault(((e.get("kind") or "knowledge"), c), []).append(e)
    return [g for g in by.values() if len(g) >= 2]


def _neardup_groups(entries, sim_threshold=_NEARDUP_SIM):
    """近重复分组（仅 experience）：复用哈希向量贪心聚类（高阈值 0.90，只收近乎同文的条目），
    ≥2 条的簇算重复。knowledge/preference 是人工策展，不做近重合并；observation 快照按日期留档不并。"""
    exps = [e for e in entries if (e.get("kind") or "") == "experience"]
    return [c for c in _cluster(exps, sim_threshold) if len(c) >= 2]


def _dedup_plan(entries):
    """去重计划：精确 ∪ 近重，返回 [(死因"exact"/"near", 待删 entry)]（按 pk 去重，先进精确）。"""
    doomed = {}
    for tag, groups in (("exact", _exact_dup_groups(entries)),
                        ("near", _neardup_groups(entries))):
        for g in groups:
            keep = _survivor(g)
            for e in g:
                pk = str(e.get("pk") or "")
                if e is not keep and pk and pk not in doomed:
                    doomed[pk] = (tag, e)
    return list(doomed.values())


# ─── 副作用步骤（桥/文件/影子库；异常各自就地处理） ───

def _scan_all(space):
    """全量扫描（D5 回收闸）：vdb.scan 按 updated_at 降序 + limit 截断，页满则翻倍重扫
    直至不足页（拿全）或触引擎天花板 _SCAN_HARD（nativeScan maxResults 上限，再大须改
    zvec 桥——本项不动；超限部分留给后续夜晚，去重净减方向下逐晚排水，不再永远轮不到）。"""
    limit = _SCAN_PAGE
    while True:
        entries = vdb.scan(space=space, limit=limit)
        if len(entries) < limit or limit >= _SCAN_HARD:
            return entries
        limit = min(limit * 2, _SCAN_HARD)


def _backup(entries):
    """全量快照到 $HOME/backups/agent_memory_<yyyymmdd>.json（当天覆盖）。失败抛异常（调用方中止）。"""
    d = os.path.join(os.environ.get("HOME", "."), "backups")
    os.makedirs(d, exist_ok=True)
    path = os.path.join(d, "agent_memory_%s.json" % time.strftime("%Y%m%d"))
    with open(path, "w", encoding="utf-8") as f:
        json.dump(entries, f, ensure_ascii=False)
    return path


def _latest_backup():
    """最近一份清理备份路径（文件名日期序=字符串序）；无备份/目录不存在返回 None。"""
    try:
        files = sorted(f for f in os.listdir(os.path.join(os.environ.get("HOME", "."), "backups"))
                       if re.fullmatch(r"agent_memory_\d{8}\.json", f or ""))
    except OSError:
        return None
    return os.path.join(os.environ.get("HOME", "."), "backups", files[-1]) if files else None


def _rotate_backups():
    """备份轮转（D2 回收闸）：agent_memory_<yyyymmdd>.json 只留最近 _BACKUP_KEEP 份，
    更老的 best-effort 删除（失败只记日志，不影响清理主路径）。"""
    try:
        d = os.path.join(os.environ.get("HOME", "."), "backups")
        files = sorted(f for f in os.listdir(d)
                       if re.fullmatch(r"agent_memory_\d{8}\.json", f or ""))
        for f in files[:max(0, len(files) - _BACKUP_KEEP)]:
            try:
                os.remove(os.path.join(d, f))
            except OSError as e:
                print("[memdistill] 旧备份删除失败（忽略）: %s" % e)
    except OSError:
        pass  # 目录不存在：本次备份步骤自身会报错，轮转不抢戏


def restore_latest(space=SPACE):
    """从最近一份清理备份恢复（供脚本/agent 调用；向量记忆页 UI 出口后续单独立项）。
    upsert 语义：同 pk 覆盖、被清理删掉的条目补回，不删任何现存条目（方向安全的修复）。
    vec 重嵌：agent 空间恒本地哈希 256 维（embedder 路由），哈希嵌入确定性 → 同文同向量，恢复无损。
    返回 {"ok":bool, "restored":int, "path":str, "error":str?}。"""
    if not vdb.available():
        return {"ok": False, "restored": 0, "error": "vdb 不可用（非 arm64/被禁用）"}
    path = _latest_backup()
    if not path:
        return {"ok": False, "restored": 0, "error": "无蒸馏备份"}
    try:
        with open(path, encoding="utf-8") as f:
            entries = json.load(f)
        docs = []
        for e in entries:
            content = (e.get("content") or "").strip()
            pk = str(e.get("pk") or "")
            if not content or not pk:
                continue
            meta = e.get("meta")
            docs.append({"pk": pk, "space": space, "kind": e.get("kind") or "knowledge",
                         "content": content,
                         "meta": json.dumps(meta, ensure_ascii=False) if isinstance(meta, dict)
                         else (meta if isinstance(meta, str) and meta else "{}"),
                         "hits": int(e.get("hits") or 0),
                         "updated_at": int(e.get("updated_at") or 0),
                         "vec": [float(x) for x in memdb._embed(content)]})
        n = vdb.batch_upsert(docs) if docs else 0
        print("[memdistill] 从备份恢复 %d 条 ← %s" % (n, path))
        return {"ok": True, "restored": n, "path": path}
    except Exception as e:
        return {"ok": False, "restored": 0, "error": str(e), "path": path}


def _shadow_delete(contents):
    """SQLite 影子库（$HOME/agent_memory.db，memdb 双写保温那份）按内容精确删除被去重删掉的旧条目。
    best-effort：异常不阻断；库不存在直接跳过（影子可能从未双写过）。"""
    if not contents:
        return
    try:
        path = os.path.join(os.environ.get("HOME", "."), "agent_memory.db")
        if not os.path.exists(path):
            return
        conn = sqlite3.connect(path)
        try:
            conn.executemany("DELETE FROM memories WHERE content = ?", [(c,) for c in contents])
            conn.commit()
        finally:
            conn.close()
        memdb.invalidate_cache(path)  # 旁路直删后作废向量缓存（否则幽灵条目仍可被召回）
    except Exception as e:
        print("[memdistill] 影子库清理失败（忽略）: %s" % e)


def _notify(title, text):
    """清理结果通知（best-effort；无桥/无权限环境降级为日志）。"""
    try:
        from pyassist import notify
        notify(title=title, text=text, id=_NOTIFY_ID)
    except Exception as e:
        print("[memdistill] 通知失败（忽略）: %s" % e)


# ─── 主流程 ───

def distill(config=None, now=None):
    """结构清理主流程（严格按头部注释 1-5 序）。config 形参保留兼容旧调用（S1b 起 LLM 配置不再使用）。
    返回报告 dict（scanned/obs_cleaned/dedup_exact/dedup_near/removed）。"""
    now = now or time.time()
    report = {"scanned": 0, "obs_cleaned": 0, "dedup_exact": 0, "dedup_near": 0, "removed": 0}

    # 1. 前置检查：vdb 不可用 → 记日志退出（桌面/非 arm64 不炸调度）
    if not vdb.available():
        print("[memdistill] vdb 不可用（非 arm64/被禁用），记日志退出")
        return report

    # 2. 快照备份：失败 → 中止不清理（有备份才有删重复的底气）
    try:
        entries = _scan_all(SPACE)  # 分页拿全（D5：不再 2000 硬顶，超限部分逐晚排水）
        report["scanned"] = len(entries)
        path = _backup(entries)
        print("[memdistill] 快照备份 %d 条 → %s" % (len(entries), path))
        _rotate_backups()  # D2：只留最近 5 份（best-effort，不阻断）
    except Exception as e:
        print("[memdistill] 备份失败，中止清理: %s" % e)
        _notify("记忆清理中止", "备份失败：%s" % e)
        return report

    # 3. obs 过期清理（obs_* 直写 vdb 不在影子库，无需影子同步）
    obs_pks = _obs_pks_expired(entries, now)
    if obs_pks:
        try:
            report["obs_cleaned"] = vdb.forget(obs_pks, space=SPACE)
            print("[memdistill] 清理过期观察快照 %d 条" % report["obs_cleaned"])
        except Exception as e:
            print("[memdistill] obs 快照清理失败（忽略）: %s" % e)

    # 4. 去重：精确（全 kind）+ 近重（仅 experience）；存活者外一律 forget + 影子库按内容同步删
    doomed = _dedup_plan(entries)
    if doomed:
        pks = [str(e.get("pk")) for _tag, e in doomed]
        try:
            report["removed"] = vdb.forget(pks, space=SPACE)
            report["dedup_exact"] = sum(1 for t, _e in doomed if t == "exact")
            report["dedup_near"] = sum(1 for t, _e in doomed if t == "near")
            print("[memdistill] 去重删除 %d 条（精确 %d/近重 %d）" % (
                report["removed"], report["dedup_exact"], report["dedup_near"]))
            # 影子库同步只删近重组：精确组（同 kind 同 content）存活者与 doomed 同 content——
            # 影子库 content UNIQUE 只有一行，按内容删会把存活者也带走（2026-09 普查 #12 实证：
            # zvec 降级回 SQLite 时该记忆从召回中消失）；近重组 content 互不相同才可按内容删
            _shadow_delete([e.get("content") or "" for _tag, e in doomed if _tag == "near"])
        except Exception as e:
            print("[memdistill] 去重删除失败（忽略）: %s" % e)

    # 4.5 playbook 操作手册淘汰（P1 ACE Curator 定期面：久未命中低命中条目移除；文件缺失=空表，不炸主流程）
    try:
        from pyext import playbook
        pb_stats = playbook.evict(now=int(now * 1000))
        report["playbook_evicted"] = pb_stats.get("evicted", 0)
        if pb_stats.get("scanned"):
            print("[memdistill] 操作手册：扫描 %d 条 → 淘汰 %d 条 → 留存 %d 条" % (
                pb_stats["scanned"], pb_stats["evicted"], pb_stats["kept"]))
    except Exception as e:
        print("[memdistill] 操作手册淘汰失败（忽略）: %s" % e)

    # 5. 报告
    msg = "记忆清理完成：扫描 %d 条 → 去重 %d 条（精确 %d/近重 %d）→ 过期快照 %d 条" % (
        report["scanned"], report["removed"], report["dedup_exact"],
        report["dedup_near"], report["obs_cleaned"])
    if report.get("playbook_evicted"):
        msg += "；手册淘汰 %d 条" % report["playbook_evicted"]
    print("[memdistill] " + msg)
    _notify("记忆清理", msg)
    return report


def main():
    """internal:memdistill 入口（runner.run_internal 调用）。S1b 起纯结构清理，不再需要 LLM 配置
    （Kotlin Worker 透传的 voice_config 保留无害，不再读取）。"""
    distill()
