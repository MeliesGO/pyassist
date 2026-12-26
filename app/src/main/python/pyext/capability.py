# pyext/capability.py —— 统一能力注册表（第一波：数据层+检索；第二波：统一资源 URI 层）。
# 调用方向：Python 内部（agent 工具 capability_search / ur_resolve / system 组索引注入），
# 无外部网络出口（MCP 摘要复用 mcpc）。
#
# 背景：能力面爆炸（内置工具组/核心工具/MCP 服务/暴露脚本/WebApp/工作流/面板/触发器/常驻服务/
# 记忆空间/远程设备），需要一张统一表支撑 agent 的按需检索（capability_search）与用户侧目录 UI
# （main() 走 internal:capability 通道供 Kotlin 工具页拉取）。
# 数据源全部复用既有通道，不新造：
# - G2 领域组 / 核心常驻工具 → agent._TOOL_GROUPS / agent._CORE_TOOLS / agent.TOOLS（延迟导入防循环）
# - 外部 MCP 服务 → pyext.mcpc.servers + mcpc.tools（tools/list 摘要）
# - 暴露脚本/WebApp/工作流/面板/触发器/服务/记忆空间/远程设备 → agent._ti_* 同名工具的桥通道
#
# 条目统一为 {id, kind, uri, name, desc, schema?, invoke_hint}；kind ∈ 12 类（见 _FAMILY_LABEL）。
# v2 统一资源层：uri = pyres://<kind>/<key>（稳定寻址）；resolve(uri) 一跳换「调用指引」
# （tool+args 或 open 深链）——**只指引不执行**（模型照常走工具调用与五道闸，UR 不做旁路）；
# UR 是投影不是真相源：条目可随时由 collect() 全量重建。
#
# collect() 带 60s TTL 进程内缓存：服务能力会变（MCP 上下线/脚本增删），但同一任务不用每轮重拉。
# 新鲜度双保险：TTL 之外按工作区指纹（scripts/webapps 目录 + mcp_servers.json mtime/条目数）
# 自失效——agent 本任务刚 create_script/create_webapp，下一次 capability_search 立即可见；
# 另有 invalidate() 显式出口。采集在锁外进行（MCP 族 ThreadPoolExecutor 并发，3s/服务），
# 锁只护缓存读检查与原子换引用——重建期间其他调用方吃旧缓存不阻塞。

import json
import os
import re
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor

from . import mcpc, workspace

TTL_S = 60                 # collect 结果进程内缓存时长（秒）
_MCP_TOOLS_TIMEOUT = 3     # collect 拉单服务 tools/list 的超时（MCP 族并发采集，单服务超时收紧；
                           # 摘要视图，冷启动重试与长超时留给 mcpc.agent_tools 缓存冷路径）

_CACHE = {"ts": 0.0, "entries": None, "fp": None}
_lock = threading.Lock()   # 只护 _CACHE 读检查与原子换引用；采集在锁外（重建不阻塞读旧缓存）

_WORD_RE = re.compile(r"[a-z0-9_]+")
_CJK_RE = re.compile(r"[一-鿿]")  # U+4E00–U+9FFF
_URI_RE = re.compile(r"^pyres://([a-z_]+)/(.+)$")

# 统一资源 URI（pyres://<kind>/<key>）：kind 段 = 条目 kind 的词表，仅 group/tool 是缩写别名
_URI_SCHEME = "pyres://"
_URI_RE = re.compile("^" + re.escape(_URI_SCHEME) + r"([a-z_]+)/(.+)$")
_URI_KIND = {"group": "builtin_group", "tool": "builtin_tool", "mcp_service": "mcp_service",
             "script": "script", "webapp": "webapp", "workflow": "workflow", "panel": "panel",
             "trigger": "trigger", "service": "service", "memory_space": "memory_space",
             "device": "device", "watch": "watch"}

# 检索排序同分时的 kind 优先级（组优先：模型拿到组就能展开一片能力）
_KIND_ORDER = {"builtin_group": 0, "builtin_tool": 1, "mcp_service": 2, "script": 3, "webapp": 4,
               "workflow": 5, "panel": 6, "trigger": 7, "service": 8, "memory_space": 9, "device": 10,
               "watch": 11}


