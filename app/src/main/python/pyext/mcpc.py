# pyext/mcpc.py —— MCP 客户端（AI 浪潮 G1）：从脚本/Agent 调外部 MCP 服务（Streamable HTTP）。
# 调用方向：Python → 外部 MCP server（HTTP JSON-RPC 2.0 单消息 POST）。
#
# 与 webide/McpServer.kt（本机 MCP 服务端）对偶的客户端子集：initialize / notifications/initialized /
# tools/list / tools/call。注册表 workspace/mcp_servers.json 由设置页「互联 → MCP 客户端」维护；
# 也可显式传 {"url":..,"token":..} 绕过注册表（主机测试用 PYASSIST_MCPC_SERVERS 注入注册表路径）。
#
# 兼容要点：
# - Accept 双类型（application/json + text/event-stream），SSE 响应逐 data: 行取匹配 id 的消息
# - 握手后回带 MCP-Protocol-Version 与 Mcp-Session-Id（2025-06-18 起严格服务端要求）
# - 同 url 进程内只握手一次（_sessions 缓存）
# 失败一律返回 {"ok": False, "error": ...}（pyext 惯例：降级不抛异常）。

import itertools
import json
import os
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

SERVERS_FILE = "mcp_servers.json"      # 相对 workspace（bootstrap 已 chdir）
_ENV_PATH = "PYASSIST_MCPC_SERVERS"    # 主机测试注入注册表路径

CALL_TIMEOUT = 60        # tools/call 默认超时（秒）
LIST_TIMEOUT = 15        # initialize / tools/list / ping
PROTOCOL_VERSION = "2025-11-25"        # 与 McpServer.kt 支持表同步
_CLIENT_INFO = {"name": "pyassist-mcpc", "version": "1.0"}

_ids = itertools.count(1)
_sessions = {}           # url → {"session_id": str|None, "version": str}（已握手缓存）
_session_locks = {}      # url → Lock（同 url 握手串行、不同 url 并发——agent_tools 并发化的前提）
_lock = threading.Lock()


def _registry_path():
    return os.environ.get(_ENV_PATH) or SERVERS_FILE


def servers(enabled_only=False):
    """注册表 MCP 服务清单（[{"name","url","token","enabled"}]）；文件缺失/损坏返回 []。"""
    try:
        with open(_registry_path(), "r", encoding="utf-8") as f:
            data = json.load(f)
        items = [s for s in data if isinstance(s, dict) and s.get("url")]
        if enabled_only:
            items = [s for s in items if s.get("enabled", True)]
        return items
    except Exception:
        return []


def _resolve(server):
    """server 参数归一：dict 直接用；str 先按注册表名查、再按裸 URL 兜。None=查无此服务。"""
    if isinstance(server, dict):
        return server if server.get("url") else None
    q = (server or "").strip()
    if not q:
        return None
    for s in servers():
        if s.get("name") == q:
            return s
    if q.startswith("http://") or q.startswith("https://"):
        return {"name": q, "url": q, "token": ""}
    return None


def _http_err_text(e):
    """HTTPError → 可读错误文本：读 body，JSON-RPC error.message 优先（结构化错误能到模型），
    否则状态码 + 截断正文。body 只能消费一次，此处读完即弃。"""
    try:
        raw = e.read().decode("utf-8", errors="replace")
    except Exception:
        raw = ""
    msg = ""
    try:
        data = json.loads(raw)
        err = data.get("error") if isinstance(data, dict) else None
        if isinstance(err, dict):
            msg = str(err.get("message") or "")
    except Exception:
        pass
    if msg:
        return "HTTP %s: %s" % (e.code, msg)
    return "HTTP %s: %s" % (e.code, (raw or str(e.reason or ""))[:200])


