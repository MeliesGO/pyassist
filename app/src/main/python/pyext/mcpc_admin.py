# pyext/mcpc_admin.py —— MCP 管理面（agent mcp_admin 工具组）：找包 → 装到本机托管 → 注册 → 验证。
# 调用方向：Python → Kotlin McpAdminApi（PyAssistBridge.mcpAdmin）→ McpClientStore（:py 本地文件面）
#           / McpOpsService（跨进程到主进程 UbuntuMcpProxy 单例——端点/进程只归主进程管）。
#
# 链路分工：
# - register/remove/list/test：外部 URL 类服务注册表读写 + 连通测试（注册表=workspace/mcp_servers.json，
#   Kotlin 侧损坏拒写保护存量——agent 不再 ws_edit 裸改全表）
# - install：自定义托管服务一站式（npm/pip 包装成 127.0.0.1 常驻 HTTP 端点，自动登记注册表+自启复活）：
#   prepareInstall（主进程校验/端口池分配/落盘）→ installFull（**主进程**跑装包 900s——输出不进 agent
#   上下文，失败尾带回）→ 自动握手自检（冷启重试编排，返回 tools 数）
# - search：纯 Python 找包（npmmirror + MCP 官方注册表，官方不可达自动降级并注明），消灭包名幻觉
#
# 失败一律返回 {"ok": False, "error": ...}（pyext 惯例：降级不抛异常）；装包类错误带 phase 字段定位死在哪段。
import json
import time
import urllib.parse
import urllib.request

_SEARCH_UA = "pyassist-mcpc-admin"
_NPM_SEARCH_URL = "https://registry.npmmirror.com/-/v1/search?text=%s&size=%d"
_MCP_SEARCH_URL = "https://registry.modelcontextprotocol.io/v0/servers?search=%s&limit=%d"


def _admin():
    """Kotlin 侧 McpAdminApi 桥对象（Python → Kotlin）。"""
    from pyassist import _bridge
    return _bridge.get_bridge().mcpAdmin


def _call(method, *args):
    """桥调用统一出口：异常/空返回/非法 JSON 归一 {"ok": False, "error": ...}。"""
    try:
        raw = getattr(_admin(), method)(*args)
    except Exception as e:
        return {"ok": False, "error": "桥调用失败: %s" % e}
    try:
        r = json.loads(raw or "")
    except ValueError:
        return {"ok": False, "error": "桥返回不可解析: %s" % (raw or "")[:200]}
    if not isinstance(r, dict):
        return {"ok": False, "error": "桥返回形态异常: %s" % (raw or "")[:200]}
    return r


def register(name, url, token=None):
    """注册外部 MCP 服务进客户端注册表 → {"ok", "name"}；
    名称冲突/URL 非法/注册表损坏（保护存量拒写）→ ok=False+error。本机托管服务别用这个，走 install。"""
    name = (name or "").strip()
    url = (url or "").strip()
    if not name or not url:
        return {"ok": False, "error": "name 与 url 必填"}
    return _call("register", name, url, (token or "").strip())


def remove(name):
    """移除 MCP 服务 → {"ok", "note"}：托管自定义全量卸载（进程/端点/登记/标记），
    托管预设停止并注销（安装标记保留），普通外部服务摘注册表；查无此服务/注册表损坏 → ok=False。"""
    name = (name or "").strip()
    if not name:
        return {"ok": False, "error": "name 必填"}
    return _call("remove", name)


def list():
    """注册表清单 → {"ok", "servers": [{name,url,enabled,managed,state?}], "corrupted"}。
    managed=True=本机代理托管（重启复活）；managed=False=外部自跑进程（unmanaged——重启无人复活，如实标注）。"""
    return _call("list")


def _test_once(name):
    return _call("test", name)


def test(name, wait_ready_s=120):
    """测连通（握手+工具清单）→ {"ok", "handshake", "tools": [{name,description}]}。
    冷启动编排：托管服务首次请求要现场 spawn（预握手最长 ~180s），单次探测 10s 必超时——
    按间隔重试直到 wait_ready_s 预算耗尽；尚未就绪如实返回最后一次错误（不假装成功）。"""
    name = (name or "").strip()
    if not name:
        return {"ok": False, "error": "name 必填"}
    deadline = time.monotonic() + max(0, int(wait_ready_s or 0))
    r = _test_once(name)
    while not r.get("ok") and time.monotonic() < deadline and _looks_cold(r):
        time.sleep(3)
        r = _test_once(name)
    return r


def _looks_cold(r):
    """值得重试的冷启动类失败（连接失败/超时）；查无此服务/配置类错误不重试。"""
    err = str(r.get("error") or "")
    hs = str(r.get("handshake") or "")
    if "不存在" in err or "损坏" in err:
        return False
    return ("连接失败" in hs or "超时" in hs or "超时" in err or "timed out" in (hs + err).lower())