def groups_index_text(groups=None):
    """领域组一行式索引（组名+中文别名+一句话+成员），注入 system 提示让模型知道有什么可展开。
    groups 缺省取 agent._TOOL_GROUPS（延迟导入：agent 顶层 import 本模块，防循环）；
    组名后恒挂中文别名（agent._GROUP_CN_ALIAS）；末尾恒挂 mcp 虚拟组行（成员是动态 mcp__ 前缀
    外部工具，不入 _TOOL_GROUPS 静态组——见 agent._MCP_GROUP_INDEX_LINE）。"""
    from . import agent   # 延迟导入防循环（调用方 agent.run 每任务注入一次）
    if groups is None:
        groups = agent._TOOL_GROUPS
    lines = ["- %s（%s）：%s（%s）" % (name, "/".join(agent._GROUP_CN_ALIAS.get(name, ())), desc,
                                     "、".join(members))
             for name, (desc, members) in groups.items()]
    lines.append(agent._MCP_GROUP_INDEX_LINE)
    return "\n".join(lines)


def _default_sources():
    """真实数据源通道（全部复用 agent/mcpc 既有函数；测试用 collect(_src=...) 注入替代）。"""
    from . import agent  # 延迟导入防循环

    def _core_tools():
        core = set(agent._CORE_TOOLS)
        return [t for t in agent.TOOLS if t["function"]["name"] in core]

    return {
        "groups": lambda: agent._TOOL_GROUPS,
        "core_tools": _core_tools,
        "mcp_servers": lambda: mcpc.servers(enabled_only=True),
        "mcp_tools": lambda srv: mcpc.tools(srv, timeout=_MCP_TOOLS_TIMEOUT),
        "scripts": lambda: agent._ti_list_scripts({}),
        "webapps": lambda: agent._ti_list_webapps({}),
        "workflows": lambda: agent._ti_list_workflows({}),
        "panels": lambda: agent._ti_list_panels({}),
        "triggers": lambda: agent._ti_list_triggers({}),
        "watches": lambda: agent._ti_watch_list({}),
        "services": lambda: agent._ti_svc_list({}),
        "spaces": lambda: agent._ti_vdb_list_spaces({}),
        "devices": lambda: agent._ti_list_devices({}),
    }


# 族标签（采集失败占位条目用）
_FAMILY_LABEL = {"builtin_group": "内置工具组", "builtin_tool": "核心工具",
                 "mcp_service": "外部 MCP 服务", "script": "暴露脚本", "webapp": "WebApp",
                 "workflow": "工作流", "panel": "面板", "trigger": "触发器",
                 "service": "常驻服务", "memory_space": "记忆空间", "device": "远程设备",
                 "watch": "Watch 观察"}


def _section(entries, kind, src, key, builder):
    """采一族条目：单族失败留痕 + 落「本族采集失败」占位条目（与 MCP 不可达口径统一：
    能力表如实反映该族缺席原因，不静默缺失），不影响其他族（pyext 惯例：降级不抛）。"""
    try:
        resp = src[key]()
        if isinstance(resp, dict) and resp.get("ok") is False:
            # 桥面 errorJson（DB/桥故障）不抛但也不带数据键——按缺席口径落占位，不静默缺失
            raise ValueError(resp.get("error") or "桥返回失败")
        builder(entries, resp)
    except Exception as e:
        # stderr：stdout 是 main() 的单行 JSON 数据通道（Kotlin 按行扫描），日志不进数据面
        print("[capability] 采集 %s 失败（跳过该族）: %s" % (kind, e), file=sys.stderr)
        entries.append({"id": "error:%s" % kind, "kind": kind,
                        "name": "（%s采集失败）" % _FAMILY_LABEL.get(kind, kind),
                        "desc": "本族采集失败：%s" % e,
                        "invoke_hint": "该族能力本次未编入索引；修复数据源后等缓存过期或调 invalidate() 重采"})


