# pyext/workspace.py —— agent 编码工作区（跟随 App 侧 WorkspaceManager 当前根）的文件工具面。
# 让 agent 从"调工具的人"升级成"能开发维护多文件项目的工程师"：目录树/读写/精确替换/删除/
# 试跑/快照历史/回滚。
#
# 根解析：读 $HOME/workspace_root.json（App 换根时由 WorkspaceManager 写入的标记），
# 缺省/损坏回落 $HOME/workspace（= files/workspace 默认内部位置）。
# 沙箱硬约束：一切路径经 os.path.realpath 解析后必须以 workspace 根为前缀，
# 越界（../、绝对路径、符号链接逃逸）一律拒绝（realpath 先解符号链接再比前缀，软链逃逸也拦）。
# 快照：写/改/删/回滚前自动快照到 .snapshots/<yyyyMMdd_HHmmss_mmm>/<相对路径>（毫秒尾防同秒撞车）；
# 保留策略：单文件最新 20 份 + 总量超 100MB 从最旧清（写后顺手 prune，best-effort）。
# 运行通道：.py 同进程 runner 内联执行（与 agent 的 run_script/run_webapp_script 同通路，stdout 捕获），
# .js 走桥 AgentApi.runJsFile → JsRunner 无头引擎；两侧都记 run_logs（scriptId=0 / AGENT_WS）拿 logId。
import contextlib
import difflib
import io
import json
import os
import re as _re
import shutil
import time

SNAP_DIRNAME = ".snapshots"
_MAX_PER_FILE = 20                      # 单文件快照保留份数
_MAX_TOTAL_BYTES = 100 * 1024 * 1024    # 快照总量上限（超出从最旧清）


# ─── 沙箱 ───

def ws_root():
    """workspace 根（跟随 App 侧 WorkspaceManager 当前根：读 $HOME/workspace_root.json 标记，
    缺省/损坏/空回落 $HOME/workspace）。realpath 后返回——根自身若被软链走也按真实位置拦。
    HOME 每次调用现读（不设模块级缓存：宿主测试会按用例换 HOME）。"""
    home = os.environ.get("HOME", ".")
    try:
        with open(os.path.join(home, "workspace_root.json"), encoding="utf-8") as f:
            root = json.load(f).get("root")
        if root:
            return os.path.realpath(root)
    except Exception:
        pass
    return os.path.realpath(os.path.join(home, "workspace"))


def _root():
    """workspace 根（= ws_root()；沙箱前缀比对基准）。"""
    return ws_root()


def _resolve(rel):
    """相对路径 → workspace 内绝对路径；越界（../绝对路径/符号链接逃逸）返回 None。"""
    rel = (rel or "").strip().replace("\\", "/")
    if not rel:
        return None
    root = _root()
    # join 后 realpath：符号链接逃逸被解析到真实位置再比前缀
    p = os.path.realpath(os.path.join(root, rel))
    if p != root and not p.startswith(root + os.sep):
        return None
    return p


def _rel_of(fp, root):
    return os.path.relpath(fp, root).replace(os.sep, "/")


# ─── 快照 ───

_LAST_SNAP_MS = 0


def _snap_ts():
    """快照时间戳目录名：yyyyMMdd_HHmmss_mmm；同毫秒连写/时钟回拨时单调 +1ms
    （字典序=时间序不破，保证每次快照独立成目录）。"""
    global _LAST_SNAP_MS
    ms = int(time.time() * 1000)
    if ms <= _LAST_SNAP_MS:
        ms = _LAST_SNAP_MS + 1
    _LAST_SNAP_MS = ms
    return time.strftime("%Y%m%d_%H%M%S", time.localtime(ms / 1000.0)) + "_%03d" % (ms % 1000)


