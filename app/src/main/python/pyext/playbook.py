# pyext/playbook.py —— agent 操作手册（ACE 式上下文进化：失败反思 → 结构化条目 → 按需注入 → 命中计数淘汰）。
#
# 与记忆库（memdb）的分工：记忆库装「用户事实/知识/失败流水」；操作手册装「怎么干活的教训」——
# 结构化条目（坑/策略/工具癖好/用户偏好），只在与当前任务相关时按需注入（零相关零成本），
# 注入即记命中，长期不命中的条目由 memdistill 定期淘汰（evict）。
#
# ACE 三角色映射：Generator = agent 主循环；Reflector = agent._playbook_reflect（失败任务 1 次 LLM 调用，
# 输出 add/update/deprecate 操作）；Curator = 本模块 merge_ops（增量合并+归一化去重）+ evict（定期淘汰）。
#
# 存储：<工作区>/agent_playbook.json（真相源=文件，用户可看可改——与 workspace 哲学一致；
# 损坏时备份成 .corrupt-<ts> 后从空表重建，绝不崩主流程）。所有函数 best-effort，不抛异常（select/touch 等
# 读面内部消化），只有 merge_ops/evict 返回统计供调用方如实上报。
import json
import os
import re
import threading
import time
import uuid

# 写面互斥：delegate 并发子代理线程/主任务 touch/收尾 merge/memdistill evict 全在 :py 同解释器内，
# 模块级 RLock 覆盖全部写者（2026-09 普查 #6：读-改-写无锁丢更新+共享 tmp 名撞车可毁整本手册）
_LOCK = threading.RLock()

# 条目类别（cat → 注入前缀标签；增删类别同步 _playbook_reflect 的 prompt 与本表）
CATS = {
    "pitfall": "坑",            # 踩过的坑（某工具/某操作的失败模式）
    "strategy": "策略",         # 有效打法（先查 X 再动手、先小后大）
    "tool_trait": "工具癖好",   # 工具/端点的习性（某端点拒 temperature、某服务冷启慢）
    "user_pref": "用户偏好",    # 机主的操作偏好（回答要短、别动某目录）
}

MAX_PER_CAT = 40          # 单类别条数上限（超出按 hits/last_hit 末位淘汰）
MAX_TOTAL = 120           # 总条数上限
SELECT_TOPN = 6           # 单次注入最多条目
INJECT_BUDGET = 480       # 注入文本总字符预算（S1 瘦身纪律：零相关时一分不花）
ENTRY_TEXT_MAX = 120      # 单条 text 上限（reflector 输出截断也按它）
EVICT_AGE_MS = 45 * 86400_000   # 久未命中门槛（45 天）
EVICT_MIN_HITS = 3        # 命中豁免线（≥3 次命中的条目不因龄淘汰）
DEDUP_SIM = 0.85          # 归一化文本 bigram dice 相似度阈值（≥它视为同一条）

_ENV_PATH = "PYASSIST_PLAYBOOK_PATH"
_DEFAULT_FILE = "agent_playbook.json"


def _path(path=None):
    """存储路径：显式参数 > env 覆盖（宿主测试） > 工作区 cwd 相对路径。"""
    return path or os.environ.get(_ENV_PATH) or _DEFAULT_FILE


def _now_ms():
    return int(time.time() * 1000)


def _norm(text):
    """归一化文本（去空白/标点、小写）——去重比对用。"""
    return re.sub(r"[\s，。、；：,.;:!?！？（）()【】\[\]「」\"'`~～-]+", "", str(text or "").lower())


def _bigrams(text):
    s = _norm(text)
    if len(s) < 2:
        return {s} if s else set()
    return {s[i:i + 2] for i in range(len(s) - 1)}


def _dice(a, b):
    """bigram dice 相似度（空集归 0）。"""
    if not a or not b:
        return 0.0
    return 2.0 * len(a & b) / (len(a) + len(b))


def _new_id():
    return "pb_" + uuid.uuid4().hex[:8]


# ─── 存储层（原子写；损坏备份重建，绝不抛） ───