def _build_entries(src):
    """从数据源通道采全部条目（src 为 _default_sources() 同形 dict）。"""
    entries = []

    def _groups(out, groups):
        for name, (desc, members) in (groups or {}).items():
            out.append({"id": "group:%s" % name, "kind": "builtin_group", "uri": "pyres://group/%s" % name,
                        "name": name,
                        "desc": "%s（成员：%s）" % (desc, "、".join(members)),
                        "invoke_hint": "调 enable_tools(groups=[\"%s\"]) 展开该组，之后直接调组内工具" % name})
    _section(entries, "builtin_group", src, "groups", _groups)

    def _tools(out, tools):
        for t in tools or []:
            fn = t.get("function") or {}
            name = fn.get("name") or ""
            if not name:
                continue
            out.append({"id": "tool:%s" % name, "kind": "builtin_tool", "uri": "pyres://tool/%s" % name,
                        "name": name,
                        "desc": fn.get("description") or "",
                        "schema": fn.get("parameters"),
                        "invoke_hint": "直接调 %s(...)（核心常驻工具，已在每轮工具表里）" % name})
    _section(entries, "builtin_tool", src, "core_tools", _tools)

    def _mcp(out, servers):
        srvs = [s for s in (servers or []) if (s.get("name") or s.get("url"))]
        if not srvs:
            return

        def _fetch(srv):
            # 单服务异常归一为「不可达」结果（与 mcpc.tools 失败返回同形）：
            # 一个服务炸不拖垮整族，条目落不可达占位
            try:
                return src["mcp_tools"](srv) or {}
            except Exception as e:
                return {"ok": False, "error": "%s" % e}

        # 并发采集（ThreadPoolExecutor）：N 个掉线服务从串行 N×超时 降到 ~1×超时；
        # pool.map 保序——条目顺序=注册表配置顺序，不随完成先后漂
        if len(srvs) > 1:
            with ThreadPoolExecutor(max_workers=min(8, len(srvs))) as pool:
                results = list(pool.map(_fetch, srvs))
        else:
            results = [_fetch(s) for s in srvs]
        for srv, r in zip(srvs, results):
            sname = srv.get("name") or srv.get("url") or ""
            tool_names = [t.get("name") for t in (r.get("tools") or []) if t.get("name")] if r.get("ok") else []
            if r.get("ok"):
                desc = "外部 MCP 服务（工具：%s）" % ("、".join(tool_names) or "无")
                hint = ("先 enable_tools(groups=[\"mcp:%s\"]) 展开该服务（或 groups=[\"mcp\"] 展开全部外部工具），"
                        "之后直接调 mcp__%s__<工具名>" % (mcpc._clean(sname), mcpc._clean(sname))
                        if tool_names else "该服务暂无工具")
            else:
                desc = "外部 MCP 服务（当前不可达：%s）" % (r.get("error") or "未知原因")
                hint = "服务当前不可达；恢复后其工具以 mcp__%s__ 前缀并入（需 enable_tools 展开 mcp 组）" % mcpc._clean(sname)
            out.append({"id": "mcp:%s" % sname, "kind": "mcp_service",
                        "uri": "pyres://mcp_service/%s" % sname, "name": sname,
                        "desc": desc, "invoke_hint": hint})
    _section(entries, "mcp_service", src, "mcp_servers", _mcp)

    def _scripts(out, resp):
        for s in (resp or {}).get("scripts") or []:
            expose = (s.get("exposeName") or "").strip()
            if not expose:
                continue
            out.append({"id": "script:%s" % s.get("id"), "kind": "script",
                        "uri": "pyres://script/%s" % s.get("id"), "name": expose,
                        "desc": "暴露脚本「%s」：%s" % (s.get("name"), s.get("description") or "（无描述）"),
                        "invoke_hint": "run_script(id=%s)（有 params 声明按声明填参）" % s.get("id")})
    _section(entries, "script", src, "scripts", _scripts)

    def _webapps(out, resp):
        for w in (resp or {}).get("apps") or []:
            appid = w.get("appId") or ""
            if not appid:
                continue
            out.append({"id": "webapp:%s" % appid, "kind": "webapp",
                        "uri": "pyres://webapp/%s" % appid,
                        "name": w.get("name") or appid,
                        "desc": "WebApp 应用（appId=%s，%d 个文件）" % (appid, len(w.get("files") or [])),
                        "invoke_hint": "深链打开：pyassist://webapp/%s" % appid})
    _section(entries, "webapp", src, "webapps", _webapps)

    def _workflows(out, resp):
        for w in (resp or {}).get("workflows") or []:
            wid = w.get("id")
            if not wid:
                continue
            out.append({"id": "workflow:%s" % wid, "kind": "workflow",
                        "uri": "pyres://workflow/%s" % wid, "name": w.get("name") or ("工作流 %s" % wid),
                        "desc": "工作流「%s」：%s" % (w.get("name"), w.get("description") or "（无描述）"),
                        "invoke_hint": "run_workflow(id=%s)（同步等待结束拿结果摘要）" % wid})
    _section(entries, "workflow", src, "workflows", _workflows)

    def _panels(out, resp):
        for p in (resp or {}).get("panels") or []:
            pname = p.get("name") or ""
            if not pname:
                continue
            out.append({"id": "panel:%s" % pname, "kind": "panel",
                        "uri": "pyres://panel/%s" % pname, "name": pname,
                        "desc": "控制面板「%s」（目录名即身份）" % pname,
                        "invoke_hint": "用户在面板页打开；agent 用 get_panel_state/set_panel_state(name=\"%s\") 读写状态" % pname})
    _section(entries, "panel", src, "panels", _panels)

    def _triggers(out, resp):
        for t in (resp or {}).get("triggers") or []:
            tid = t.get("id")
            if not tid:
                continue
            state = "启用" if t.get("enabled") else "停用"
            out.append({"id": "trigger:%s" % tid, "kind": "trigger",
                        "uri": "pyres://trigger/%s" % tid,
                        "name": t.get("name") or ("触发器 %s" % tid),
                        "desc": "%s触发器（%s → %s）" % (state, t.get("type"),
                                                        t.get("name") or t.get("scriptId")),
                        "invoke_hint": "toggle_trigger(id=%s) 启/停；手动执行目标走深链 pyassist://run/%s" % (tid, t.get("scriptId"))})
    _section(entries, "trigger", src, "triggers", _triggers)

    def _watches(out, resp):
        for w in (resp or {}).get("watches") or []:
            wid = w.get("id")
            if not wid:
                continue
            state = "监控中" if w.get("enabled") else "已暂停"
            cfg = w.get("config") or {}
            if isinstance(cfg, str):
                continue  # config 损坏的行不编入索引（原串已在 evidence 链路可见）
            out.append({"id": "watch:%s" % wid, "kind": "watch",
                        "uri": "pyres://watch/%s" % wid,
                        "name": w.get("name") or ("Watch %s" % wid),
                        "desc": "%s Watch「%s」（%s，最近判定：%s）" % (
                            state, w.get("name"), w.get("resource"),
                            (w.get("evidence") or "暂无")[:80]),
                        "invoke_hint": "watch_toggle(id=%s) 启/停；命中历史看 evidence 或让用户开 Watch 页" % wid})
    _section(entries, "watch", src, "watches", _watches)

    def _services(out, resp):
        for s in (resp or {}).get("services") or []:
            sname = s.get("name") or ""
            if not sname:
                continue
            out.append({"id": "service:%s" % sname, "kind": "service",
                        "uri": "pyres://service/%s" % sname, "name": sname,
                        "desc": "常驻服务「%s」（状态：%s）" % (sname, s.get("status") or "未知"),
                        "invoke_hint": "svc_status(name=\"%s\") 查详情；svc_start/svc_stop(name=\"%s\") 启停" % (sname, sname)})
    _section(entries, "service", src, "services", _services)

    def _spaces(out, resp):
        for sp in (resp or {}).get("spaces") or []:
            sname = sp if isinstance(sp, str) else (sp.get("name") or "")
            if not sname:
                continue
            out.append({"id": "memory_space:%s" % sname, "kind": "memory_space",
                        "uri": "pyres://memory_space/%s" % sname, "name": sname,
                        "desc": "向量记忆空间「%s」" % sname,
                        "invoke_hint": "vdb_search(query=…, space=\"%s\") 语义检索；vdb_save(space=\"%s\") 写入" % (sname, sname)})
    _section(entries, "memory_space", src, "spaces", _spaces)

    def _devices(out, resp):
        for d in (resp or {}).get("devices") or []:
            dname = d.get("name") if isinstance(d, dict) else str(d)
            if not dname:
                continue
            out.append({"id": "device:%s" % dname, "kind": "device",
                        "uri": "pyres://device/%s" % dname, "name": dname,
                        "desc": "远程设备「%s」" % dname,
                        "invoke_hint": "device_capabilities(name=\"%s\") 查对端暴露能力；call_device(name=\"%s\", key=…) 调用" % (dname, dname)})
    _section(entries, "device", src, "devices", _devices)

    return entries