def _stale_session_err(code, text):
    """会话失效类错误判定（HTTP 404 / JSON-RPC -32002 / not initialized / session 字样）。
    命中 → 作废缓存会话重新握手后重放一次。业务错误里偶现 "session" 字样的误判代价
    只是多握一次手后原样报错，可接受。"""
    if code in (404, -32002):
        return True
    t = (text or "").lower()
    return "not initialized" in t or "session" in t


def _rehandshake_replay(srv, payload, timeout, want_response):
    """会话失效自愈：作废缓存会话 → 重新 initialize → 原样重放一次
    （重放走 _post(_retried=True)，绝不再触发第二次重放——防循环）。"""
    url = srv["url"]
    with _lock:
        _sessions.pop(url, None)
    print("[mcpc] 会话失效（%s），重新握手后重放一次：%s" % (url, payload.get("method")))
    _handshake(srv, LIST_TIMEOUT)
    return _post(srv, payload, timeout, want_response, _retried=True)


def _read_sse(resp, want_id, timeout):
    """SSE 流逐 data: 行取匹配 id 的响应（中间通知/keepalive 注释行跳过）。
    总 deadline = 调用超时值：每行读后检查总时长，keepalive 行不续命——
    服务只发心跳不给响应时在 timeout 内报错，不再无限挂读。"""
    deadline = time.monotonic() + timeout
    for raw in resp:
        line = raw.decode("utf-8", errors="ignore").strip()
        if line.startswith("data:"):
            try:
                msg = json.loads(line[5:].strip())
            except Exception:
                msg = None
            if isinstance(msg, dict) and msg.get("id") == want_id:
                return msg
        if time.monotonic() > deadline:
            raise RuntimeError("SSE 响应超时（总时长 %ds，keepalive 不续命）：服务未在时限内返回响应" % timeout)
    return None


def _post(srv, payload, timeout, want_response=True, _retried=False):
    """POST 一条 JSON-RPC，返回 (响应dict|None, session_id|None)。异常抛给调用方统一兜。
    HTTPError 读 body 提取 JSON-RPC error message；会话失效类错误（404/-32002/
    not initialized/session）→ _sessions 作废重新握手后重放一次（仅一次，_retried 防循环）。"""
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json",
               "Accept": "application/json, text/event-stream"}
    token = (srv.get("token") or "").strip()
    if token:
        headers["Authorization"] = "Bearer " + token
    sess = _sessions.get(srv["url"])
    if sess:
        headers["MCP-Protocol-Version"] = sess.get("version") or PROTOCOL_VERSION
        if sess.get("session_id"):
            headers["Mcp-Session-Id"] = sess["session_id"]
    req = urllib.request.Request(srv["url"], data=body, method="POST", headers=headers)
    # 重放资格：仅带 id 的请求类消息且非 initialize——notification（无 id）重放无意义，
    # 且 initialized 通知在 per-url 握手锁内发出，重放会递归进 _handshake 同锁死锁
    can_replay = (not _retried) and payload.get("id") is not None \
        and payload.get("method") != "initialize"
    try:
        raw_resp = urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        err = _http_err_text(e)
        if can_replay and _stale_session_err(e.code, err):
            return _rehandshake_replay(srv, payload, timeout, want_response)
        raise RuntimeError(err)
    with raw_resp as resp:
        session_id = resp.headers.get("Mcp-Session-Id")
        if not want_response:
            return None, session_id
        ctype = resp.headers.get("Content-Type") or ""
        if "text/event-stream" in ctype:
            msg = _read_sse(resp, payload.get("id"), timeout)
        else:
            raw = resp.read().decode("utf-8")
            msg = json.loads(raw) if raw.strip() else None
    if can_replay and isinstance(msg, dict) and isinstance(msg.get("error"), dict):
        err = msg["error"]
        if _stale_session_err(err.get("code"), str(err.get("message") or "")):
            return _rehandshake_replay(srv, payload, timeout, want_response)
    return msg, session_id