def install(name, channel, package, start_cmd=None, port=None, wait_ready_s=120):
    """一站式装托管 MCP 服务：prepare（校验/端口/落盘）→ 主进程装包（900s，输出不进 agent 上下文）
    → 标记/端点/登记 → 自动握手自检（冷启重试编排，tools/list）。
    → {"ok", "name", "service"(注册名 ubuntu-<name>), "port", "url", "start_cmd",
       "verified"(握手自检是否通过), "tools_count", "tools_top"}；
    失败带 phase=prepare/install（装包失败自定义项保留未安装态——管理页可重试装或 mcp_remove 卸载）。"""
    name = (name or "").strip()
    channel = (channel or "").strip().lower()
    package = (package or "").strip()
    if not name or not package:
        return {"ok": False, "error": "name 与 package 必填", "phase": "prepare"}
    if channel not in ("npm", "pip"):
        return {"ok": False, "error": "channel 仅支持 npm/pip", "phase": "prepare"}
    r = _call("prepareInstall", name, channel, package, (start_cmd or "").strip(), int(port or 0))
    if not r.get("ok"):
        r["phase"] = "prepare"
        return r
    f = _call("installFull", name)   # 主进程跑装包（900s 同步桥调用，输出不过上下文）
    if not f.get("ok"):
        f["phase"] = "install"
        f["hint"] = "自定义项已保留（未安装态）——可在 互联 → MCP 客户端 管理页重试安装，或 mcp_remove 卸载"
        return f
    svc = f.get("service") or ("ubuntu-" + name)
    # 装后自检：冷启预握手 + tools/list（重试编排在 test 内，预算 wait_ready_s）
    t = test(svc, wait_ready_s=wait_ready_s)
    tools = t.get("tools") or []
    return {"ok": True, "name": name, "service": svc, "port": r.get("port"), "url": f.get("url"),
            "start_cmd": r.get("startCmd"),
            "verified": bool(t.get("ok")), "handshake": t.get("handshake"),
            "tools_count": len(tools), "tools_top": [x.get("name") for x in tools[:8]],
            "note": "已安装并登记（自启开，App 重启自动复活）" + (
                "；握手自检通过，%d 个工具以 mcp__ 前缀并入 agent" % len(tools) if t.get("ok")
                else "；握手自检未过——用 mcp_test %s 复测（冷启可能还在进行）" % svc)}


# ─── 找包（纯 Python，零 Kotlin 依赖） ───

def _get_json(url, timeout=12):
    req = urllib.request.Request(url, headers={"User-Agent": _SEARCH_UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def _search_npmmirror(query, limit):
    """npmmirror 搜索（registry.npmmirror.com，国内可达）→ [{source,name,version,description}]。"""
    data = _get_json(_NPM_SEARCH_URL % (urllib.parse.quote(query), int(limit)))
    out = []
    for o in data.get("objects") or []:
        p = o.get("package") or {}
        name = p.get("name")
        if name:
            out.append({"source": "npm", "name": name,
                        "version": p.get("version") or "",
                        "description": (p.get("description") or "")[:200]})
    return out


def _search_mcp_registry(query, limit):
    """MCP 官方注册表（registry.modelcontextprotocol.io）→ [{source,name,version,description,npm?/pip?}]；
    npm/pypi 包标识带上（mcp_install 的 package 直接用它）。"""
    data = _get_json(_MCP_SEARCH_URL % (urllib.parse.quote(query), int(limit)))
    out = []
    for item in data.get("servers") or []:
        s = item.get("server") or {}
        name = s.get("name")
        if not name:
            continue
        entry = {"source": "mcp", "name": name,
                 "version": s.get("version") or "",
                 "description": (s.get("description") or "")[:200]}
        for p in s.get("packages") or []:
            ident = p.get("identifier")
            if not ident:
                continue
            if p.get("registryType") == "npm" and "npm" not in entry:
                entry["npm"] = ident
            elif p.get("registryType") == "pypi" and "pip" not in entry:
                entry["pip"] = ident
        out.append(entry)
    return out


def search(query, limit=5):
    """搜可安装的 MCP 服务包（npmmirror + MCP 官方注册表各取 top N 合并）→
    {"ok", "results": [{source,name,version,description,npm?/pip?}]}；官方注册表不可达自动只用
    npmmirror 并 note 注明；两个源都挂 → ok=False。"""
    query = (query or "").strip()
    if not query:
        return {"ok": False, "error": "query 必填"}
    limit = max(1, min(int(limit or 5), 20))
    results = []
    note = ""
    npm_err = ""
    try:
        results.extend(_search_npmmirror(query, limit))
    except Exception as e:
        npm_err = "%s" % e
    try:
        results.extend(_search_mcp_registry(query, limit))
    except Exception:
        note = "MCP 官方注册表不可达，仅返回 npmmirror 结果"
    if not results:
        return {"ok": False,
                "error": "两个搜索源都不可用（npmmirror: %s）——检查网络后重试" % (npm_err or "官方注册表也不可达")}
    r = {"ok": True, "results": results,
         "usage": "装 MCP 的标准流程：mcp_search 找包 → mcp_install 一站式装+自检（自检未过才补 mcp_test）；"
                  "npm 结果 package 用 name，官方注册表结果优先用其 npm/pip 标识"}
    if note:
        r["note"] = note
    return r