def _ws_fingerprint():
    """工作区能力面指纹（G2 新鲜度：create_script/create_webapp/MCP 注册表变更后 TTL 内也重采）。
    目录 = (mtime_ns, 条目数)——条目数兜 1s 粒度文件系统（sdcard）同秒增删；文件 = mtime_ns；
    缺失 = None。只抓能力索引依赖的面：scripts/webapps 两族目录（新根 + 旧位置合并扫描源）
    + MCP 注册表。纯内容/元数据改动（描述、exposeName，不落这几个目录项）不在指纹内，仍靠 TTL 兜底。
    每次 collect 现算（几次 stat + listdir，微秒级），命中路径也付这点价换新鲜度。"""
    root = workspace.ws_root()
    home = os.environ.get("HOME", ".")
    probes = (
        ("d", os.path.join(root, "scripts")),
        ("d", os.path.join(root, "webapps")),
        ("f", os.path.join(root, "mcp_servers.json")),
        ("d", os.path.join(home, "scripts")),    # 旧格式脚本目录（只读兼容位）
        ("d", os.path.join(home, "webapps")),    # 旧位置 webapps（合并扫描源）
    )
    fp = []
    for kind, p in probes:
        try:
            st = os.stat(p)
            if kind == "d":
                fp.append((st.st_mtime_ns, len(os.listdir(p))))
            else:
                fp.append(st.st_mtime_ns)
        except OSError:
            fp.append(None)
    return tuple(fp)