def _err_text(resp):
    """JSON-RPC 响应 → 错误文本（error.message 优先）。"""
    if isinstance(resp, dict):
        err = resp.get("error")
        if isinstance(err, dict):
            return str(err.get("message") or err)
    return "无 result 的响应: %s" % (resp if resp is not None else "空响应/超时")


def _handshake(srv, timeout):
    """initialize + notifications/initialized；结果缓存进程内（同 url 只握一次）。失败抛异常。
    注意：只有握手成功才写 _sessions——失败绝不缓存坏状态（否则一次冷启动超时会让后续调用一直失败）。
    并发纪律：per-url 锁——同 url 握手串行（双检防重复），不同 url 并发进行
    （旧实现整个握手挂全局锁，agent_tools 并发化会被锁打回串行）。"""
    url = srv["url"]
    with _lock:
        if url in _sessions:
            return
        ul = _session_locks.setdefault(url, threading.Lock())
    with ul:
        with _lock:
            if url in _sessions:
                return
        resp, session_id = _post(srv, {
            "jsonrpc": "2.0", "id": next(_ids), "method": "initialize",
            "params": {"protocolVersion": PROTOCOL_VERSION,
                       "capabilities": {}, "clientInfo": _CLIENT_INFO}
        }, timeout)
        if not resp or "result" not in resp:
            raise RuntimeError("initialize 握手失败：%s" % _err_text(resp))
        result = resp.get("result") or {}
        with _lock:
            _sessions[url] = {"session_id": session_id,
                              "version": result.get("protocolVersion") or PROTOCOL_VERSION}
        # initialized 通知（规范要求握手后发送；202 空体，失败不影响主流程）
        try:
            _post(srv, {"jsonrpc": "2.0", "method": "notifications/initialized"},
                  timeout, want_response=False)
        except Exception:
            pass


def reset_sessions():
    """清握手缓存（服务端重启/换 token 后调；主机测试用）。"""
    with _lock:
        _sessions.clear()


def ping(server, timeout=LIST_TIMEOUT):
    """测连通（仅握手）→ {'ok', 'version'}；设置页/脚本自检用。"""
    srv = _resolve(server)
    if not srv:
        return {"ok": False, "error": "服务不存在（传注册表名或 {'url','token'}）"}
    try:
        _handshake(srv, timeout)
        return {"ok": True, "version": _sessions[srv["url"]]["version"]}
    except Exception as e:
        return {"ok": False, "error": "%s" % e}


def tools(server, timeout=LIST_TIMEOUT):
    """tools/list → {'ok', 'tools': [{name, description, inputSchema, ...}]}。"""
    srv = _resolve(server)
    if not srv:
        return {"ok": False, "error": "服务不存在（传注册表名或 {'url','token'}）"}
    try:
        _handshake(srv, timeout)
        resp, _ = _post(srv, {"jsonrpc": "2.0", "id": next(_ids), "method": "tools/list"}, timeout)
        if not resp or "result" not in resp:
            return {"ok": False, "error": _err_text(resp)}
        return {"ok": True, "tools": (resp.get("result") or {}).get("tools") or []}
    except Exception as e:
        return {"ok": False, "error": "%s" % e}


def _is_infra_err(e):
    """基础设施级故障判定（连续超时/5xx/连接拒绝/连接重置一类）：服务当前不可用语义，
    与参数错/业务错区分——agent 侧据此掐重试链（recoverable=False）。"""
    if isinstance(e, (TimeoutError, ConnectionError)):
        return True
    t = ("%s" % e).lower()
    return any(p in t for p in ("timed out", "timeout", "connection refused", "connection reset",
                                "broken pipe", "http 5", "http 429",
                                "超时", "连不上", "不可达", "连接拒绝"))