def _snapshot(fp, root):
    """写前快照（文件存在才有旧版可快）。返回快照时间戳，未快照返回 None。best-effort。"""
    if not os.path.isfile(fp):
        return None
    try:
        rel = _rel_of(fp, root)
        ts = _snap_ts()
        dst = os.path.join(root, SNAP_DIRNAME, ts, rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copy2(fp, dst)
        _prune(root, rel)
        return ts
    except Exception as e:
        print("[workspace] 快照失败（忽略）: %s" % e)
        return None


def _history_pairs(root, rel):
    """某文件的快照时间戳清单（新→旧）。"""
    snap_root = os.path.join(root, SNAP_DIRNAME)
    out = []
    try:
        for ts in os.listdir(snap_root):
            if os.path.isfile(os.path.join(snap_root, ts, rel)):
                out.append(ts)
    except Exception:
        pass
    return sorted(out, reverse=True)


def _prune(root, rel):
    """保留策略（写后顺手）：单文件最新 _MAX_PER_FILE 份；总量超 _MAX_TOTAL_BYTES 从最旧清。
    best-effort，任何异常不影响主写入路径。"""
    try:
        snaps = _history_pairs(root, rel)
        for ts in snaps[_MAX_PER_FILE:]:
            sp = os.path.join(root, SNAP_DIRNAME, ts, rel)
            if os.path.isfile(sp):
                os.remove(sp)
        snap_root = os.path.join(root, SNAP_DIRNAME)
        all_files = []
        total = 0
        for dirpath, _dirnames, filenames in os.walk(snap_root):
            for fn in filenames:
                p = os.path.join(dirpath, fn)
                try:
                    total += os.path.getsize(p)
                    all_files.append((os.path.getmtime(p), p))
                except OSError:
                    pass
        if total > _MAX_TOTAL_BYTES:
            all_files.sort()  # 最旧在前
            for _mt, p in all_files:
                if total <= _MAX_TOTAL_BYTES:
                    break
                try:
                    sz = os.path.getsize(p)
                    os.remove(p)
                    total -= sz
                except OSError:
                    pass
        # 空目录壳顺手清（自底向上，保持 .snapshots 可读）
        for dirpath, _dirnames, _filenames in os.walk(snap_root, topdown=False):
            if dirpath == snap_root:
                continue
            try:
                if not os.listdir(dirpath):
                    os.rmdir(dirpath)
            except OSError:
                pass
    except Exception:
        pass


# ─── 只读面 ───

def list_tree(rel=".", max_depth=3, max_entries=300):
    """目录树（.snapshots 排除；深度/条目上限）。返回 {ok, tree, truncated}——tree 为相对路径
    列表（目录带 / 尾），字典序。"""
    root = _root()
    fp = _resolve(rel) or root
    if not os.path.isdir(fp):
        return {"ok": False, "error": "目录不存在：%s" % rel}
    tree = []
    truncated = False
    base_depth = fp.rstrip(os.sep).count(os.sep)

    def walk(d):
        nonlocal truncated
        if truncated:
            return
        depth = d.rstrip(os.sep).count(os.sep) - base_depth
        if depth > max_depth:
            return
        try:
            names = sorted(os.listdir(d), key=lambda n: (not os.path.isdir(os.path.join(d, n)), n.lower()))
        except Exception:
            return
        for n in names:
            if n == SNAP_DIRNAME and d == fp:
                continue  # 快照目录不进树
            if n.startswith(".") and depth == 0:
                continue
            full = os.path.join(d, n)
            if len(tree) >= max_entries:
                truncated = True
                return
            rp = _rel_of(full, root)
            if os.path.isdir(full):
                tree.append(rp + "/")
                walk(full)
            else:
                tree.append(rp)

    walk(fp)
    return {"ok": True, "root": "workspace", "count": len(tree), "tree": tree, "truncated": truncated}


def read_file(rel, max_lines=400, offset=None):
    """带行号分页读文件。返回键序有讲究：total_lines/has_more/next_offset/hint 在前、content 殿后——
    主循环 tool 结果超长从尾部截断时，分页信号保得住。
    offset 缺省：超 max_lines 取头/尾各半（中间标省略行数），has_more=True 且 next_offset 指中段起点；
    offset 给起始行号（1 起）：取 [offset, offset+max_lines) 窗口，has_more/next_offset 给续读信号。"""
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    if not os.path.isfile(fp):
        return {"ok": False, "error": "文件不存在：%s" % rel}
    try:
        with open(fp, encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
    except Exception as e:
        return {"ok": False, "error": "读取失败: %s" % e}
    total = len(lines)
    try:
        max_lines = max(1, int(max_lines or 400))
    except (TypeError, ValueError):
        max_lines = 400
    base = {"ok": True, "path": _rel_of(fp, root=_root()), "total_lines": total}
    if offset is not None:
        try:
            start = int(offset)
        except (TypeError, ValueError):
            start = 1
        start = min(max(1, start), max(1, total))
        end = min(total, start - 1 + max_lines)
        shown = lines[start - 1:end]
        has_more = end < total
        content = "\n".join("%4d | %s" % (start + i, ln) for i, ln in enumerate(shown))
        out = dict(base, truncated=(start > 1) or has_more, has_more=has_more,
                   next_offset=(end + 1) if has_more else None)
        if has_more:
            out["hint"] = "还有剩余：本窗到第 %d/%d 行，用 offset=%d 续读" % (end, total, end + 1)
        out["content"] = content
        return out
    truncated = total > max_lines
    shown = lines
    if truncated:
        half = max_lines // 2
        shown = (lines[:half] + ["……（省略 %d 行）……" % (total - max_lines)] + lines[total - half:])
    out = []
    for i, ln in enumerate(shown):
        # 行号按原文位置（省略行之后的行号跳号，便于定位）
        no = (i + 1) if (not truncated or i < max_lines // 2) else (total - (len(shown) - i) + 1)
        out.append("%4d | %s" % (no, ln))
    res = dict(base, truncated=truncated, has_more=truncated,
               next_offset=(max_lines // 2 + 1) if truncated else None)
    if truncated:
        res["hint"] = "中段省略未显示；用 offset=%d 起按页续读（每次 max_lines 行）" % (max_lines // 2 + 1)
    res["content"] = "\n".join(out)
    return res


# ─── 全文检索（ws_search 工具面） ───

_SEARCH_MAX_FILES = 2000            # 单次扫描文件数上限（防爆）
_SEARCH_MAX_FILE_BYTES = 1024 * 1024  # 单文件 >1MB 跳过（二进制/巨型产物）


def search(pattern, rel=".", case_sensitive=False, max_results=60):
    """工作区文本搜索：pattern（正则，非法正则按字面量）在 rel 子树逐文件匹配，
    返回 [{file,line,text}]（行内容截 200），max_results 上限 + truncated 标记。
    .snapshots 与隐藏目录跳过；rel 可指子目录或单文件。"""
    if not (pattern or "").strip():
        return {"ok": False, "error": "pattern 必填且非空"}
    flags = 0 if case_sensitive else _re.IGNORECASE
    try:
        rx = _re.compile(pattern, flags)
    except _re.error:
        rx = _re.compile(_re.escape(pattern), flags)
    root = _root()
    base = _resolve(rel) or root
    if not os.path.exists(base):
        return {"ok": False, "error": "路径不存在：%s" % rel}
    try:
        max_results = max(1, int(max_results or 60))
    except (TypeError, ValueError):
        max_results = 60
    if os.path.isfile(base):
        candidates = [base]
    else:
        candidates = []
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = sorted(d for d in dirnames
                                 if not d.startswith(".") and d != SNAP_DIRNAME)
            for fn in sorted(filenames):
                if fn.startswith("."):
                    continue
                candidates.append(os.path.join(dirpath, fn))
                if len(candidates) >= _SEARCH_MAX_FILES:
                    break
            if len(candidates) >= _SEARCH_MAX_FILES:
                break
    matches = []
    truncated = False
    for fp in candidates:
        try:
            if os.path.getsize(fp) > _SEARCH_MAX_FILE_BYTES:
                continue
            with open(fp, encoding="utf-8", errors="replace") as f:
                for no, ln in enumerate(f, 1):
                    if rx.search(ln):
                        matches.append({"file": _rel_of(fp, root), "line": no,
                                        "text": ln.strip()[:200]})
                        if len(matches) >= max_results:
                            truncated = True
                            break
        except Exception:
            continue
        if truncated:
            break
    return {"ok": True, "pattern": pattern, "count": len(matches),
            "matches": matches, "truncated": truncated}


# ─── 写面（写/改/删前自动快照） ───

def _guard_reserved(rel):
    """保留目录守卫：services/ 定义落盘必须走 svc_create/svc_deploy（mid 确认面），
    ws_write/ws_edit/ws_delete 直写会旁路确认链——拒绝并指引（用户手工编辑不受影响，不走沙箱）。"""
    first = (rel or "").strip().replace("\\", "/").split("/")[0]
    return first in ("services",)


def write_file(rel, content, validate_py=None):
    """创建/覆盖写（覆盖已存在文件前自动快照；父目录自动建）。
    validate_py: 可选 .py 静态校验函数（agent 侧传 codecheck.validate；None 不校验）。"""
    if _guard_reserved(rel):
        return {"ok": False, "error": "services/ 为服务定义保留目录：agent 落盘定义请用 svc_create/svc_deploy（走确认链）"}
    if not isinstance(content, str):
        return {"ok": False, "error": "content 必须是字符串"}
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    if len(content) > 512 * 1024:
        return {"ok": False, "error": "单文件超 512KB"}
    if fp.endswith(".py") and validate_py is not None:
        errs = validate_py(content)
        if errs:
            return {"ok": False, "error": "静态校验未通过：%s" % "；".join(errs[:3])}
    root = _root()
    existed = os.path.exists(fp)
    snap = _snapshot(fp, root)
    try:
        os.makedirs(os.path.dirname(fp), exist_ok=True)
        with open(fp, "w", encoding="utf-8") as f:
            f.write(content)
    except Exception as e:
        return {"ok": False, "error": "写入失败: %s" % e}
    out = {"ok": True, "path": _rel_of(fp, root), "created": not existed}
    if snap:
        out["snapshot"] = snap
    return out


def _similar_chunks(content, old_string, max_items=3):
    """G6 编辑失败自愈：锚点找不到时，按 old_string 行数滑窗全文，difflib.get_close_matches
    取最相似的 ≤3 段（带起始行号）——模型照着真实原文一次改对，不再盲试。
    纯 stdlib；超长文件只扫前 4000 行（agent 工作区文件实际都很小，兜底防爆 CPU）。"""
    needle = (old_string or "").rstrip("\n")
    if not needle:
        return []
    lines = content.splitlines()[:4000]
    if not lines:
        return []
    win = max(1, len(old_string.splitlines()))
    chunks = {}  # 片段文本 → 首次出现的起始行号（同文本只留最早一处）
    for i in range(0, max(1, len(lines) - win + 1)):
        chunk = "\n".join(lines[i:i + win])
        if chunk not in chunks:
            chunks[chunk] = i + 1
    out = []
    for c in difflib.get_close_matches(needle, list(chunks.keys()), n=max_items, cutoff=0.5):
        out.append({"line": chunks[c], "text": c[:200]})
    return out


def _occurrence_lines(content, old_string, max_items=5):
    """old_string 各次出现的起始行号（不唯一报错的消歧线索）。"""
    out = []
    start = 0
    while len(out) < max_items:
        pos = content.find(old_string, start)
        if pos < 0:
            break
        out.append(content.count("\n", 0, pos) + 1)
        start = pos + 1
    return out


def anchor_replace(content, old_string, new_string, read_hint="ws_read"):
    """精确锚点替换（ws_edit/patch_script 共用的核心判定，纯函数不落盘）：
    old_string 不存在 → G6 difflib 相似片段反馈（带起始行号）；多次出现 → occurrences+
    各次行号消歧（拒绝歧义改）；恰好一次 → 返回替换后全文。
    返回 {ok:True, content} 或 {ok:False, error[, similar|occurrences,lines]}。"""
    if not old_string:
        return {"ok": False, "error": "old_string 不能为空"}
    if old_string == new_string:
        return {"ok": False, "error": "新旧内容相同，无需修改"}
    n = content.count(old_string)
    if n == 0:
        similar = _similar_chunks(content, old_string)
        err = "未找到要替换的文本（先用 %s 核对原文，注意缩进/空格）" % read_hint
        if similar:
            err += "；最相似的片段：%s" % "；".join(
                "第 %d 行「%s」" % (s["line"], s["text"].replace("\n", "⏎")[:80]) for s in similar)
        out = {"ok": False, "error": err}
        if similar:
            out["similar"] = similar
        return out
    if n > 1:
        occ = _occurrence_lines(content, old_string)
        return {"ok": False, "error": "old_string 出现 %d 次（第 %s 行），不唯一；请扩大上下文再试"
                % (n, "、".join(str(x) for x in occ)),
                "occurrences": n, "lines": occ}
    return {"ok": True, "content": content.replace(old_string, new_string, 1)}


def edit_file(rel, old_string, new_string):
    """精确字符串替换：判定逻辑走 anchor_replace（G6 相似片段/唯一性消歧）；改前自动快照。"""
    if _guard_reserved(rel):
        return {"ok": False, "error": "services/ 为服务定义保留目录：agent 改定义请用 svc_create/svc_deploy（走确认链）"}
    if not old_string:
        return {"ok": False, "error": "old_string 不能为空"}
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    if not os.path.isfile(fp):
        return {"ok": False, "error": "文件不存在：%s（要新建用 ws_write）" % rel}
    try:
        with open(fp, encoding="utf-8") as f:
            content = f.read()
    except Exception as e:
        return {"ok": False, "error": "读取失败: %s" % e}
    r = anchor_replace(content, old_string, new_string)
    if not r["ok"]:
        return r
    root = _root()
    snap = _snapshot(fp, root)
    try:
        with open(fp, "w", encoding="utf-8") as f:
            f.write(r["content"])
    except Exception as e:
        return {"ok": False, "error": "写入失败: %s" % e}
    out = {"ok": True, "path": _rel_of(fp, root)}
    if snap:
        out["snapshot"] = snap
    return out


def delete_path(rel):
    """删文件/空目录（删文件前快照；目录非空拒绝——不提供递归删除，防误删）。"""
    if _guard_reserved(rel):
        return {"ok": False, "error": "services/ 为服务定义保留目录：agent 删定义请用 svc_remove（走确认链）"}
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    if not os.path.exists(fp):
        return {"ok": False, "error": "不存在：%s" % rel}
    root = _root()
    try:
        if os.path.isfile(fp) or os.path.islink(fp):
            snap = _snapshot(fp, root)
            os.remove(fp)
            out = {"ok": True, "path": _rel_of(fp, root)}
            if snap:
                out["snapshot"] = snap
            return out
        # 目录：只删空目录
        os.rmdir(fp)
        return {"ok": True, "path": _rel_of(fp, root)}
    except OSError as e:
        return {"ok": False, "error": "删除失败：%s（目录非空不提供递归删除，请逐文件删）" % e}
    except Exception as e:
        return {"ok": False, "error": "删除失败: %s" % e}


# ─── 快照历史 / 回滚 ───

def history(rel):
    """某文件的快照清单（新→旧）。"""
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    root = _root()
    rp = _rel_of(fp, root)
    pairs = _history_pairs(root, rp)
    snap_root = os.path.join(root, SNAP_DIRNAME)
    items = [{"ts": ts,
              "size": os.path.getsize(os.path.join(snap_root, ts, rp))} for ts in pairs]
    return {"ok": True, "path": rp, "count": len(items), "snapshots": items}


def restore(rel, ts):
    """回滚到指定快照（回滚前对当前内容再快照一份——回滚本身也可被回滚）。"""
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    root = _root()
    rp = _rel_of(fp, root)
    src = os.path.join(root, SNAP_DIRNAME, (ts or "").strip(), rp)
    if not os.path.isfile(src):
        return {"ok": False, "error": "快照不存在：%s @ %s（先用 ws_history 看清单）" % (rp, ts)}
    snap = _snapshot(fp, root)
    try:
        os.makedirs(os.path.dirname(fp), exist_ok=True)
        shutil.copy2(src, fp)
    except Exception as e:
        return {"ok": False, "error": "回滚失败: %s" % e}
    out = {"ok": True, "path": rp, "restored_from": ts}
    if snap:
        out["snapshot"] = snap   # 回滚前现场也留了快照
    return out


# ─── 运行闭环 ───

def _agent_api():
    """bridge.agent（Room 面）。调用方向：Python → Kotlin。"""
    from pyassist import _bridge
    return _bridge.get_bridge().agent


def _start_run_log(name):
    """run_logs 记账（best-effort：桥不可用返回 None，不影响执行）。"""
    try:
        return int(json.loads(_agent_api().startRunLog(name or "工作区试跑")).get("logId") or 0) or None
    except Exception:
        return None


def _finish_run_log(log_id, status, output):
    """run_logs 收尾（best-effort）。"""
    if not log_id:
        return
    try:
        _agent_api().finishRunLog(int(log_id), status, (output or "")[-8000:])
    except Exception:
        pass


def run_file(rel, params=None):
    """运行工作区 .py/.js 文件，返回 {ok, status, output（尾部截断）, logId}。
    .py：同进程 runner 内联执行（与 agent run_script 工具同通路），stdout/stderr 捕获，
         另经桥记一条 run_logs（scriptId=0 / AGENT_WS）——试跑在日志页可见。
    .js：桥 AgentApi.runJsFile → JsRunner 无头引擎（Kotlin 侧同款记账）。
    已知取舍：redirect_stdout 是进程级的，并发在跑的其他脚本输出会串进 buffer（罕见、无害）。"""
    fp = _resolve(rel)
    if fp is None:
        return {"ok": False, "error": "非法路径（沙箱越界拒绝）"}
    if not os.path.isfile(fp):
        return {"ok": False, "error": "文件不存在：%s" % rel}
    p = {str(k): str(v) for k, v in (params or {}).items()}
    p["trigger"] = "agent_ws"
    if fp.endswith(".js"):
        try:
            r = json.loads(_agent_api().runJsFile(fp, json.dumps(p, ensure_ascii=False)))
        except Exception as e:
            return {"ok": False, "error": "JS 执行通道异常: %s" % e}
        raw = (r.get("output") or "")
        res = {"ok": r.get("status") == "SUCCESS", "status": r.get("status") or "FAILED",
               "output": raw[-1500:] or "（无输出）",
               "logId": r.get("logId"), "error": r.get("error") or ""}
        if len(raw) > 1500:
            res["truncated"] = True
            res["note"] = "输出已截断：只留尾部 1500 字符（完整输出见日志页本次试跑记录）"
        return res
    if not fp.endswith(".py"):
        return {"ok": False, "error": "限 .py/.js 文件"}
    import runner
    log_id = _start_run_log(os.path.basename(rel))
    buf = io.StringIO()
    ok, err = False, ""
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            ok, err = runner.run_script(fp, json.dumps(p, ensure_ascii=False), 0)
    except Exception as e:
        err = "执行异常: %s" % e
    out = (buf.getvalue() + ("\n" + err if err else "")).strip()
    status = "SUCCESS" if ok else "FAILED"
    _finish_run_log(log_id, status, out)
    res = {"ok": bool(ok), "status": status, "output": out[-1500:] or "（无输出）",
           "logId": log_id, "error": err or ""}
    if len(out) > 1500:
        res["truncated"] = True
        res["note"] = "输出已截断：只留尾部 1500 字符（完整输出见日志页本次试跑记录，logId=%s）" % log_id
    return res