def invalidate():
    """失效 collect 缓存（显式出口）：能力面变更（建脚本/WebApp/改 MCP 注册表）后立即可见，
    不等 TTL 也不靠指纹自检。线程安全。"""
    with _lock:
        _CACHE.update(ts=0.0, entries=None, fp=None)


def collect(refresh=False, _src=None):
    """统一能力条目列表 [{id, kind, uri, name, desc, schema?, invoke_hint}]。
    60s TTL 进程内缓存（refresh=True 强制重采）；TTL 内工作区指纹（_ws_fingerprint）变化也重采。
    锁只护缓存读检查与换引用，采集在锁外——重建期间并发调用方吃旧缓存不阻塞；
    并发双miss 可能各建一遍，最后换入者赢（幂等无害）。_src 仅测试注入数据源用（直连不缓存）。"""
    if _src is not None:
        return _build_entries(_src)
    fp = _ws_fingerprint()
    with _lock:
        if (not refresh and _CACHE["entries"] is not None
                and time.time() - _CACHE["ts"] < TTL_S and _CACHE["fp"] == fp):
            return _CACHE["entries"]
    entries = _build_entries(_default_sources())
    with _lock:
        _CACHE["entries"] = entries
        _CACHE["ts"] = time.time()
        _CACHE["fp"] = fp
    return entries


def main():
    """internal:capability 通道入口（Kotlin ExecutionBus → runner.run_internal → 本函数）：
    collect() 结果单行 JSON 打 stdout（工具页「能力目录」拉取；60s TTL 缓存语义沿用，重开页面 TTL 内复用）。
    单行是契约——Kotlin 侧按行扫描取最后一条 '[' 开头的行解析。"""
    print(json.dumps(collect(), ensure_ascii=False), flush=True)


def _tokens(text):
    """轻量分词：拉丁词 + CJK 单字与二元组（零依赖替代 jieba，中英文查询都覆盖）。"""
    t = (text or "").lower()
    toks = set(_WORD_RE.findall(t))
    cjk = _CJK_RE.findall(t)
    toks.update(cjk)
    toks.update(a + b for a, b in zip(cjk, cjk[1:]))
    return toks


def _score(query, qtoks, entry):
    """单条打分：整串命中 name/desc 加权，分词与 name/desc 重叠累加；0 = 不相关。"""
    name = (entry.get("name") or "")
    desc = (entry.get("desc") or "")
    score = 0
    if query and query in name.lower():
        score += 8
    if query and query in desc.lower():
        score += 4
    ntoks = _tokens(name)
    dtoks = _tokens(desc)
    for tk in qtoks:
        if tk in ntoks:
            score += 3
        elif tk in dtoks:
            score += 1
    return score


def search(query, limit=8, _entries=None):
    """轻量能力检索：query 与 name+desc 子串/分词重叠打分，返回降序前 limit 条（含 invoke_hint）。
    _entries 仅测试注入用；缺省走 collect()（带 TTL 缓存）。"""
    q = (query or "").strip().lower()
    if not q:
        return []
    try:
        limit = max(1, int(limit))
    except (TypeError, ValueError):
        limit = 8
    entries = _entries if _entries is not None else collect()
    qtoks = _tokens(q)
    scored = [(_score(q, qtoks, e), e) for e in entries]
    scored = [se for se in scored if se[0] > 0]
    scored.sort(key=lambda se: (-se[0], _KIND_ORDER.get(se[1].get("kind"), 9), se[1].get("id") or ""))
    return [e for _s, e in scored[:limit]]