def call(server, tool, args=None, timeout=CALL_TIMEOUT):
    """tools/call → {'ok', 'text', 'structured'}。isError 归一为 ok=False（error=text）。
    text = 多段 text 内容拼接；resource_link 项以 [资源] uri 行附后（二进制产物不内联）。
    错误结果带结构化字段 {server, tool, phase}（phase=resolve/handshake/call，定位死在哪段）；
    基础设施级故障（超时/5xx/连接拒绝）另标 infra=True（agent 掐重试链用）。"""
    srv = _resolve(server)
    if not srv:
        return {"ok": False, "error": "服务不存在（传注册表名或 {'url','token'}）",
                "server": str(server or ""), "tool": tool, "phase": "resolve"}
    if not (tool or "").strip():
        return {"ok": False, "error": "tool 必填",
                "server": srv.get("name") or srv["url"], "tool": tool, "phase": "resolve"}
    sname = srv.get("name") or srv["url"]
    phase = "handshake"
    try:
        _handshake(srv, min(timeout, LIST_TIMEOUT) if timeout else LIST_TIMEOUT)
        phase = "call"
        resp, _ = _post(srv, {"jsonrpc": "2.0", "id": next(_ids), "method": "tools/call",
                              "params": {"name": tool, "arguments": args or {}}}, timeout)
        if not resp or "result" not in resp:
            return {"ok": False, "error": _err_text(resp),
                    "server": sname, "tool": tool, "phase": phase}
        result = resp.get("result") or {}
        texts = []
        for c in result.get("content") or []:
            if not isinstance(c, dict):
                continue
            if c.get("type") == "text":
                texts.append(str(c.get("text") or ""))
            elif c.get("type") == "resource_link":
                texts.append("[资源] %s" % (c.get("uri") or ""))
        text = "\n".join(t for t in texts if t)
        out = {"ok": not result.get("isError"), "text": text}
        if isinstance(result.get("structuredContent"), dict):
            out["structured"] = result["structuredContent"]
        if not out["ok"]:
            out["error"] = text or "工具执行失败"
            out["server"] = sname
            out["tool"] = tool
            out["phase"] = phase
        return out
    except Exception as e:
        out = {"ok": False, "error": "%s" % e, "server": sname, "tool": tool, "phase": phase}
        if _is_infra_err(e):
            out["infra"] = True
        return out


# ─── Agent 模式集成（agent.py run() 调用；技能白名单场景不并入，见 agent.py） ───

def _clean(s):
    """工具名片段清洗：OpenAI/MCP 均要求 ^[a-zA-Z0-9_-]+$——非 ASCII 字母数字统一转 '_'。"""
    out = "".join(c if (c.isascii() and (c.isalnum() or c in "_-")) else "_" for c in (s or ""))
    return out.strip("_") or "srv"


RETRY_DELAY_S = 2.0      # agent_tools 首次握手失败的重试间隔（覆盖托管服务 npx 冷启动）

AGENT_TOOLS_TTL_S = 300      # tools/list 正缓存：agent 每任务启动不再逐服务重新握手拉表
AGENT_TOOLS_NEG_TTL_S = 60   # 不可达负缓存：60s 内重复任务启动直接吃失败结果，不再超时×2 干等
_AGENT_TOOLS_CACHE = {}      # url → {"ts", "fp", "result"}（result = tools() 返回 dict）
_tools_cache_lock = threading.Lock()


def _srv_fp(srv):
    """服务配置指纹：注册表编辑（改名/换 url/换 token/启停）即变 → 该服务缓存自动失效。"""
    return (srv.get("name") or "", srv.get("url") or "",
            srv.get("token") or "", bool(srv.get("enabled", True)))


def reset_agent_tools_cache():
    """清 agent_tools 的 tools/list 缓存（注册表编辑后 / 主机测试用）。"""
    with _tools_cache_lock:
        _AGENT_TOOLS_CACHE.clear()