def load(path=None):
    """读手册 → {"version":1,"entries":[...]}；文件缺失=空表，损坏备份后空表（不抛）。
    宽容解析：缺字段条目丢弃保好项（cat 非法/文本空直接丢）。"""
    p = _path(path)
    try:
        with open(p, encoding="utf-8") as f:
            raw = json.load(f)
    except FileNotFoundError:
        return {"version": 1, "entries": []}
    except Exception:
        try:
            os.replace(p, p + ".corrupt-%d" % _now_ms())
        except Exception:
            pass
        return {"version": 1, "entries": []}
    entries = []
    for e in (raw.get("entries") or []) if isinstance(raw, dict) else []:
        if not isinstance(e, dict):
            continue
        cat = e.get("cat")
        text = str(e.get("text") or "").strip()
        if cat not in CATS or not text:
            continue
        try:   # 用户手改的非数字 hits/created/last_hit 不得炸掉整个 load（#L4：宽容解析逐条兜底）
            entries.append({
                "id": str(e.get("id") or _new_id()),
                "cat": cat,
                "text": text[:ENTRY_TEXT_MAX * 2],   # 读面宽容（写面才卡 ENTRY_TEXT_MAX）
                "hits": int(e.get("hits") or 0),
                "created": int(e.get("created") or _now_ms()),
                "last_hit": int(e.get("last_hit") or e.get("created") or _now_ms()),
                "src": str(e.get("src") or "manual"),
            })
        except (TypeError, ValueError):
            continue
    return {"version": 1, "entries": entries}


def save(data, path=None):
    """原子写（唯一 tmp 名 + rename——并发写者不共享 tmp  inode，rename 撞车窗口归零）；失败返回 False（不抛）。"""
    p = _path(path)
    try:
        tmp = "%s.tmp.%s" % (p, uuid.uuid4().hex[:8])
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"version": 1, "entries": data.get("entries") or []}, f,
                      ensure_ascii=False, indent=1)
        os.replace(tmp, p)
        return True
    except Exception:
        return False


# ─── 选择与注入（读面） ───

def _score(entry, task_grams, now):
    """相关性评分（确定性，宿主可测）：bigram 重合为主信号，命中数/新鲜度/类别先验微调。"""
    grams = _bigrams(entry["text"])
    rel = _dice(grams, task_grams) if task_grams else 0.0
    age_ms = max(0, now - entry.get("last_hit", 0))
    fresh = 0.3 if age_ms < 7 * 86400_000 else (0.1 if age_ms < 30 * 86400_000 else 0.0)
    cat_prior = 0.2 if entry["cat"] == "pitfall" else 0.0
    return rel * 2.0 + min(entry.get("hits", 0), 10) * 0.05 + fresh + cat_prior, rel


def select(task, topn=SELECT_TOPN, path=None, now=None):
    """选任务相关条目 → [entry, ...]（按评分降序，零相关不入选——零成本原则）。"""
    now = now if now is not None else _now_ms()
    task_grams = _bigrams(task)
    if not task_grams:
        return []
    scored = []
    for e in load(path)["entries"]:
        s, rel = _score(e, task_grams, now)
        if rel > 0:   # 零重合一律不注入（新鲜度/命中数不能单独把条目捞回来）
            scored.append((s, e))
    scored.sort(key=lambda x: (-x[0], x[1]["id"]))
    return [e for _s, e in scored[:max(1, int(topn))]]


def touch(ids, path=None):
    """命中计数：注入即记（hits+1、last_hit=now）。best-effort 不抛；读-改-写全程模块锁（并发子代理不丢更新）。"""
    if not ids:
        return
    try:
        with _LOCK:
            data = load(path)
            hit = False
            now = _now_ms()
            for e in data["entries"]:
                if e["id"] in ids:
                    e["hits"] = e.get("hits", 0) + 1
                    e["last_hit"] = now
                    hit = True
            if hit:
                save(data, path)
    except Exception:
        pass


def format_injection(task, path=None, budget=INJECT_BUDGET, topn=SELECT_TOPN):
    """开局注入文本（选中即记命中）→ str | None（零相关=零成本）。"""
    try:
        picked = select(task, topn=topn, path=path)
        if not picked:
            return None
        lines, used = [], 0
        for e in picked:
            line = "- [%s] %s" % (CATS[e["cat"]], e["text"][:80])
            if used + len(line) > budget:
                break
            lines.append(line)
            used += len(line)
        if not lines:
            return None
        touch([e["id"] for e in picked[:len(lines)]], path=path)
        return "操作手册（历史任务沉淀的干活教训，与本任务相关，按需参考）：\n" + "\n".join(lines)
    except Exception:
        return None