def search_result_json(query, limit=8, max_chars=1500):
    """capability_search 工具结果：{ok, query, count, results}，超 max_chars 逐条裁剪（至少留首条）。"""
    hits = search(query, limit=limit)
    out = {"ok": True, "query": (query or "").strip(), "count": len(hits), "results": hits}
    while len(json.dumps(out, ensure_ascii=False)) > max_chars and len(hits) > 1:
        hits.pop()
        out["results"] = hits
        out["count"] = len(hits)
        out["truncated"] = True
    if not hits:
        out["hint"] = "无匹配条目；换个关键词试试（组名/工具名/服务名/脚本别名/应用名）"
    return out


# ─── v2 统一资源寻址（resolve：pyres:// → 调用指引；只指引不执行，闸门语义不变） ───

# kind → resolve 的 action 构造（entry 为命中的目录条目）
_ACTIONS = {
    "builtin_group": lambda e: {"tool": "enable_tools", "args": {"groups": [e["name"]]}},
    "builtin_tool": lambda e: {"tool": e["name"], "args_hint": "按 capability_search 返回的 schema 填参"},
    "script": lambda e: {"tool": "run_script", "args": {"id": e["id"].split(":", 1)[1]}},
    "workflow": lambda e: {"tool": "run_workflow", "args": {"id": int(e["id"].split(":", 1)[1])}},
    "webapp": lambda e: {"open": "pyassist://webapp/%s" % e["id"].split(":", 1)[1]},
    "panel": lambda e: {"tool": "get_panel_state",
                        "args": {"name": e["name"]},
                        "note": "set_panel_state 写状态；面板 UI 用户在面板页打开"},
    "trigger": lambda e: {"tool": "toggle_trigger",
                          "args": {"id": int(e["id"].split(":", 1)[1])},
                          "note": "触发器是启停不是一次性执行；手动跑目标用深链 pyassist://run/<目标id>"},
    "watch": lambda e: {"tool": "watch_toggle",
                        "args": {"id": int(e["id"].split(":", 1)[1])},
                        "note": "Watch 是启停不是一次性执行；建新的用 watch_create，判定历史看 evidence"},
    "service": lambda e: {"tool": "svc_status", "args": {"name": e["name"]},
                          "note": "svc_start/svc_stop 同参启停"},
    "memory_space": lambda e: {"tool": "vdb_search", "args": {"space": e["name"], "query": "（必填）"}},
    "device": lambda e: {"tool": "device_capabilities", "args": {"name": e["name"]},
                         "note": "call_device(name, key, params) 调用对端暴露脚本"},
    "mcp_service": lambda e: {"tool": "enable_tools",
                              "args": {"groups": ["mcp:%s" % e["name"]]},
                              "note": "展开后调 mcp__<服务名>__<工具名>"},
}


def resolve(uri, _entries=None):
    """统一资源寻址：pyres://<kind>/<key> → {ok, uri, kind, name, desc, action}。
    action 是「调用指引」（tool+args / open 深链 / note）——由调用方照常发起工具调用（过五道闸），
    本函数绝不直接执行。key 匹配顺序：条目 uri 精确 → 同 kind 下 id 段/name 匹配（脚本可按
    id 或暴露名寻址）。未命中返回 ok=False + 相近条目建议（同 kind 优先）。
    _entries 仅测试注入用；缺省走 collect()（带 TTL 缓存）。"""
    m = _URI_RE.match((uri or "").strip())
    if not m:
        return {"ok": False, "error": "uri 形态非法（应为 pyres://<kind>/<key>）: %s" % uri}
    kind, key = m.group(1), m.group(2).strip()
    entries = _entries if _entries is not None else collect()
    full = "%s/%s" % (kind, key)
    hit = next((e for e in entries if e.get("kind") in _ACTIONS and (e.get("uri") or "") == full), None)
    if hit is None:
        # 宽松别名：URI kind 段映射到条目 kind 后，按 id 的 key 段或 name 匹配（脚本可按暴露名寻址）
        ekind = _URI_KIND.get(kind)
        if ekind and key:
            hit = next((e for e in entries if e.get("kind") == ekind and
                        ((e.get("id") or "").split(":", 1)[-1] == key or e.get("name") == key)), None)
    if hit is None:
        near = [e.get("uri") for e in entries
                if e.get("kind") == kind and e.get("uri")][:5]
        out = {"ok": False, "error": "资源不存在: %s" % uri}
        if near:
            out["suggestions"] = near
        return out
    act = _ACTIONS[hit["kind"]](hit)
    return {"ok": True, "uri": hit.get("uri"), "kind": hit["kind"], "name": hit.get("name"),
            "desc": hit.get("desc"), "action": act}