def _tools_cached(srv, timeout):
    """按服务缓存 tools/list：TTL 内 + 配置指纹一致直接命中（成功 5 分钟 / 失败 60s 负缓存）。
    只有冷缓存/失效才走真实 tools()（失败间隔 RETRY_DELAY_S 重试一次，npx 冷启动兜底）。"""
    url = srv["url"]
    fp = _srv_fp(srv)
    now = time.time()
    with _tools_cache_lock:
        ent = _AGENT_TOOLS_CACHE.get(url)
    if ent and ent.get("fp") == fp:
        ttl = AGENT_TOOLS_TTL_S if ent["result"].get("ok") else AGENT_TOOLS_NEG_TTL_S
        if now - ent["ts"] < ttl:
            return ent["result"]
    r = tools(srv, timeout=timeout)
    if not r.get("ok"):
        time.sleep(RETRY_DELAY_S)
        r = tools(srv, timeout=timeout)
    with _tools_cache_lock:
        _AGENT_TOOLS_CACHE[url] = {"ts": time.time(), "fp": fp, "result": r}
    return r


def agent_tools(timeout=LIST_TIMEOUT, skipped=None):
    """全部启用服务的工具并入 Agent：(openai 格式 tools 列表, dispatch{name→(server,tool)})。
    工具名前缀 mcp__{服务}__{工具} 防撞（≤64 字符截断）；不可达服务不拖垮 agent 启动——
    逐服务走 _tools_cached 缓存（正 5min / 负 60s / 配置指纹失效），仅冷缓存才握手+重试，
    仍失败则 print 一行跳过原因后跳过（日志页可见为什么没并入；负缓存命中也留痕）。
    并发采集（ThreadPoolExecutor，capability.py 同款先例，max_workers=min(8, 服务数)）：
    N 个死服务从串行 N×(超时+重试) 降到 ~1×；pool.map 保序——工具并入顺序=注册表配置顺序。
    首次失败重试一次保留（npx 冷启动兜底），重试在各自并发 worker 内（_tools_cached 内部），
    不串行拖整批。skipped 非空传入 list 时，被跳过服务追加 {"name","error"}（agent 注入告知模型用）。"""
    srvs = servers(enabled_only=True)

    def _one(srv):
        name = srv.get("name") or srv["url"]
        try:
            return srv, name, _tools_cached(srv, timeout)
        except Exception as e:  # _tools_cached 契约不抛；兜底防 worker 炸掉 pool.map 整批
            return srv, name, {"ok": False, "error": "%s" % e}

    if len(srvs) > 1:
        with ThreadPoolExecutor(max_workers=min(8, len(srvs))) as pool:
            results = list(pool.map(_one, srvs))
    else:
        results = [_one(s) for s in srvs]

    tools_out = []
    dispatch = {}
    for srv, name, r in results:
        if not r.get("ok"):
            reason = r.get("error") or "未知原因"
            print("[agent] MCP 服务「%s」跳过：%s" % (name, reason))
            if skipped is not None:
                skipped.append({"name": name, "error": reason})
            continue
        for t in r["tools"]:
            tname = t.get("name") or ""
            if not tname:
                continue
            full = ("mcp__%s__%s" % (_clean(name), _clean(tname)))[:64]
            schema = t.get("inputSchema")
            tools_out.append({"type": "function", "function": {
                "name": full,
                "description": "[外部服务 %s] %s" % (name, t.get("description") or ""),
                "parameters": schema if isinstance(schema, dict) else {"type": "object", "properties": {}}}})
            # 三元组：(server, 原始工具名, readOnlyHint)——agent 危险确认据此放行只读工具
            ann = t.get("annotations") or {}
            dispatch[full] = (srv, tname, bool(ann.get("readOnlyHint")))
    return tools_out, dispatch


def agent_call(dispatch, full_name, args, timeout=CALL_TIMEOUT):
    """Agent 透传执行（dispatch 来自 agent_tools()）。返回 agent 工具结果 dict。"""
    target = (dispatch or {}).get(full_name)
    if not target:
        return {"ok": False, "error": "未知外部工具 %s" % full_name}
    srv, tname = target[0], target[1]
    return call(srv, tname, args, timeout=timeout)