# ─── 增量合并与淘汰（Curator 写面） ───

def _find_dup(entries, text):
    """归一化相似 ≥ DEDUP_SIM 的既有条目（命中数高者优先——保主干）。"""
    grams = _bigrams(text)
    best, best_sim = None, 0.0
    for e in entries:
        s = _dice(grams, _bigrams(e["text"]))
        if s >= DEDUP_SIM and (best is None or e.get("hits", 0) > best.get("hits", 0)):
            best, best_sim = e, s
    return best


def merge_ops(ops, path=None, src="reflect", now=None):
    """应用 curator 操作：[{"action":"add","cat","text"} / {"action":"update","id","text"} /
    {"action":"deprecate","id"}] → {"added","updated","deprecated","dropped"} 统计。
    - add 先查重：相似既有条目 → 转 update（取更长更具体的新文本，命中数保留）；
    - 非法条目（cat 未知/文本空/超 3 条后的部分）计入 dropped；
    - 收尾执行类别/总量上限淘汰。"""
    now = now if now is not None else _now_ms()
    stats = {"added": 0, "updated": 0, "deprecated": 0, "dropped": 0}
    with _LOCK:   # 读-改-写全程模块锁（并发 touch/merge 不丢更新）
        data = load(path)
        entries = data["entries"]
        for op in (ops or [])[:3]:   # 单次最多 3 条（reflector 输出约定 ≤2，余量 1）
            if not isinstance(op, dict):
                stats["dropped"] += 1
                continue
            action = op.get("action")
            if action == "deprecate":
                oid = str(op.get("id") or "")
                before = len(entries)
                entries[:] = [e for e in entries if e["id"] != oid]
                stats["deprecated" if len(entries) < before else "dropped"] += 1
                continue
            cat = op.get("cat")
            text = str(op.get("text") or "").strip()[:ENTRY_TEXT_MAX]
            if cat not in CATS or not text:
                stats["dropped"] += 1
                continue
            if action == "update":
                oid = str(op.get("id") or "")
                target = next((e for e in entries if e["id"] == oid), None) or _find_dup(entries, text)
            else:  # add（默认）：查重 → 有相似转 update
                target = _find_dup(entries, text)
            if target is not None:
                if len(text) > len(target["text"]):
                    target["text"] = text
                target["cat"] = cat if cat == target["cat"] else target["cat"]   # 类别以既有为准（防漂移）
                target["last_hit"] = now   # 反思重申=一次命中（救活濒临淘汰的条目）
                stats["updated"] += 1
            else:
                entries.append({"id": _new_id(), "cat": cat, "text": text,
                                "hits": 0, "created": now, "last_hit": now, "src": src})
                stats["added"] += 1
        _enforce_caps(entries)
        save(data, path)
    return stats


def _enforce_caps(entries):
    """类别/总量上限：按 (hits, last_hit) 末位淘汰（原地裁剪）。"""
    for cat in CATS:
        group = [e for e in entries if e["cat"] == cat]
        if len(group) > MAX_PER_CAT:
            group.sort(key=lambda e: (e.get("hits", 0), e.get("last_hit", 0)))
            drop = set(id(e) for e in group[:len(group) - MAX_PER_CAT])
            entries[:] = [e for e in entries if id(e) not in drop]
    if len(entries) > MAX_TOTAL:
        entries.sort(key=lambda e: (e.get("hits", 0), e.get("last_hit", 0)), reverse=True)
        del entries[MAX_TOTAL:]


def evict(path=None, now=None):
    """定期淘汰（memdistill 挂点）：久未命中且命中数低于豁免线的条目移除 → {"scanned","evicted","kept"}。"""
    now = now if now is not None else _now_ms()
    with _LOCK:
        data = load(path)
        entries = data["entries"]
        scanned = len(entries)
        entries[:] = [e for e in entries
                      if not (now - e.get("last_hit", 0) > EVICT_AGE_MS and e.get("hits", 0) < EVICT_MIN_HITS)]
        _enforce_caps(entries)
        evicted = scanned - len(entries)
        if evicted or scanned:
            save(data, path)
        return {"scanned": scanned, "evicted": evicted, "kept": len(entries)}
