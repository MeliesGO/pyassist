# pyext/agent.py —— Agent 模式（Step 50）：LLM 原生 function calling 循环，接管 App 全功能。
# 调用方向：Python → MiMo/Ollama API（tool_calls）→ 工具执行（bridge.agent Room 面 + 本进程 pyext 面）。
#
# 架构要点：
# - 工具分两派：Room 数据面走 bridge.agent（:py 进程内 Chaquopy 直调，runBlocking 落 Room）；
#   执行面（跑脚本/装包/工作流）本进程 Python 直做（runner/pip_manager/workflow_runner 同进程可调）；
#   外部面（G1）：注册表 MCP 服务的工具以 mcp__ 前缀并入工具表，经 pyext.mcpc 透传调用
# - 流式：每轮 SSE 流式；content 增量上屏，tool_calls 增量只累计不上屏；一轮里两者兼有则内容作废
# - 安全边界：无删除类工具；创建/修改/执行前 LLM 应自行向用户确认（system prompt 约束）
import hashlib
import json
import re
import threading
import time
import urllib.request
import urllib.error

# ─── P0 计划状态（plan-as-data）：线程本地承载当前任务的步骤计划 ───
# update_plan 工具写入，每轮 LLM 调用前注入同一条 system 消息（槽位在消息列表尾部，
# 保静态前缀缓存）——长任务计划不随轮次漂移。
_PLAN_TLS = threading.local()
# G2 视觉操作：run() 的 LLM 配置落线程本地，screen_act 工具执行时取用（工具实现拿不到 run 参数）
_RUN_CFG_TLS = threading.local()
_PLAN_MARKER = "[当前计划]"


def _plan():
    return getattr(_PLAN_TLS, "steps", None)


def _set_plan(steps):
    _PLAN_TLS.steps = steps


def _format_plan(steps):
    lines = []
    for i, s in enumerate(steps, 1):
        mark = {"done": "[x]", "in_progress": "[→]"}.get(s.get("status"), "[ ]")
        lines.append("%s %d. %s" % (mark, i, s.get("text", "")))
    return "\n".join(lines)

from . import agentckpt, apiinfo, capability, codecheck, mcpc, mcpc_admin, memdb, ollama_llm, openai_llm, taskctx
from .openai_llm import _record_usage

# ─── 工具注册表（B2：schema + 实现 + 标签一处注册，消灭三处手写同步） ───

def _t(name, desc, props, required=None):
    return {"type": "function", "function": {
        "name": name, "description": desc,
        "parameters": {"type": "object", "properties": props, "required": required or []}}}

# 注册表：(name, desc, props, required, label, fn)
_REGISTRY = []


def tool(name, desc, props=None, required=None, label=None):
    """工具注册装饰器：@tool("name", "描述", props, required, "中文标签") 即完成注册。"""
    def deco(fn):
        _REGISTRY.append((name, desc, props or {}, required, label or name, fn))
        return fn
    return deco


# TOOLS/_DISPATCH/_TOOL_LABELS 全部由注册表派生（勿手写）
TOOLS = []
_DISPATCH = {}
_TOOL_LABELS = {}


def _finalize_registry():
    """注册表 → TOOLS/_DISPATCH/_TOOL_LABELS（模块加载尾部调用一次）。"""
    TOOLS.clear()
    _DISPATCH.clear()
    _TOOL_LABELS.clear()
    for n, d, p, r, lb, fn in _REGISTRY:
        TOOLS.append(_t(n, d, p, r))
        _DISPATCH[n] = fn
        _TOOL_LABELS[n] = lb



EVENT_HINT = "power_connected|power_disconnected|battery_level|screen_on|screen_off|headset_plug|bt_device_connected|bt_device_disconnected|wifi_connected|usb_connected|usb_disconnected|sms_received|app_foreground|network_change|airplane_mode|hotspot_changed|low_memory|download_complete|shake|geofence"

# ─── 记忆召回/沉淀的 token 瘦身闸门（P1→S2a 分级）：assistant.py 语音路径 import 复用同一组值，勿双份拷贝 ───
_RECALL_INJECT_STRONG = 0.45  # ≥ 此值 = 确定相关（正常注入）
_RECALL_INJECT_MIN = 0.30     # 弱相关下限（0.30–0.45 带「（可能相关）」前缀弱注入；recall 内部已过 0.12 下限）
_RECALL_INJECT_MAX = 3        # 确定注入最多条数
_RECALL_INJECT_WEAK_MAX = 1   # 弱注入至多 1 条（排在确定条之后，前缀让模型自行折扣）
_RECALL_INJECT_CHARS = 200    # 注入条目 content 截断字符数
_MEMORY_SEARCH_CHARS = 200    # memory_search 工具返回条目 content 截断字符数
_EXP_CONTENT_CHARS = 150      # D5 经验沉淀 content 截断字符数

# P1 ACE reflector 总开关（剧本驱动测试 patch 关停——reflector 收尾的额外 chat 调用会吃剧本计数）
_PLAYBOOK_REFLECT = True

# S1b 瘦身：机械闸说明书（角色一句 + 确认协议三态 + 机械闸存在告知 + 输出协议），目标 ≤1500 字符。
# 自律条款/领域知识教学已删除——领域知识在领域组索引（_TOOL_GROUPS 描述，每轮注入）与技能模板里。
SYSTEM_PROMPT = """你是 PyAssist 的智能体（Agent）：调用工具直接操作这个 App（脚本/触发器/工作流/面板/设备）与跨会话记忆。

工作节奏：简单问题直接做；预计超过 2 个工具调用的复杂任务，先查现状（list 类工具看真实数据，别猜 id/名称/参数），用 update_plan 写下步骤计划再执行，每完成一步立即更新状态、标完成时留产物证据（路径/logId 会被系统机检，编假证据视同没留；计划未完成或缺证据就收尾会被系统拦回，如实声明即可）。

机械闸（以下行为会被系统拦截/打回，按返回的报错修正即可，无需预先请示）：
- 【确认弹窗】改/建/删数据、执行/停止脚本或工作流、沉淀技能、装包、跨端操作、外部 MCP 写操作：调用前系统自动弹窗请用户确认，直接调工具即可。执行类弹窗三态：「允许一次」=本任务内该工具不再弹；「本次任务都允许」=本任务执行类都不再弹（高风险仍每次弹）；「拒绝」才是真拒绝（被拒后禁止换参数重试同一动作）。弹窗 120 秒无响应=确认超时（用户多半没看到，不算拒绝、操作未执行）——返回「用户拒绝/确认超时」就如实告知并停下
- 【交付校验】脚本/补丁会被静态校验，不通过直接打回（报错带行号）；create_script/update_script 后必须 run_script 试跑验证，WebApp 交付前必须 verify_webapp 截图验收，失败按报错修正，别把失败品当交付——创建/修改的脚本或 WebApp 在收尾前必须试跑/验收，系统会硬性核验未验证产物并拦回收尾
- 【重试熔断】同一工具同一目标（参数微调也算）连续重复相同结果（同错重试/轮询无进展）第 3 次会被系统拦截——换做法或如实告知用户
- 【分级加载】默认只有核心工具在工具表里；需要某领域能力先调 enable_tools(groups=[组名]) 展开（技能任务同样适用），拿不准有什么能力调 capability_search 检索

输出协议：中文、口语化、简短，说结果和影响，支持 Markdown；如实——失败/不可达/没做到就直说，别假装成功；危险工具成功后说明改了什么、怎么回滚（脚本可用 rollback_script 回滚）；不暴露工具名/id 等技术细节，token 等凭证绝不出现在回答里。

用户要「做个应用/网页/工具/页面」时命中内置技能「WebApp 创作」，严格按注入的技能模板执行。"""


# ─── 后端调用 ───

_TIMEOUT = 180  # 云端推理模型 tool 轮次慢，60s 实测不够；设置页「请求超时」可覆盖

# max_tokens 截断错误标记（err 前缀，冒号后带当前生效上限）——run() 主循环据此走纠偏喂回，
# 而不是把半截 tool_call args 当「参数不合法」执行/报错
TRUNC_ERR_PREFIX = "TRUNCATED_LENGTH"


class EmptyCompletionError(Exception):
    """200 但空 completion（无 content 无 tool_calls 且非 length 截断）：推理模型异常/代理故障/
    内容过滤——不是「模型说完了」。按可重试错误纳入 G1 退避重试，耗尽后由 run() 如实报错，
    绝不允许落空成「完成了」幻觉成功。"""

_MCP_LIST_TIMEOUT = 12  # agent_tools 调用点超时：initialize/initialized/tools/list 单次各 12s
                        # （并发采集后死服务最坏 ~12s×2 重试封顶；45s 系串行时代遗产）


def _chat_openai(messages, api_key, on_delta, base_url=None, model=None, timeout_sec=None, tools=None,
                 max_tokens=None):
    """OpenAI 兼容流式 + tools（base_url/model 非空时走自定义平台，缺省内置 MiMo 端点）。
    timeout_sec: 请求超时秒数（设置页「请求超时」），None/<=0 用内置默认。
    tools: 非空时替代全局 TOOLS（agent 并入外部 MCP 工具的合并表）。
    max_tokens: 输出上限（None 走 openai_llm.resolve_max_tokens：store 键 agent_max_tokens > 16384）——
    不显式给会被服务端默认上限截断，create_script/update_script 的长 code JSON 拦腰切断。
    返回 (content, tool_calls, error)。tool_calls=[{id,name,args_str}]
    截断语义：finish_reason=length 且 tool_calls args 已断（JSON 不可解析）→
    (None, calls, "TRUNCATED_LENGTH:<N>")；length 且零输出（推理烧光预算/代理故障）→
    (None, [], "TRUNCATED_LENGTH:<N>")（同通道纠偏，无半截调用可回填）；
    仅 content 被截（无 tool_calls）→ 尾部追加标注，err=None。
    空 completion（无 content 无 calls 且非 length）→ 抛 EmptyCompletionError（G1 可重试）。"""
    url = openai_llm.chat_url(base_url)
    mt = openai_llm.resolve_max_tokens(max_tokens)
    content_parts = []
    tool_calls = {}  # index → {id, name, args_parts}
    usage = None
    finish_reason = None
    payload = {
        "model": model or openai_llm.DEFAULT_MODEL, "messages": messages,
        "temperature": 0.3, "stream": True, "stream_options": {"include_usage": True},
        "max_tokens": mt,
    }
    # tools=None → 全局 TOOLS（主循环缺省）；tools=[] → 显式无工具面（reflector 这类自由文本调用）。
    # falsy 缺省链（tools or TOOLS）会让「不传工具」变「传全部」——2026-09 普查 #4：空表时连键都不发
    _tools = TOOLS if tools is None else tools
    if _tools:
        payload["tools"] = _tools
    with openai_llm.post_chat(url, payload, openai_llm.auth_headers(api_key, base_url),
                              timeout_sec or _TIMEOUT) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8", errors="ignore").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                chunk = json.loads(data)
            except Exception:
                continue
            if chunk.get("usage"):
                usage = chunk["usage"]
            choices = chunk.get("choices") or []
            if not choices:
                continue
            if choices[0].get("finish_reason"):
                finish_reason = choices[0]["finish_reason"]
            delta = choices[0].get("delta") or {}
            frag = delta.get("content") or ""
            if frag:
                content_parts.append(frag)
                if on_delta:
                    on_delta("".join(content_parts))
            for tc in delta.get("tool_calls") or []:
                idx = tc.get("index", 0)
                slot = tool_calls.setdefault(idx, {"id": "", "name": "", "args": []})
                if tc.get("id"):
                    slot["id"] = tc["id"]
                fn = tc.get("function") or {}
                if fn.get("name"):
                    slot["name"] = fn["name"]
                if fn.get("arguments"):
                    slot["args"].append(fn["arguments"])
    _record_usage(usage, model or openai_llm.DEFAULT_MODEL)
    calls = [{"id": s["id"], "name": s["name"], "args_str": "".join(s["args"])}
             for _, s in sorted(tool_calls.items())]
    content = "".join(content_parts)
    if finish_reason == "length":
        if calls:
            # args 恰好完整（边界落在 JSON 末尾）可放行；任何一个断 JSON 一律回纠偏信号
            broken = False
            for c in calls:
                try:
                    json.loads(c["args_str"] or "null")
                except Exception:
                    broken = True
                    break
            if broken:
                print("[agent] 输出被 max_tokens=%d 截断：%d 个工具调用参数不完整" % (mt, len(calls)))
                return None, calls, "%s:%d" % (TRUNC_ERR_PREFIX, mt)
        elif content:
            content += "\n\n…[输出已达 max_tokens 上限（%d），可要求继续]" % mt
        else:
            # length 但零输出（推理模型烧光预算/代理故障）：与断 args 同通道回纠偏信号，
            # 无半截调用可回填——主循环改注系统提示要求压缩输出（落空成「完成了」的最严重形态）
            print("[agent] 输出被 max_tokens=%d 截断且无任何可见内容（推理烧光预算？）" % mt)
            return None, [], "%s:%d" % (TRUNC_ERR_PREFIX, mt)
    if not (content or "").strip() and not calls:
        # 空 completion（200 但零输出，finish_reason=stop/content_filter/None 等）：
        # 不是「模型显式说完成」，按可重试错误抛给 G1 退避，耗尽后 run() 如实报错
        raise EmptyCompletionError(
            "模型返回空响应（200 但无内容无工具调用，finish_reason=%s）" % (finish_reason or "无"))
    return content, calls, None


def _chat_ollama(messages, base_url, model, on_delta, timeout_sec=None, tools=None):
    """Ollama /api/chat 非流式 + tools（本地小模型流式+tools 组合不稳，求稳）。
    tools: 非空时替代全局 TOOLS（外部 MCP 工具合并表）。返回同 _chat_openai。"""
    from . import ollama_llm
    url = (base_url or ollama_llm.DEFAULT_URL).rstrip("/") + "/api/chat"
    body = {
        "model": model or ollama_llm.DEFAULT_MODEL, "messages": messages,
        "stream": False, "options": {"temperature": 0.3},
    }
    # 同 _chat_openai：None=全局 TOOLS，[]=显式无工具面（空表连键都不发）
    _tools = TOOLS if tools is None else tools
    if _tools:
        body["tools"] = _tools
    payload = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=payload, method="POST",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout_sec or _TIMEOUT) as resp:
        result = json.loads(resp.read().decode("utf-8"))
    msg = result.get("message") or {}
    content = msg.get("content") or ""
    calls = []
    for tc in msg.get("tool_calls") or []:
        fn = tc.get("function") or {}
        args = fn.get("arguments")
        calls.append({"id": tc.get("id") or "c%d" % len(calls), "name": fn.get("name") or "",
                      "args_str": args if isinstance(args, str) else json.dumps(args or {}, ensure_ascii=False)})
    if content and on_delta:
        on_delta(content)
    return content, calls, None


# ─── S3 推理族后端判定（think 工具分流用） ───
# 推理族模型自带思维链（reasoning_content），对它发 think schema 是白烧一整轮——
# run() 启动时据此把 think 从 tools 里摘掉；非推理族保留。压缩豁免/nudge 失效同系。
# o1/o3/o4 家族按 token 边界匹配（避免 gpt-4o 这类误命中）；其余按子串关键词。
_REASONING_MODEL_RE = re.compile(r"(?:^|[^a-z0-9])o[134](?:[^a-z0-9]|$)")
_REASONING_MODEL_KEYWORDS = ("mimo", "qwq", "deepseek-r1", "deepseek_r1",
                             "reasoner", "reasoning", "thinking")


def _is_reasoning_model(name):
    """模型名是否推理族（自带思维链）：mimo/qwq/deepseek-r1/o1/o3/o4 等家族关键词，
    或名字带 reasoner/reasoning/thinking 标记。纯函数可测；空名/认不出 → False
    （保守默认=非 reasoning，保留 think）。"""
    n = (name or "").strip().lower()
    if not n:
        return False
    if _REASONING_MODEL_RE.search(n):
        return True
    return any(k in n for k in _REASONING_MODEL_KEYWORDS)


def _effective_model_name(provider, openai_model, ollama_model):
    """run() 实际生效的模型名——与 _chat_openai/_chat_ollama 的 `model or DEFAULT_MODEL`
    缺省链一致（缺省内置 MiMo 端点=mimo 推理族；Ollama 缺省本地小模型）。"""
    if provider == "ollama":
        if ollama_model:
            return ollama_model
        from . import ollama_llm
        return ollama_llm.DEFAULT_MODEL
    return openai_model or openai_llm.DEFAULT_MODEL


# ─── G1 LLM 调用重试退避 ───

_RETRY_DELAYS = (2, 8, 20)  # 退避节奏：429/5xx/网络抖动最多重试 3 次


def _llm_retryable(e):
    """可重试错误判定：HTTP 429/5xx（限流/服务端抖动）、URLError/超时/连接类（网络抖动）、
    空 completion（EmptyCompletionError：代理故障/内容过滤多为一过性，重试可能恢复）。
    其余 4xx（400 参数/401 鉴权/403 禁止）重试无意义，直接抛。HTTPError 是 URLError 子类，必须先判。"""
    if isinstance(e, EmptyCompletionError):
        return True
    if isinstance(e, urllib.error.HTTPError):
        return e.code == 429 or 500 <= e.code < 600
    if isinstance(e, urllib.error.URLError):
        return True
    return isinstance(e, (TimeoutError, ConnectionError, OSError))


def _chat_with_retry(chat_fn, on_stage=None):
    """G1 退避重试包装：chat_fn() 抛可重试错误时按 _RETRY_DELAYS 节奏重试（最多 3 次），
    不可重试/耗尽原样抛出（由 run() 既有异常分支收尾）。重试前 on_stage/print 提示。"""
    retried = 0
    while True:
        try:
            return chat_fn()
        except Exception as e:
            if retried >= len(_RETRY_DELAYS) or not _llm_retryable(e):
                raise
            delay = _RETRY_DELAYS[retried]
            retried += 1
            if on_stage:
                on_stage("网络重试中（第 %d 次）…" % retried)
            print("[agent] LLM 请求失败（%s: %s），%ds 后重试（第 %d/3 次）" % (
                type(e).__name__, e, delay, retried))
            taskctx.sleep(delay)


# ─── 工具执行 ───

def _agent_api():
    """bridge.agent（Room 面）。调用方向：Python → Kotlin。"""
    from pyassist import _bridge
    return _bridge.get_bridge().agent


def _pylibs_dir():
    import os
    import sys
    for p in sys.path:
        if os.path.basename(p.rstrip("/")) == "pylibs":
            return p
    return None


# ─── 依赖自动扫描与管理（实现已下沉到 pip_manager，此处仅复用） ───

def _ensure_imports(code, on_stage=None):
    """对一段代码做依赖扫描+安装（复用 pip_manager 的实现；runner.run_script 执行前已自动做一遍）。"""
    import pip_manager
    needed = pip_manager.scan_imports(code)
    installed, failed, skipped = [], [], []
    for imp in needed:
        if pip_manager.can_import(imp):
            skipped.append(imp)
            continue
        pkg = pip_manager.IMPORT_TO_PKG.get(imp, imp)
        if on_stage:
            on_stage("正在安装依赖包 %s" % pkg)
        ok, msg = pip_manager.install(pkg, _pylibs_dir())
        if ok and pip_manager.can_import(imp):
            installed.append(pkg)
        else:
            hint = ("「%s」可能含 C 扩展：纯 Python 包才能在线装；主流库可自动用 Chaquopy 预编译版，"
                    "其他只能改 build.gradle 预装重打包。手动安装：工具 → 包管理 → 输入 %s") % (pkg, pkg)
            failed.append({"import": imp, "package": pkg,
                           "error": (msg or "未知错误")[-300:], "hint": hint})
    return {"ok": not failed, "installed": installed, "failed": failed, "skipped": skipped}


def _ensure_imports_tool(args):
    """LLM 显式调用：对一段代码做依赖扫描+安装（生成代码后/执行前用）。"""
    return _ensure_imports(args.get("code") or "")


def _run_script_tool(args):
    """跑脚本并捕获输出（同进程 runner 内联执行 + stdout/stderr 重定向捕获）。
    已知取舍：redirect_stdout 是进程级的，并发在跑的其他脚本的输出会串进 buffer（罕见、无害、只串文字）。"""
    import contextlib
    import io
    import os
    import runner
    sid = args.get("id")
    try:
        sid = int(sid)
    except (TypeError, ValueError):
        return {"ok": False, "error": "缺脚本 id"}
    # 工作区时代定位：桥查 scriptPath（customPath/旧格式统一由 ScriptRepository.fileOf 解析）——
    # 2026-09 普查实证：旧代码直找 $HOME/scripts/{id}.py，新脚本必败、迁移脚本跑陈旧快照
    path = None
    try:
        r = json.loads(_agent_api().scriptPath(sid) or "")
        if isinstance(r, dict) and r.get("ok"):
            path = r.get("path")
    except Exception as e:
        print("[agent] scriptPath 桥查询失败（回落旧路径）: %s" % e)
    if not path or not os.path.isfile(path):
        legacy = os.path.join(os.environ.get("HOME", "."), "scripts", "%d.py" % sid)
        if os.path.isfile(legacy):
            path = legacy   # 桥不可达/老行兜底（host 测试与旧格式行）
    if not path or not os.path.isfile(path):
        return {"ok": False, "error": "脚本文件不存在（id=%s）" % sid}
    if path.endswith(".js"):
        return {"ok": False, "error": "JS 脚本不能经 run_script 内联跑（无头 WebView 通道）——用 ws_run 或到脚本页手动运行"}
    params = args.get("params") or {}
    params = {str(k): str(v) for k, v in params.items()}
    params["trigger"] = "agent"
    params["__script_id"] = str(sid)   # dstore/vdb/checkpoint 的脚本身份（与 ExecutionBus 注入同键）
    # 执行前自动扫描并安装缺失依赖（含验证；失败即中止并给手动建议）
    try:
        with open(path, encoding="utf-8") as f:
            code = f.read()
        dep = _ensure_imports(code)
        if dep["installed"]:
            print("[agent] 自动安装依赖: %s" % ", ".join(dep["installed"]))
        if dep["failed"]:
            hints = "；".join("%s（%s）" % (f["package"], f["hint"]) for f in dep["failed"])
            return {"ok": False, "error": "依赖安装失败：%s" % hints,
                    "output": "请先解决依赖再运行"}
    except Exception as e:
        # 依赖扫描失败不阻塞执行（可能脚本本来就能跑）
        print("[agent] 依赖扫描异常（继续执行）: %s" % e)
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            ok, err = runner.run_script(path, json.dumps(params, ensure_ascii=False), 0)
    except Exception as e:
        return {"ok": False, "error": "执行异常: %s" % e}
    out = buf.getvalue()
    if err:
        out = (out + "\n" + err).strip()
    res = {"ok": bool(ok), "output": out[-1500:] or "（无输出）"}
    if len(out) > 1500:
        res["truncated"] = True
        res["note"] = "输出已截断：只留尾部 1500 字符（完整输出见日志页本次运行记录）"
    return res


def _run_workflow_tool(args):
    """跑工作流：bridge 取图 → workflow_runner 同进程执行。"""
    import os
    import workflow_runner
    wid = args.get("id")
    try:
        wid = int(wid)
    except (TypeError, ValueError):
        return {"ok": False, "error": "缺工作流 id"}
    resp = json.loads(_agent_api().getWorkflowGraph(wid))
    if not resp.get("ok"):
        return resp
    # 节点脚本目录兜底（图内节点已被 AgentApi 注入 scriptPath 绝对路径，这里只兜旧图）
    nodes_dir = os.path.join(_ws_root(), "nodes")
    try:
        result = json.loads(workflow_runner.execute_workflow(resp["graphJson"], nodes_dir, {}))
        # 结果可能很大，只留摘要
        return {"ok": bool(result.get("ok")), "error": result.get("error") or "",
                "summary": json.dumps(result, ensure_ascii=False)[:1500]}
    except Exception as e:
        return {"ok": False, "error": "工作流执行异常: %s" % e}


def _device_status_tool():
    from pyassist import device
    from pyext import dev
    b = device.battery()
    return {"ok": True, "battery": b.get("level"), "charging": b.get("charging"),
            "wifi": dev.wifi_ssid()}


# ─── 跨设备工具实现（全部走 pyext.remote → bridge.remote → RemoteApi） ───

def _list_devices_tool(_args):
    """列出配对设备；token/configJson 等敏感字段一律剔除（不进 LLM 上下文）。"""
    from . import remote
    out = []
    for d in remote.devices():
        out.append({
            "name": d.get("name"),
            "channel": d.get("channel"),
            "address": d.get("address"),
            "note": d.get("note"),
            "lastSeenAt": d.get("lastSeenAt"),
        })
    return {"ok": True, "count": len(out), "devices": out}


def _check_device_tool(args):
    """在线探测 + 状态看板（电量/在跑/时间）。"""
    from . import remote
    name = (args.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "缺设备名"}
    dev = remote.find(name)
    if not dev:
        return {"ok": False, "error": "设备未配对：%s（先 list_devices 看已配对列表）" % name}
    online = remote.ping(name)
    result = {"ok": True, "name": name, "channel": dev.get("channel"), "online": online}
    if online:
        st = remote.status(name)
        if st:
            result["status"] = st
    return result


def _device_capabilities_tool(args):
    """拉对端暴露的脚本能力清单（exposeName/name/description/params）。"""
    from . import remote
    name = (args.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "缺设备名"}
    caps = remote.capabilities(name)
    if caps is None:
        return {"ok": False, "error": "拉取失败（设备离线/非 HTTP 通道/未开启服务）"}
    return {"ok": True, "device": caps.get("device"), "items": caps.get("items") or []}


def _call_device_tool(args):
    """跨端执行对端暴露脚本；默认 wait=true 拿结果（status/output）。"""
    from . import remote
    name = (args.get("name") or "").strip()
    key = (args.get("key") or "").strip()
    if not name or not key:
        return {"ok": False, "error": "缺设备名或脚本别名"}
    params = args.get("params") or {}
    params = {str(k): str(v) for k, v in params.items()}
    wait = args.get("wait")
    resp = remote.call(name, key, wait=True if wait is None else bool(wait), timeout=30, **params)
    # 响应截断：output 只留尾部，防爆上下文
    if isinstance(resp, dict) and isinstance(resp.get("output"), str) and len(resp["output"]) > 1200:
        resp["output"] = "…" + resp["output"][-1200:]
    return resp


def _emit_event_tool(args):
    """向对端注入 PyBus 事件（对端「内部事件」触发器订阅该 topic 即被拉起）。"""
    from . import remote
    name = (args.get("name") or "").strip()
    topic = (args.get("topic") or "").strip()
    if not name or not topic:
        return {"ok": False, "error": "缺设备名或主题"}
    ok = remote.emit(name, topic, args.get("data"))
    return {"ok": ok, "error": None if ok else "发送失败（设备离线/非 HTTP 通道）"}


def _list_remote_files_tool(args):
    """浏览对端目录（workspace 根起的路径围栏内）。"""
    from . import remote
    name = (args.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "缺设备名"}
    path = (args.get("path") or "").strip()
    files = remote.list_files(name, path)
    if files is None:
        return {"ok": False, "error": "读取失败（设备离线/服务未开/路径越界）"}
    return {"ok": True, "path": path or "/", "files": files}


def _download_file_tool(args):
    """跨端下载文件到本机 downloads 目录（断点续传 + 明确错误原因）。"""
    from . import remote
    import os
    name = (args.get("name") or "").strip()
    path = (args.get("path") or "").strip()
    if not name or not path:
        return {"ok": False, "error": "缺设备名或远程路径"}
    local_name = (args.get("local_name") or "").strip() or os.path.basename(path.rstrip("/"))
    if not local_name:
        return {"ok": False, "error": "无法确定本机文件名"}
    dest_dir = os.path.join(os.environ.get("HOME", "."), "downloads")
    os.makedirs(dest_dir, exist_ok=True)
    dest = os.path.join(dest_dir, local_name)
    ok, written, err = remote.download(name, path, dest, resume=True)
    if not ok:
        return {"ok": False, "error": err or "下载失败", "localPath": dest}
    return {"ok": True, "localPath": dest, "bytes": written,
            "resumed": False}


def _install_package_tool(args):
    import pip_manager
    name = (args.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "缺包名"}
    target = _pylibs_dir()
    if not target:
        return {"ok": False, "error": "pylibs 目录未就绪"}
    ok, message = pip_manager.install(name, target)
    return {"ok": bool(ok), "message": message}


def _list_packages_tool():
    import pip_manager
    target = _pylibs_dir()
    if not target:
        return {"ok": False, "error": "pylibs 目录未就绪"}
    return {"ok": True, "packages": json.loads(pip_manager.list_runtime(target))}


def _notify_tool(args):
    from pyassist import notify
    notify(title=(args.get("title") or "PyAssist").strip(), text=(args.get("text") or "").strip())
    return {"ok": True}


def _bridge_tool(method, *args):
    """bridge.agent.* 调用统一包装：返回 JSON 字符串 → dict。调用方向：Python → Kotlin。"""
    resp = getattr(_agent_api(), method)(*args)
    return json.loads(resp)


# ─── 工具实现（@tool 装饰器注册：schema+实现+标签一处；B2 注册表化） ───

@tool("list_scripts", "列出全部脚本（元数据：id/名称/描述/文件夹/运行次数 + params 参数声明（仅带参脚本有该字段）；不含正文）", label="查看脚本列表")
def _ti_list_scripts(_a):
    return _bridge_tool("listScripts")


_GET_SCRIPT_CHARS = 6000   # get_script 单脚本代码回读上限：超出截断+指引（主循环 8000 截断线以下，双截断不打架）


@tool("get_script", "读取一个脚本的代码（超长脚本只回前 %d 字符并标 truncated——此时别全量覆写，用 patch_script 锚点替换逐段改造）" % _GET_SCRIPT_CHARS, {"id": {"type": "integer", "description": "脚本 id"}}, ["id"], "读取脚本")
def _ti_get_script(a):
    resp = _bridge_tool("getScript", int(a.get("id") or 0))
    code = resp.get("code")
    if resp.get("ok") and isinstance(code, str) and len(code) > _GET_SCRIPT_CHARS:
        # 键序：截断信号与指引在前、code 殿后——主循环截尾时信号不丢
        return {"ok": True, "id": resp.get("id"), "name": resp.get("name"),
                "description": resp.get("description"), "folder": resp.get("folder"),
                "total_chars": len(code), "truncated": True,
                "note": "代码共 %d 字符，只显示前 %d——没读到的部分真实存在，别凭前文臆测全貌；"
                        "改造用 patch_script 锚点替换（无需读全文），必须看后段再改时先 get_script "
                        "记下已有锚点再补丁" % (len(code), _GET_SCRIPT_CHARS),
                "code": code[:_GET_SCRIPT_CHARS]}
    return resp


@tool("create_script", "创建新脚本（代码必须完整可运行；需要定时/事件触发时再用 create_trigger 挂触发器）", {
    "name": {"type": "string"}, "description": {"type": "string"},
    "code": {"type": "string", "description": "完整 Python 代码"},
    "folder": {"type": "string", "description": "分组文件夹名，可空"}}, ["name", "code"], "创建脚本")
def _ti_create_script(a):
    code = str(a.get("code") or "")
    # E6：静态校验前置——API 幻觉在落库前拦截，错误带行号回喂自检重试
    errs = codecheck.validate(code)
    if errs:
        return {"ok": False, "error": "静态校验未通过：%s" % "；".join(errs[:3])}
    resp = _bridge_tool("createScript", str(a.get("name") or ""), str(a.get("description") or ""),
                        code, str(a.get("folder") or ""))
    # E5a：交付前自验证提示（工具结果 nudge，复用 B3 自检纪律）
    if resp.get("ok"):
        resp["hint"] = "已创建。必须立即 run_script 试跑验证；失败就分析 traceback、update_script 修复后再交付"
    return resp


@tool("update_script", "修改已有脚本的代码（整文件覆写，用于大改版；局部小改优先 patch_script 锚点替换，不用重发全文。旧版自动进版本历史可回滚）", {
    "id": {"type": "integer"}, "code": {"type": "string", "description": "完整新代码"}}, ["id", "code"], "修改脚本")
def _ti_update_script(a):
    code = str(a.get("code") or "")
    errs = codecheck.validate(code)
    if errs:
        return {"ok": False, "error": "静态校验未通过：%s" % "；".join(errs[:3])}
    resp = _bridge_tool("updateScript", int(a.get("id") or 0), code)
    if resp.get("ok"):
        resp["hint"] = "已修改。立即 run_script 验证修复有效，失败继续分析修正"
    return resp


@tool("patch_script", "局部锚点替换脚本代码（改脚本首选，比 update_script 整文件覆写稳——大脚本用「get_script 读段 → 本工具补丁」循环逐段改造）：old_string 必须在当前代码中出现且仅出现一次，补丁后全文过静态校验才落盘（旧版进版本历史可回滚）", {
    "id": {"type": "integer", "description": "脚本 id"},
    "old_string": {"type": "string", "description": "要替换的原文锚点（须在代码中唯一出现；填充骨架占位时锚点用占位行本身，如 def x(): pass 整段）"},
    "new_string": {"type": "string", "description": "替换后的新文本（删除片段传空串）"}},
    ["id", "old_string", "new_string"], "补丁改脚本")
def _ti_patch_script(a):
    from pyext import workspace
    sid = a.get("id")
    try:
        sid = int(sid)
    except (TypeError, ValueError):
        return {"ok": False, "error": "缺脚本 id"}
    resp = _bridge_tool("getScript", sid)
    if not resp.get("ok"):
        return resp
    code = str(resp.get("code") or "")
    r = workspace.anchor_replace(code, str(a.get("old_string") or ""),
                                 str(a.get("new_string") or ""), read_hint="get_script")
    if not r["ok"]:
        return r
    errs = codecheck.validate(r["content"])
    if errs:
        return {"ok": False, "error": "补丁后静态校验未通过（脚本未动）：%s" % "；".join(errs[:3])}
    resp = _bridge_tool("updateScript", sid, r["content"])
    if resp.get("ok"):
        resp["hint"] = "已打补丁。继续下一段填充，或 run_script 试跑验证"
    return resp


@tool("rollback_script", "把脚本回滚到历史版本（改坏脚本后的修复手段）：旧版内容从版本历史取出作为一次新修改落盘——当前版本自动进历史（天然可再回滚），落盘前照常过静态校验。不传 timestamp 默认回滚到最近一个历史版本", {
    "id": {"type": "integer", "description": "脚本 id"},
    "timestamp": {"type": "integer", "description": "可选：目标版本时间戳（不传=最近一个历史版本；可用版本清单在返回的 versions 里）"}},
    ["id"], "回滚脚本")
def _ti_rollback_script(a):
    try:
        sid = int(a.get("id") or 0)
    except (TypeError, ValueError):
        return {"ok": False, "error": "缺脚本 id"}
    lst = _bridge_tool("listScriptVersions", sid)
    if not lst.get("ok"):
        return lst
    versions = lst.get("versions") or []
    if not versions:
        return {"ok": False, "error": "「%s」没有历史版本可回滚（版本历史在每次修改时自动留存）"
                                      % (lst.get("name") or sid)}
    ts = a.get("timestamp")
    if ts in (None, ""):
        target = versions[0]   # 最新历史版本（桥返回已按时间倒序）
    else:
        try:
            ts = int(ts)
        except (TypeError, ValueError):
            return {"ok": False, "error": "timestamp 必须是整数毫秒时间戳"}
        target = next((v for v in versions if int(v.get("timestamp") or 0) == ts), None)
        if target is None:
            return {"ok": False, "error": "历史版本不存在 timestamp=%s（可用：%s）" % (
                ts, "、".join(str(v.get("timestamp")) for v in versions[:5]))}
    ver = _bridge_tool("getScriptVersion", sid, int(target.get("timestamp") or 0))
    if not ver.get("ok"):
        return ver
    code = str(ver.get("content") or "")
    # codecheck 照常：历史版本同样过静态校验才落盘（防把坏版本滚回去）
    errs = codecheck.validate(code)
    if errs:
        return {"ok": False, "error": "回滚取消：历史版本（timestamp=%s）静态校验未通过：%s"
                                      % (ver.get("timestamp"), "；".join(errs[:3]))}
    # 回滚 = 把历史内容作为一次新 update：saveContent 内置快照把当前版自动存进历史（可再回滚）
    resp = _bridge_tool("updateScript", sid, code)
    if resp.get("ok"):
        try:
            when = time.strftime("%m-%d %H:%M", time.localtime(int(ver.get("timestamp") or 0) / 1000))
        except Exception:
            when = str(ver.get("timestamp"))
        resp["message"] = "已回滚「%s」到 %s 的版本（%d 字符）；被替换的版本已自动存入版本历史，可再次回滚" % (
            resp.get("name") or sid, when, len(code))
        resp["hint"] = "立即 run_script 试跑验证回滚后的脚本可用"
    return resp


@tool("run_script", "立即运行一个脚本并拿到输出（同步等待结束）", {
    "id": {"type": "integer"},
    "params": {"type": "object", "description": "脚本参数（可选，键值均为字符串）。目标脚本有 params 声明时必须按其 key/类型/必填项填写，禁止瞎编参数名；用户指令里的数值/地点/时间等实体应提取为参数"}},
    ["id"], "运行脚本")
def _ti_run_script(a):
    return _run_script_tool(a)


@tool("stop_execution", "停止正在运行的脚本/任务：不带 log_id 停掉除你自己外的全部运行中任务；带 log_id 只停那一个（log_id 从执行类工具返回的 logId 拿，如 ws_run 的结果）。JS 任务可安全停止；Python 任务与你同处一个运行环境，停它会把你一起停掉——所以对 Python 目标只说明不动手，让用户说「停止」走本地快速停止", {
    "log_id": {"type": "integer", "description": "可选：运行日志 id（ws_run 等执行结果的 logId）"}},
    [], "停止运行")
def _ti_stop_execution(a):
    return _stop_execution_tool(a)


@tool("read_logs", "查运行日志（排障入口，只读）：不带 log_id 列最近运行（id/脚本名/状态/触发类型/开始时间）；带 log_id 读该次运行的输出（超长截尾并标 truncated）。「某脚本最近跑得怎样/上次为什么失败/定时任务跑没跑」用它，别凭印象答", {
    "log_id": {"type": "integer", "description": "运行日志 id（列表模式返回的 id；不传=列最近运行）"},
    "limit": {"type": "integer", "description": "列表条数（仅列表模式生效），默认 50，上限 50"}},
    [], "查运行日志")
def _ti_read_logs(a):
    raw = a.get("log_id")
    log_id = 0
    if raw is not None and str(raw).strip() != "":
        try:
            log_id = int(raw)
        except (TypeError, ValueError):
            return {"ok": False, "error": "log_id 必须是整数"}
    try:
        limit = int(a.get("limit") or 50)
    except (TypeError, ValueError):
        limit = 50
    return _bridge_tool("readLogs", log_id, limit)


def _stop_execution_tool(args):
    """B1 停止面：桥到主进程 ExecutionBus.stopExecution（经 bridge.agent listRunning/stopExecution）。
    自杀防护：自己任务的 logId（taskctx 归属）直接排除/拒绝；agent 工具层仍保守跳过 Python 目标
    （只如实说明不动手，任务级取消由 UI/总线发起）。"""
    my_log = taskctx.get()
    resp = _bridge_tool("listRunning")
    if not resp.get("ok"):
        return resp
    rows = [r for r in (resp.get("running") or []) if r.get("logId") != my_log]
    raw = args.get("log_id")
    if raw is not None and str(raw).strip() != "":
        try:
            want = int(raw)
        except (TypeError, ValueError):
            return {"ok": False, "error": "log_id 必须是整数"}
        if my_log is not None and want == my_log:
            return {"ok": False, "error": "log_id=%s 是本助手自己当前的任务：停它等于停我，不动手；"
                                          "要停我请直接说「停止」" % want}
        targets = [r for r in rows if r.get("logId") == want]
        if not targets:
            return {"ok": False, "error": "log_id=%s 不在运行中（已结束或不存在）" % want}
    else:
        targets = rows
    if not targets:
        return {"ok": True, "stopped": [], "note": "当前没有别的运行中任务"}
    stopped, skipped = [], []
    for r in targets:
        if r.get("isJs"):
            res = _bridge_tool("stopExecution", int(r["logId"]))
            stopped.append({"logId": r.get("logId"), "name": r.get("name"),
                            "ok": bool(res.get("ok")), "error": res.get("error") or ""})
        else:
            skipped.append({"logId": r.get("logId"), "name": r.get("name")})
    out = {"ok": True, "stopped": stopped}
    if skipped:
        names = "、".join("《%s》" % (s.get("name") or s.get("logId")) for s in skipped)
        out["skipped_python"] = skipped
        out["note"] = ("%s 跑在 Python 运行环境（本助手也在其中）：停它会把我自己一起停掉，所以没动手；"
                       "确认要停请直接说「停止」（本地快速停止立即生效，全部任务一起停）或到日志页手动停止" % names)
    else:
        done = len([s for s in stopped if s["ok"]])
        out["note"] = "已停止 %d 个任务" % done if done else "停止请求未生效，详见 stopped 各项 error"
    return out


@tool("list_triggers", "列出全部触发器（id/scriptId/类型/启停/配置）", label="查看触发器")
def _ti_list_triggers(_a):
    return _bridge_tool("listTriggers")


@tool("create_trigger", "给脚本挂触发器", {
    "script_id": {"type": "integer"},
    "type": {"type": "string", "enum": ["SCHEDULE", "EVENT", "NOTIFICATION", "PY_EVENT"]},
    "config": {"type": "object", "description": 'SCHEDULE:{"cron":"0 8 * * *"}，农历定时用 "lunar:月-日 HH:MM"（如 lunar:8-15 09:00 即八月十五）；EVENT:{"event":"power_connected"}，地理围栏 {"event":"geofence","lat":31.23,"lng":121.47,"radius_m":500,"transition":"enter|exit|both","dwell_sec":0}；NOTIFICATION:{"packages":["com.tencent.mm"],"keyword":"可选"}；PY_EVENT:{"topic":"主题"}'}},
    ["script_id", "type", "config"], "创建触发器")
def _ti_create_trigger(a):
    typ = str(a.get("type") or "").strip().upper()
    if typ == "SCHEDULE":
        # E2 同款质量门（create_skill 先例）：cron 合法性全量校验，非法直接报错不落库；
        # lunar: 前缀由 cron_helper 内部转 lunar_helper.validate（农历表），天然豁免 croniter
        cron = str((a.get("config") or {}).get("cron") or "").strip()
        if cron:
            import cron_helper
            if not cron_helper.validate(cron):
                return {"ok": False,
                        "error": "cron 非法：%s（应为 5 段 cron「分 时 日 月 周」或 lunar:月-日 HH:MM）" % cron}
        # cron 为空不预拦：落桥后 Kotlin 侧回「SCHEDULE 缺 cron」（单一缺参口径不双写）
    return _bridge_tool("createTrigger", int(a.get("script_id") or 0), str(a.get("type") or ""),
                        json.dumps(a.get("config") or {}, ensure_ascii=False))


@tool("toggle_trigger", "启用/停用一个触发器", {
    "id": {"type": "integer"}, "enabled": {"type": "boolean"}}, ["id", "enabled"], "切换触发器")
def _ti_toggle_trigger(a):
    return _bridge_tool("setTriggerEnabled", int(a.get("id") or 0), bool(a.get("enabled")))


@tool("create_agent_trigger", "创建实时 agent 触发器（A4）：事件到达时不跑脚本，由你按 instruction 亲自多步处置（提取内容/操作屏幕/回复/写记忆等），你会先自行判断值不值得处理，不值得直接结束；同一触发器 5 分钟冷却防风暴。只用于事件到达后需要你动手处置的场景（如「收到取件码就存进记忆并通知我」）；只是判断+提醒的持续盯着需求用 watch_create（轻量：单次判定，不用起完整 agent）；定时类 agent 任务用 create_skill（可带定时）", {
    "instruction": {"type": "string", "description": "实时任务指令（如：提取取件码/快递单号存进记忆并通知我）"},
    "type": {"type": "string", "enum": ["EVENT", "NOTIFICATION", "PY_EVENT"]},
    "config": {"type": "object", "description": "EVENT={event:'power_connected'}；NOTIFICATION={packages:['com.tencent.mm'],keyword?}；PY_EVENT={topic:'主题'}"}},
    ["instruction", "type", "config"], "建实时触发器")
def _ti_create_agent_trigger(a):
    import json as _json
    return _bridge_tool("createAgentTrigger", (a.get("instruction") or "").strip(),
                        (a.get("type") or "").strip().upper(),
                        _json.dumps(a.get("config") or {}, ensure_ascii=False))


# ─── Watch 观察项（运行时原语：持续观察资源→条件语义→动作；docs/Watch运行时原语方案.md） ───
# 与触发器互补：触发器=被动事件响应（"发生了 X"），Watch=主动状态观察（"X 是否处于/变为某状态"）。
# 配置合法性由 Kotlin 桥（WatchCore.parseConfig）整条校验，非法不落库——这里只透传不重复造轮子。

# watch_create 的 config 参数契约说明（与方案文档 §3.2 同步维护；向量对拍 tools/tests/vectors/watch_config.json）
_WATCH_CONFIG_DESC = (
    "观察配置："
    "{semantic:'becomes'|'remains'|'changes',  // becomes=条件 false→true 沿触发（数值跨越阈值用它）；"
    "remains=连续成立 remainMinutes 分钟才触发；changes=观察键发生变化"
    " [, remainMinutes:10],"
    " conditions:[{key:'level',op:'lt',value:20}],  // AND 谓词；op: eq/ne/gt/gte/lt/lte/contains/exists；"
    " [semantic_query:'自然语言判定问题'],  // LLM 语义判定（fail-closed，先过 conditions 预筛省成本）；"
    "   web:// 观察时它是巡查判定问题本身（如「这个商品是否降到 500 以下」）"
    " action:{type:'notify',message:'电量低：{level}%'}  或 {type:'script',scriptId:N} 或 {type:'workflow',workflowId:N},"
    " policy:{cooldownMinutes:60,maxPerDay:5,silent:false}}")


@tool("world_state", "世界状态一次聚合：最近来往的微信会话与联系人、App 使用时长 Top、常去地点、组织、当前关注事项与未闭环事务、电量。回答「最近跟谁有来往」「现在该关注什么」「我的世界现在什么样」直接调它，不用翻 timeline/notify 历史", label="世界状态")
def _ti_world_state(_a):
    from pyext import world
    return world.world_state()


@tool("world_rename", "重命名世界实体：把地点网格（world_state 返回的 entity id）标成「家/公司」、给会话改可读备注名。身份与历史提及全保留，旧名自动进别名", {
    "entity_id": {"type": "string", "description": "实体 id（world_state 返回，如 place:39.904,116.407）"},
    "name": {"type": "string", "description": "新名字（如「家」「公司」「张三」）"}}, ["entity_id", "name"], "世界实体改名")
def _ti_world_rename(a):
    from pyext import world
    return world.rename((a.get("entity_id") or "").strip(), (a.get("name") or "").strip())


@tool("watch_list", "列出全部 Watch 观察项（id/名称/资源/启停/配置/最近判定 evidence）", label="查看 Watch")
def _ti_watch_list(_a):
    return _bridge_tool("watchList")


@tool("watch_create", "创建 Watch：持续观察一个资源（设备/通知/网页/HTTP/数据空间/工作区文件），条件满足按语义触发动作（通知/脚本/工作流）。"
      "**判断+提醒类的盯着需求一律用本工具**——如「盯着微信通知，重要才提醒」（notify://包名 + semantic_query 写判定问题，通知到达即评、单次轻判定）、"
      "「这个商品降到 500 以下告诉我」（web://）、「服务器不是 200 就通知我」（http://）、「电量低于 20 提醒我」（device://）；"
      "一次性事件用 create_trigger；事件到达需要你多步动手处置的才用 create_agent_trigger。创建前先 watch_list 看是否已有同目的的观察", {
    "name": {"type": "string", "description": "观察项名称（中文短语，如「电量低于20%提醒」）"},
    "resource": {"type": "string", "description": "观察目标 URI：device://battery（键 level/charging）、"
                   "device://network（键 type: wifi/cellular/disconnected/other）、device://screen（键 on）、"
                   "dspace://<空间名>（键=该空间最新一行的字段，如 dspace://notify 的 pkg/title/text）、"
                   "file://ws/<工作区内相对目录>（键 file_count/latest_name/latest_mtime）、"
                   "file://<共享存储绝对路径>（如 file:///sdcard/Download 盯系统下载目录，白名单限 /storage/emulated/0 下）、"
                   "notify://<包名|all>（键 pkg/title/text；通知到达即评，如 notify://com.tencent.mm）、"
                   "web://<页面URL>（无头 agent 打开页面巡查，判定问题写 config.semantic_query，如「这个商品是否降到 500 以下」）、"
                   "http://<接口URL>（键 http_status/body_sha/body_head + JSON 顶层标量；盯价格/服务器状态）"},
    "poll_minutes": {"type": "integer", "description": "轮询周期分钟（15..1440，缺省 15；秒级响应请改用常驻脚本+PY_EVENT）"},
    "config": {"type": "object", "description": _WATCH_CONFIG_DESC}},
    ["name", "resource", "config"], "创建 Watch")
def _ti_watch_create(a):
    import json as _json
    try:
        poll = int(a.get("poll_minutes") or 15)
    except (TypeError, ValueError):
        poll = 15
    return _bridge_tool("watchCreate", (a.get("name") or "").strip(),
                        (a.get("resource") or "").strip(), poll,
                        _json.dumps(a.get("config") or {}, ensure_ascii=False))


@tool("watch_toggle", "启用/停用一个 Watch 观察项（停用后不再巡查，配置保留）", {
    "id": {"type": "integer"}, "enabled": {"type": "boolean", "description": "缺省 true"}}, ["id"], "启停 Watch")
def _ti_watch_toggle(a):
    return _bridge_tool("watchToggle", int(a.get("id") or 0), bool(a.get("enabled", True)))


# ─── 任务队列（B3：延迟执行/失败退避重试/运行窗口/幂等/任务链；排队≠直跑，可靠执行 substrate） ───

def _parse_job_window(win):
    """运行窗口 "HH:MM-HH:MM" → (startMin, endMin)（起止均为当天分钟数；支持跨夜如 22:00-07:00）。
    空串 → (-1,-1)=不限；形态/越界非法 → None。"""
    win = (win or "").strip()
    if not win:
        return -1, -1
    m = _re.match(r"^(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})$", win)
    if not m:
        return None
    sh, sm, eh, em = (int(m.group(i)) for i in (1, 2, 3, 4))
    if not (0 <= sh <= 23 and 0 <= sm <= 59 and 0 <= eh <= 23 and 0 <= em <= 59):
        return None
    return sh * 60 + sm, eh * 60 + em


@tool("job_enqueue", "把任务排进任务队列（排队≠直跑，适合「下载完再处理/晚间批量/网络抖动自愈」）：支持延迟执行（delay_sec）、失败退避重试（retry+backoff_sec）、运行窗口（window 只在某时段跑，支持跨夜如 22:00-07:00）、幂等键（idem_key 同键不重复排队）、任务链（chain：本任务成功后自动入队下一棒）。kind=script 时 target 是脚本 id；kind=task 时 target 是自定义路径（如 internal:xxx 内置通道）", {
    "kind": {"type": "string", "enum": ["script", "task"]},
    "target": {"type": "string", "description": "kind=script→脚本 id（数字）；kind=task→自定义路径（如 internal:xxx）"},
    "display_name": {"type": "string", "description": "可选：任务显示名"},
    "delay_sec": {"type": "integer", "description": "可选：延迟秒数（默认 0=尽快，仍受运行窗口约束）"},
    "window": {"type": "string", "description": '可选：运行窗口 "HH:MM-HH:MM"（当天分钟，支持跨夜如 "22:00-07:00"），空=不限'},
    "retry": {"type": "integer", "description": "可选：失败退避重试次数（默认 0 不重试）"},
    "backoff_sec": {"type": "integer", "description": "可选：退避基数秒（默认 60，实际等待=min(base*2^n,1800)）"},
    "idem_key": {"type": "string", "description": "可选：幂等键——同键且存活(PENDING/RUNNING)的任务不重复入队，返回既有 id"},
    "chain": {"type": "string", "description": '可选：任务链 JSON（本任务成功后自动入队下一棒）：{"kind","targetKey","displayName"?,"extrasJson"?,"delaySec"?}'},
    "extras_json": {"type": "string", "description": "可选：透传给执行的 extras（JSON 对象串）"}},
    ["kind", "target"], "排队任务")
def _ti_job_enqueue(a):
    kind = (a.get("kind") or "").strip()
    if kind not in ("script", "task"):
        return {"ok": False, "error": "kind 只支持 script|task"}
    target = (a.get("target") or "").strip()
    if not target:
        return {"ok": False, "error": "缺 target"}
    if kind == "script" and not target.isdigit():
        return {"ok": False, "error": "kind=script 时 target 必须是脚本 id（数字，list_scripts 查）"}
    w = _parse_job_window(a.get("window") or "")
    if w is None:
        return {"ok": False, "error": 'window 形如 "22:00-07:00"（起止分钟，支持跨夜），留空=不限'}
    extras = (a.get("extras_json") or "").strip()
    if extras:
        try:
            ej = json.loads(extras)
        except ValueError:
            return {"ok": False, "error": "extras_json 不是合法 JSON（应为 JSON 对象串）"}
        # 安全不变量（_auto_allow 注释同源）：extras 由发起方构造，agent 不得经 job_enqueue
        # 自带免确认/回写通道键——剥除后入队，防止"一次 mid 确认兑换无头免确认执行面"
        stripped = [k for k in ("auto_allow", "voice_config", "chat_post", "chat_silent", "force_agent") if k in ej]
        if stripped:
            for k in stripped:
                ej.pop(k, None)
            extras = json.dumps(ej, ensure_ascii=False)
    chain = a.get("chain") or ""
    if isinstance(chain, dict):
        chain = json.dumps(chain, ensure_ascii=False)
    chain = str(chain).strip()
    if chain:
        try:
            cj = json.loads(chain)
        except ValueError:
            return {"ok": False, "error": "chain 不是合法 JSON"}
        if cj.get("kind") not in ("script", "task") or not str(cj.get("targetKey") or "").strip():
            return {"ok": False, "error": 'chain 需含 kind(script|task) 与 targetKey（displayName/extrasJson/delaySec 可选）'}
    return _bridge_tool("jobEnqueue", kind, target, str(a.get("display_name") or ""),
                        int(a.get("delay_sec") or 0), w[0], w[1],
                        int(a.get("retry") or 0), int(a.get("backoff_sec") or 60),
                        str(a.get("idem_key") or ""), chain, extras)


@tool("job_list", "查看任务队列（B3：排队/在跑/已完成/失败/已取消，含 runAt/retryCount/lastError 等）", {
    "status": {"type": "string", "description": "可选：按状态筛选（PENDING/RUNNING/DONE/FAILED/CANCELLED），空=全部", "enum": ["PENDING", "RUNNING", "DONE", "FAILED", "CANCELLED", ""]}},
    [], "查看任务队列")
def _ti_job_list(a):
    return _bridge_tool("jobList", str(a.get("status") or "").strip())


@tool("job_cancel", "取消一个排队中/运行中的任务（B3：PENDING 直接取消；RUNNING 会先停对应执行）", {
    "job_id": {"type": "integer", "description": "任务 id（job_list 查）"}},
    ["job_id"], "取消任务")
def _ti_job_cancel(a):
    return _bridge_tool("jobCancel", int(a.get("job_id") or 0))


@tool("list_workflows", "列出全部工作流（id/名称/描述）", label="查看工作流")
def _ti_list_workflows(_a):
    return _bridge_tool("listWorkflows")


@tool("run_workflow", "立即运行一个工作流并拿到结果摘要（同步等待结束）", {
    "id": {"type": "integer"}}, ["id"], "运行工作流")
def _ti_run_workflow(a):
    return _run_workflow_tool(a)


@tool("list_nodes", "列出工作流节点库全部节点", label="查看节点库")
def _ti_list_nodes(_a):
    return _bridge_tool("listNodes")


@tool("list_panels", "列出全部控制面板", label="查看面板")
def _ti_list_panels(_a):
    return _bridge_tool("listPanels")


# ─── 面板面（F5：读状态/写状态/点卡；面板文件与状态快照纯文件操作，脚本解析走 bridge） ───

def _scripts_dir():
    import os
    return os.path.join(os.environ.get("HOME", "."), "scripts")


def _panel_files():
    """面板 panel.json 候选（新根 <工作区>/panels 优先 + 旧根 filesDir/scripts 只读兼容——与 Kotlin
    PanelDirs 同源。2026-09 普查实证：旧实现只扫旧根，迁到 <ws>/panels 的新面板 agent 一个都找不到）。"""
    import glob
    import os
    files = glob.glob(os.path.join(os.getcwd(), "panels", "*", "panel.json"))
    files += glob.glob(os.path.join(_scripts_dir(), "*", "panel.json"))
    return files


def _panel_state_dir():
    import os
    return os.path.join(os.environ.get("HOME", "."), "panel_state")


def _find_panel(q):
    """面板显示名/目录名 → (目录名, panel.json 路径)；目录名优先显示名次之。未找到 None。"""
    import os
    q = (q or "").strip()
    if not q:
        return None
    files = _panel_files()
    for pj in files:
        if os.path.basename(os.path.dirname(pj)) == q:
            return os.path.basename(os.path.dirname(pj)), pj
    for pj in files:
        try:
            with open(pj, encoding="utf-8") as f:
                if json.load(f).get("name") == q:
                    return os.path.basename(os.path.dirname(pj)), pj
        except Exception:
            continue
    return None


def _read_panel_state(panel_id):
    """读面板状态快照（坏文件回空结构；与 pyassist/panel.py 同语义）。"""
    import os
    path = os.path.join(_panel_state_dir(), panel_id + ".json")
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            data.setdefault("values", {})
            data.setdefault("log", [])
            return data
    except Exception:
        pass
    return {"values": {}, "log": []}


def _write_panel_state_values(panel_id, kv):
    """写状态键值：与 pyassist/panel.py 同一把 .lock 旁车文件锁（fcntl.lockf 跨进程互斥）+ tmp 原子写。"""
    import fcntl
    import os
    d = _panel_state_dir()
    os.makedirs(d, exist_ok=True)
    path = os.path.join(d, panel_id + ".json")
    lockf = None
    try:
        try:
            lockf = open(path + ".lock", "w")
            fcntl.lockf(lockf, fcntl.LOCK_EX)
        except Exception:
            lockf = None  # 锁不可用退化为尽力而为（与 panel.py 降级一致）
        data = _read_panel_state(panel_id)
        data["values"].update({str(k): str(v) for k, v in kv.items()})
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, path)
        return True
    finally:
        if lockf is not None:
            try:
                fcntl.lockf(lockf, fcntl.LOCK_UN)
                lockf.close()
            except Exception:
                pass


_ON_WORDS = {"true", "on", "1", "yes"}   # 与 Kotlin PanelState.isOn 词表一致


@tool("get_panel_state", "读取一个面板的实时状态键值与面板日志尾部（面板显示名或目录名定位）", {
    "panel": {"type": "string", "description": "面板显示名或目录名"}}, ["panel"], "读面板状态")
def _ti_get_panel_state(a):
    hit = _find_panel(a.get("panel"))
    if not hit:
        return {"ok": False, "error": "面板不存在（先 list_panels 看有哪些）"}
    data = _read_panel_state(hit[0])
    return {"ok": True, "panel": hit[0], "values": data["values"], "log_tail": data["log"][-10:]}


@tool("set_panel_state", "写面板状态键值（卡面立即刷新；key 对应卡片绑定的 stateKey/binding）", {
    "panel": {"type": "string"}, "key": {"type": "string", "description": "状态键"},
    "value": {"type": "string", "description": "状态值（开关类用 true/false）"}}, ["panel", "key", "value"], "写面板状态")
def _ti_set_panel_state(a):
    hit = _find_panel(a.get("panel"))
    if not hit:
        return {"ok": False, "error": "面板不存在（先 list_panels）"}
    key = str(a.get("key") or "").strip()
    if not key:
        return {"ok": False, "error": "缺 key"}
    value = str(a.get("value") or "")
    ok = _write_panel_state_values(hit[0], {key: value})
    return {"ok": ok, "panel": hit[0], "key": key, "value": value}


@tool("run_panel_card", "触发面板上一张绑定脚本的卡（toggle 卡自动取反并落盘，action 卡直接执行），等同当面点这张卡", {
    "panel": {"type": "string"}, "card": {"type": "string", "description": "卡片 id 或 label"}}, ["panel", "card"], "点面板卡")
def _ti_run_panel_card(a):
    import contextlib
    import io
    import os
    hit = _find_panel(a.get("panel"))
    if not hit:
        return {"ok": False, "error": "面板不存在（先 list_panels）"}
    panel_id, pj = hit
    try:
        with open(pj, encoding="utf-8") as f:
            spec = json.load(f)
    except Exception as e:
        return {"ok": False, "error": "面板定义解析失败: %s" % e}
    card = None
    for sec in spec.get("sections") or []:
        for c in sec.get("cards") or []:
            if isinstance(c, dict) and (c.get("id") == a.get("card") or c.get("label") == a.get("card")):
                card = c
                break
    if card is None:
        return {"ok": False, "error": "卡片不存在: %s（卡片 id/label 见面板编辑器）" % a.get("card")}
    if card.get("type") not in ("toggle", "action") or not (card.get("script") or "").strip():
        return {"ok": False, "error": "该卡未绑定脚本，不可执行"}
    resolved = json.loads(_agent_api().resolvePanelScript(os.path.dirname(pj), card["script"]))
    if not resolved.get("ok") or not resolved.get("exists"):
        return {"ok": False, "error": "脚本不存在: %s" % card["script"]}
    extras = {str(k): str(v) for k, v in (card.get("fixed") or {}).items()}
    extras["trigger"] = "agent"
    extras["__panel_id"] = panel_id
    extras["__panel_state_dir"] = _panel_state_dir()
    toggled = None
    if card.get("type") == "toggle":
        # 主状态键：stateKey→binding→id（与 PanelState.primaryKey 同序）；取反乐观落盘
        pk = (card.get("stateKey") or card.get("binding") or card.get("id") or "").strip()
        cur = _read_panel_state(panel_id)["values"].get(pk)
        new_val = str((cur or "").strip().lower() not in _ON_WORDS)
        if pk:
            _write_panel_state_values(panel_id, {pk: new_val})
        if (card.get("binding") or "").strip():
            extras[card["binding"].strip()] = new_val
        toggled = new_val
    import runner
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            ok, err = runner.run_script(resolved["path"], json.dumps(extras, ensure_ascii=False), 0)
    except Exception as e:
        return {"ok": False, "error": "执行异常: %s" % e}
    out = (buf.getvalue() + ("\n" + err if err else "")).strip()
    return {"ok": bool(ok), "card": card.get("id"), "toggled_to": toggled,
            "output": out[-1200:] or "（无输出）", "error": err or ""}


# ─── WebApp 容器（P3：AI 生成完整应用——manifest+前端+双引擎脚本；纯文件落盘，UI ON_RESUME 重扫即见） ───

_WEBAPP_PERMS = {"run_script", "state", "notify", "toast", "clipboard", "vibrate", "popup", "file", "vdb", "net"}  # 与 Kotlin WebAppPerms.ALL 同词表（test_webapp_perms.py 漂移守卫）
_WEBAPP_TEXT_EXTS = {"js", "jsx", "mjs", "py", "json", "html", "css", "md", "txt"}

# 壳页 importmap 内置别名（壳 JS 模块无需声明 deps）
_WEBAPP_BARE_BUILTIN = {"preact", "preact/hooks", "htm", "primitive", "react", "react-dom", "react-dom/client",
                        "appkit", "ui"}  # WebApp 2.0 内核：appkit=/shell/appkit.js，ui=/shell/ui/index.js

# 已知坏依赖形态：默认 +esm 重打包对这些包静默坏（跨包 instanceof 被拆废，画布 0 像素无报错——真机踩过），
# 必须用子路径形态直取官方打包产物。key=裸包名，value=正确形态示例
_WEBAPP_BAD_DEPS = {
    "echarts": "echarts/dist/echarts.esm.min.js",
}

import re as _re

# 静态 import 提取：from 'x' / import 'x' / import('x'（动态）；裸标识符才算依赖（相对/绝对路径不算）
_IMPORT_RE = _re.compile(r"""^\s*import\s+(?:[^'"]+?\s+from\s+)?['"]([^'"]+)['"]|"""
                         r"""\bfrom\s+['"]([^'"]+)['"]|"""
                         r"""\bimport\s*\(\s*['"]([^'"]+)['"]""", _re.M)


def _scan_js_imports(code):
    """扫 JS 源码里的裸包导入标识符（跨行 from 形态靠 \bfrom 分支兜）。"""
    out = []
    for m in _IMPORT_RE.finditer(code or ""):
        spec = next(g for g in m.groups() if g)
        if spec.startswith((".", "/")):
            continue
        out.append(spec)
    return out


def _scan_js_rel_imports(code):
    """扫 JS 源码里的相对路径导入（'./x' '../y'，含动态 import）——存在性交叉检查用。"""
    out = []
    for m in _IMPORT_RE.finditer(code or ""):
        spec = next(g for g in m.groups() if g)
        if spec.startswith("."):
            out.append(spec)
    return out


_HTM_IMPORT_RE = _re.compile(r"""import\s+htm\s+from\s+['"]htm['"]""")


def _check_mount_call(code):
    """挂载调用护栏：compat=htm 的入口脚本必须有显式 render(...) 挂载到 DOM（黑屏主因）——
    只 export default 不挂载 = 页面空白。宽匹配 render/createRoot/appendChild 任一。
    WebApp 2.0 骨架豁免：import appkit 的文件由 createApp 内部挂载（入口）或是被路由懒加载的
    页面模块（只 export default 组件，本就不该自己挂载）。
    返回错误字符串或 None。"""
    code = code or ""
    if _re.search(r"""from\s+['"]appkit['"]""", code):
        return None
    # 挂载调用形态：render(html`...` 开头（顶层调用），排除 class 的 render(props) 生命周期方法
    has_mount = _re.search(r"\brender\s*\(\s*(html|<|htm)", code) or \
        _re.search(r"createRoot|\.appendChild\(", code)
    if has_mount:
        return None
    # 组件式入口特征（export default + html 模板/class 组件）且全程无挂载 → 白屏（真实踩过）
    if "export default" in code and ("html`" in code or "class " in code or "extends Component" in code):
        return "缺挂载调用——入口只有 export default 不会显示任何东西；需要末尾 render(html`<${App} />`, document.getElementById('root'))"
    return None


def _check_htm_import(code):
    """htm 用法静态护栏：源码用了 htm.bind 却没有 `import htm from 'htm'` → 页面白屏（htm is not defined）。
    htm 是内置裸包（importmap 有映射），但仍需文件头显式 import，模型最常漏的就是这一行。
    返回错误字符串或 None。"""
    code = code or ""
    if "htm.bind(" in code and not _HTM_IMPORT_RE.search(code):
        return "用了 htm.bind 但缺 import htm from 'htm'——htm 是内置包但必须显式导入，漏了就白屏"
    return None


_HOOK_NAMES = ("useState", "useEffect", "useRef", "useMemo", "useCallback")
_HOOK_USE_RE = _re.compile(r"(?<![.\w$])(%s)\s*\(" % "|".join(_HOOK_NAMES))
_HOOK_CLAUSE_RE = _re.compile(r"\bimport\s+([^;'\"`]*?)\s*from\s*['\"]")


def _check_js_hooks(code):
    """Hook 导入护栏：页面用了 useState/useEffect 等却没从任何模块导入 → 渲染时 ReferenceError
    白屏（括号配对检查发现不了未定义标识符，真机反复踩——实测台 6 例中 3 例命中）。
    appkit 已转发 preact/hooks：从 'appkit' 或 'preact/hooks' 导入均算通过。
    use 检测用 (?<![.\\w$]) 排除 P.useState 命名空间形态；注释剔除后扫描（宁可放过不可错杀）。
    返回错误字符串或 None。"""
    raw = code or ""
    stripped = _re.sub(r"//[^\n]*", "", raw)
    used = set(_HOOK_USE_RE.findall(stripped))
    if not used:
        return None
    imported = set()
    for m in _HOOK_CLAUSE_RE.finditer(raw):
        imported |= set(_re.findall(r"\b(%s)\b" % "|".join(_HOOK_NAMES), m.group(1)))
    missing = used - imported
    if not missing:
        return None
    miss = "、".join(sorted(missing))
    return ("用了 %s 但没有 import 导入它（渲染时必白屏）。appkit 已转发 preact/hooks："
            "把 %s 加进 import { html, useState } from 'appkit'，"
            "或单独 import { %s } from 'preact/hooks'" % (miss, miss, miss))


def _sanity_check_js(code):
    """JS 语法粗检（无引擎环境的最弱防线，宁可放过不可错杀只报明显问题）：
    括号/方括号/花括号配对扫描（字符串/模板串/行注释/块注释感知，模板内 ${} 递归计括号）。
    返回错误列表（空=通过）。"""
    errs = []
    stack = []
    pairs = {")": "(", "]": "[", "}": "{"}
    i, n = 0, len(code)
    quote = None       # 当前字符串引号（' " `）
    esc = False
    line_c = False     # // 行注释
    block_c = False    # /* */ 块注释
    line = 1
    while i < n:
        ch = code[i]
        nxt = code[i + 1] if i + 1 < n else ""
        if ch == "\n":
            line += 1
            line_c = False
            i += 1
            continue
        if line_c:
            i += 1
            continue
        if block_c:
            if ch == "*" and nxt == "/":
                block_c = False
                i += 2
            else:
                i += 1
            continue
        if quote:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == quote:
                quote = None
            i += 1
            continue
        if ch == "/" and nxt == "/":
            line_c = True; i += 2; continue
        if ch == "/" and nxt == "*":
            block_c = True; i += 2; continue
        if ch in "'\"`":
            quote = ch; i += 1; continue
        if ch in "([{":
            stack.append((ch, line))
        elif ch in ")]}":
            if not stack or stack[-1][0] != pairs[ch]:
                errs.append("第 %d 行：%s 括号不配对" % (line, ch))
                if len(errs) >= 3:
                    return errs
            else:
                stack.pop()
        i += 1
    if quote:
        errs.append("字符串/模板串未闭合（%s 起于文末）" % quote)
    if block_c:
        errs.append("块注释未闭合")
    for ch, ln in stack[-3:]:
        errs.append("第 %d 行：%s 未闭合" % (ln, ch))
    return errs[:3]


def _ws_root():
    """工作区根（跟随 App 侧 WorkspaceManager 当前根；实现见 pyext/workspace.py ws_root）。"""
    from pyext import workspace as _w
    return _w.ws_root()


def _webapps_dir():
    """WebApp 容器根（`<工作区>/webapps`；产物归工作区 P1 起新建一律落这里）。"""
    import os
    return os.path.join(_ws_root(), "webapps")


def _legacy_webapps_dir():
    """旧位置容器根（filesDir/webapps，只读兼容：未迁入的容器原地可用）。"""
    import os
    return os.path.join(os.environ.get("HOME", "."), "webapps")


def _webapp_appdir(app):
    """容器目录解析：先工作区根，再旧位置；都不在回工作区根路径（新建默认位）。"""
    import os
    ws = os.path.join(_webapps_dir(), app)
    if os.path.isdir(ws):
        return ws
    legacy = os.path.join(_legacy_webapps_dir(), app)
    return legacy if os.path.isdir(legacy) else ws


def _sanitize_webapp_relpath(p, extra_exts=None):
    """容器内相对路径消毒：禁绝对路径/.. 逃逸/反斜杠；必须文本扩展名（extra_exts 给只读面
    追加可读扩展名，如 read_webapp_file 读 logs/runtime.log——写入面不带）。合法返回规范化路径，否则 None。"""
    import os
    p = (p or "").strip().replace("\\", "/").lstrip("/")
    if not p or ".." in p.split("/"):
        return None
    ext = p.rsplit(".", 1)[-1].lower() if "." in p else ""
    if ext not in _WEBAPP_TEXT_EXTS and not (extra_exts and ext in extra_exts):
        return None
    return os.path.normpath(p)


def _validate_webapp(name, manifest, files):
    """create_webapp/scaffold_webapp 落盘前校验。返回错误字符串列表（空=通过）。"""
    import os
    import re
    errs = []
    if not (name or "").strip():
        errs.append("缺应用名")
    if not isinstance(manifest, dict):
        return errs + ["manifest 必须是对象"]
    if (manifest.get("compat") or "htm") not in ("htm", "babel"):
        errs.append("compat 只能 htm/babel")
    bad = [p for p in (manifest.get("permissions") or []) if p not in _WEBAPP_PERMS]
    if bad:
        errs.append("permissions 含非法项：%s（可选 %s）" % (bad, sorted(_WEBAPP_PERMS)))
    for k, v in (manifest.get("deps") or {}).items():
        if not re.match(r"^\d+\.\d+\.\d+$", str(v)):
            errs.append("依赖 %s 必须 pin 精确版本（如 0.180.0），当前：%s" % (k, v))
        if k in _WEBAPP_BAD_DEPS:
            errs.append("依赖 %s 的默认 +esm 重打包在容器里画不出东西（静默坏），请改用子路径形态 \"%s\":\"%s\"" % (
                k, _WEBAPP_BAD_DEPS[k], v))
    net = manifest.get("net_allow")
    if net is not None:
        if not isinstance(net, list):
            errs.append("net_allow 必须是数组")
        else:
            for h in net:
                h = str(h)
                if h != "*" and not re.match(r"^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$", h):
                    errs.append("net_allow 非法域名：%s（要么 \"*\"，要么形如 api.example.com）" % h)
    hosts = manifest.get("net_hosts")
    if hosts is not None:
        # PyAssist.fetch 原生侧出网白名单：精确域名或 *. 后缀通配；不含端口/路径；不支持裸 "*"
        if not isinstance(hosts, list):
            errs.append("net_hosts 必须是数组")
        else:
            for h in hosts:
                h = str(h)
                # 域名/IP 至少一个点（防 "*.com" 这类单段 TLD 通配把半个互联网放进来）；localhost 回环特批
                if h != "localhost" and not re.match(r"^(\*\.)?[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$", h):
                    errs.append("net_hosts 非法域名：%s（形如 api.example.com 或 *.example.com，不含协议/端口/路径）" % h)
            if hosts and "net" not in (manifest.get("permissions") or []):
                errs.append("net_hosts 需要 permissions 声明 \"net\"（声明后首开向用户申请，批准才放行）")
    if not isinstance(files, dict) or not files:
        return errs + ["files 必须是非空对象（相对路径 → 文件内容）"]
    entry = manifest.get("entry") or "index.js"
    total = 0
    js_imports = []   # [(文件, 裸包标识符)]——依赖声明交叉核对用
    for p, c in files.items():
        if _sanitize_webapp_relpath(p) is None:
            errs.append("非法文件路径/类型：%s（限 %s）" % (p, "/".join(sorted(_WEBAPP_TEXT_EXTS))))
            continue
        if not isinstance(c, str):
            errs.append("文件内容必须是字符串：%s" % p)
            continue
        total += len(c)
        if len(c) > 512 * 1024:
            errs.append("单文件超 512KB：%s" % p)
        if p.endswith(".py"):
            errs += ["%s: %s" % (p, e) for e in codecheck.validate(c)[:2]]
        if p.endswith((".js", ".jsx", ".mjs")):
            errs += ["%s: %s" % (p, e) for e in _sanity_check_js(c)[:2]]
            htm_err = _check_htm_import(c)
            if htm_err:
                errs.append("%s: %s" % (p, htm_err))
            hook_err = _check_js_hooks(c)
            if hook_err:
                errs.append("%s: %s" % (p, hook_err))
            if p == entry:   # 挂载护栏只管入口（页面模块只 export default 组件，由路由懒加载挂载）
                mount_err = _check_mount_call(c)
                if mount_err:
                    errs.append("%s: %s" % (p, mount_err))
            js_imports += [(p, s) for s in _scan_js_imports(c)]
    if total > 1024 * 1024:
        errs.append("全部文件合计超 1MB")
    if entry not in files:
        errs.append("入口文件 %s 不在 files 里" % entry)
    # 相对 import 存在性交叉检查：from './x' '../y' 的解析目标必须在 files 集合里
    # （importmap 管不到相对路径，写错文件名浏览器才报 404——落盘前就拦下）
    fileset = set()
    for k in files:
        nk = _sanitize_webapp_relpath(k)
        if nk:
            fileset.add(nk)
    for p, c in files.items():
        if not p.endswith((".js", ".jsx", ".mjs")):
            continue
        base = os.path.dirname(_sanitize_webapp_relpath(p) or p)
        for spec in _scan_js_rel_imports(c):
            tgt = os.path.normpath(os.path.join(base, spec))
            if tgt.startswith(".."):
                errs.append("%s 的相对导入 '%s' 逃逸了容器根目录" % (p, spec))
            elif tgt not in fileset:
                errs.append("%s 导入了不存在的文件 '%s'（解析为 %s）——相对 import 必须指向 files 里真实存在的文件（含扩展名）" % (p, spec, tgt))
    # 依赖交叉核对：裸包导入必须精确等于某个 deps 键（importmap 精确匹配，没有就没有）
    deps = manifest.get("deps") or {}
    for p, s in js_imports:
        if s not in _WEBAPP_BARE_BUILTIN and s not in deps:
            hint = ""
            if s in _WEBAPP_BAD_DEPS:
                hint = "（注意该包要用子路径形态 \"%s\"）" % _WEBAPP_BAD_DEPS[s]
            errs.append("%s 导入了未声明依赖 '%s'%s——importmap 只认 manifest.deps 里声明的包，请补上并 pin 精确版本" % (p, s, hint))
    return errs


@tool("create_webapp", "旧单文件形态创建 WebApp 应用容器（新架构多文件工程用 scaffold_webapp）：React/htm 前端 + 容器内 Python/JS 脚本 + npm 依赖；脚本页下拉「应用」标签可见，打开时自动装依赖并向用户申请桥权限", {
    "name": {"type": "string", "description": "应用名（目录名=唯一 appId，重名自动加序号）"},
    "manifest": {"type": "object", "description": "清单：{icon, entry=index.js, compat=htm, deps={包:精确版本}, pip_deps=[], permissions=[用到的桥权限], net_hosts=[PyAssist.fetch 域名白名单（精确 example.com 或后缀通配 *.example.com；配了就必须在 permissions 声明 net）]}"},
    "files": {"type": "object", "description": "相对路径 → 完整文件内容；必须含入口文件"}},
    ["name", "manifest", "files"], "创建应用")
def _ti_create_webapp(a):
    import os
    import re
    name = str(a.get("name") or "").strip()
    manifest = a.get("manifest")
    files = a.get("files")
    errs = _validate_webapp(name, manifest, files)
    if errs:
        return {"ok": False, "error": "校验未通过：%s" % "；".join(errs[:4])}
    base = re.sub(r"[/\\]", "_", name).replace("..", "_")
    root = _webapps_dir()
    os.makedirs(root, exist_ok=True)
    legacy_root = _legacy_webapps_dir()
    dir_name = base
    seq = 2
    while os.path.exists(os.path.join(root, dir_name)) or os.path.exists(os.path.join(legacy_root, dir_name)):
        dir_name = "%s(%d)" % (base, seq)
        seq += 1
    appdir = os.path.join(root, dir_name)
    manifest = dict(manifest)
    manifest["name"] = manifest.get("name") or dir_name
    for k, dv in (("icon", "🌐"), ("entry", "index.js"), ("compat", "htm"),
                  ("deps", {}), ("pip_deps", []), ("permissions", [])):
        manifest.setdefault(k, dv)
    try:
        for rel, content in files.items():
            fp = os.path.join(appdir, _sanitize_webapp_relpath(rel))
            os.makedirs(os.path.dirname(fp), exist_ok=True)
            with open(fp, "w", encoding="utf-8") as f:
                f.write(content)
        with open(os.path.join(appdir, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f, ensure_ascii=False, indent=2)
    except Exception as e:
        return {"ok": False, "error": "落盘失败: %s" % e}
    return {"ok": True, "appId": dir_name,
            "hint": "已创建。含 .py 脚本就用 run_webapp_script 试跑验证；然后告诉用户在 脚本页下拉→应用 里打开"
                    "（首开会自动装 npm 依赖并弹权限申请）"}


def _webapp_entry(appdir):
    """读容器 manifest 的 entry 字段（读不到回退 index.js）——挂载护栏只管入口文件。"""
    import os
    try:
        with open(os.path.join(appdir, "manifest.json"), encoding="utf-8") as f:
            return json.load(f).get("entry") or "index.js"
    except Exception:
        return "index.js"


@tool("write_webapp_file", "修改/新增 WebApp 容器里的一个文件（改 bug 迭代用；保存即生效，下次打开应用就是新版）", {
    "app": {"type": "string", "description": "应用 id（目录名）"},
    "path": {"type": "string", "description": "容器内相对路径"},
    "content": {"type": "string", "description": "完整新内容"}}, ["app", "path", "content"], "改应用文件")
def _ti_write_webapp_file(a):
    import os
    app = str(a.get("app") or "").strip()
    appdir = _webapp_appdir(app)
    if not os.path.isdir(appdir):
        return {"ok": False, "error": "应用不存在：%s" % app}
    rp = _sanitize_webapp_relpath(a.get("path"))
    if rp is None:
        return {"ok": False, "error": "非法文件路径/类型（限 %s）" % "/".join(sorted(_WEBAPP_TEXT_EXTS))}
    content = a.get("content")
    if not isinstance(content, str) or not content:
        return {"ok": False, "error": "content 必须是非空字符串"}
    if len(content) > 512 * 1024:
        return {"ok": False, "error": "单文件超 512KB"}
    if rp.endswith(".py"):
        errs = codecheck.validate(content)
        if errs:
            return {"ok": False, "error": "静态校验未通过：%s" % "；".join(errs[:3])}
    if rp.endswith((".js", ".jsx", ".mjs")):
        errs = _sanity_check_js(content)
        htm_err = _check_htm_import(content)
        if htm_err:
            errs = errs + [htm_err]
        if rp == _webapp_entry(appdir):   # 挂载护栏只管入口（页面模块由 createApp 路由挂载）
            mount_err = _check_mount_call(content)
            if mount_err:
                errs = errs + [mount_err]
        if errs:
            return {"ok": False, "error": "JS 粗检未通过：%s" % "；".join(errs[:3])}
    if rp == "manifest.json":
        try:
            m = json.loads(content)
        except Exception as e:
            return {"ok": False, "error": "manifest 不是合法 JSON: %s" % e}
        merrs = _validate_webapp("x", m, {m.get("entry") or "index.js": "x"})
        if merrs:
            return {"ok": False, "error": "manifest 校验未通过：%s" % "；".join(merrs[:3])}
    fp = os.path.join(appdir, rp)
    os.makedirs(os.path.dirname(fp), exist_ok=True)
    try:
        with open(fp, "w", encoding="utf-8") as f:
            f.write(content)
    except Exception as e:
        return {"ok": False, "error": "写入失败: %s" % e}
    return {"ok": True, "path": rp, "hint": "已保存。改了 .py 就 run_webapp_script 试跑验证"}


# ─── WebApp 2.0 骨架（约定式多文件：薄入口 + src/app.js 路由表 + src/pages/ 页件 + store/api 收口） ───

_SCAFFOLD_PAGE_RE = _re.compile(r"^[A-Za-z][A-Za-z0-9 _-]*$")


def _scaffold_pascal(name):
    """页名 → PascalCase 组件/文件名（"data view" → "DataView"）。"""
    parts = _re.split(r"[^A-Za-z0-9]+", name or "")
    return "".join(p[:1].upper() + p[1:] for p in parts if p)


def _scaffold_slug(name):
    """页名 → 路由路径段（"data view" → "data-view"）。"""
    s = _re.sub(r"[^A-Za-z0-9]+", "-", (name or "").lower()).strip("-")
    return s or "page"


def _scaffold_files(pages, description=""):
    """生成 WebApp 2.0 骨架 files dict（与 Kotlin WebAppStore.create 模板同构，改一边必须同步另一边）。"""
    routes = []
    for i, p in enumerate(pages):
        path = "/" if i == 0 else "/" + _scaffold_slug(p)
        routes.append((path, _scaffold_pascal(p)))
    route_lines = "\n".join("  '%s': () => import('./pages/%s.js')," % (path, pc) for path, pc in routes)
    desc = ("（%s）" % description) if description else ""
    files = {
        "index.js": "import { createApp } from 'appkit';\nimport { routes } from './src/app.js';\n\ncreateApp({ routes });\n",
        "src/app.js": "// 路由表%s：加页面 = src/pages/ 新建文件 + 这里加一行\nexport const routes = {\n%s\n};\n" % (desc, route_lines),
        "src/store.js": ("import { createStore } from 'appkit';\n\n"
                         "// 全局状态集中在这里：页面 store.use(key) 订阅，store.set(key, val) 写入\n"
                         "export const store = createStore({\n});\n"),
        "src/api.js": ("import { api } from 'appkit';\n\n"
                       "// 后端调用收口：页面一律从这里调容器脚本，禁止直接 PyAssist.runScript\n"
                       "// 示例：export const load = () => api.py('py/store.py', { action: 'load' });\n"),
        "py/README.md": ("# 后端脚本目录\n\n容器内 Python 脚本放这里（取数/计算/存储）。\n"
                         "页面侧经 src/api.js 的 api.py('py/xxx.py', {...}) 调用；"
                         "脚本输出末行 print 一个 {\"result\": 数据} 即结构化返回。\n"
                         "交付前用 run_webapp_script 试跑验证。\n"),
    }
    for path, pc in routes:
        files["src/pages/%s.js" % pc] = (
            "import { html } from 'appkit';\n"
            "import { AppShell, PageCard } from 'ui';\n\n"
            "// TODO: 填充本页——全局状态从 src/store.js 读，后端调用走 src/api.js 的 facade（禁直接 PyAssist.runScript）\n"
            "export default function %s() {\n"
            "  return html`\n"
            "    <${AppShell} title=\"%s\">\n"
            "      <${PageCard} title=\"待填充\">本页还是骨架占位，按需求填充组件与数据。<//>\n"
            "    <//>`;\n"
            "}\n" % (pc, pc))
    return files


@tool("scaffold_webapp", "搭 WebApp 2.0 骨架容器（约定式多文件：薄入口 + 路由表 + 每页一个桩件 + store/api 样板；之后用 write_webapp_file 逐页填充、patch_webapp_file 改 bug）", {
    "name": {"type": "string", "description": "应用名（目录名=唯一 appId；同名已存在会报错，不会覆盖）"},
    "pages": {"type": "array", "items": {"type": "string"},
              "description": "页名列表（ASCII 字母开头，如 [\"home\",\"stats\"]；第一页挂路由 '/'，其余挂 '/<页名>'）"},
    "deps": {"type": "object", "description": "npm 依赖 {包:精确版本}（可选）"},
    "permissions": {"type": "array", "items": {"type": "string"},
                    "description": "额外桥权限声明（run_script/state 骨架自带，不用写）"},
    "net_allow": {"type": "array", "items": {"type": "string"}, "description": "页面联网域名白名单（可选，默认禁网）"},
    "net_hosts": {"type": "array", "items": {"type": "string"},
                  "description": "PyAssist.fetch 域名白名单（可选；精确 example.com 或后缀通配 *.example.com，不含端口/路径。给了就自动声明 net 权限，页面 fetch 这些域名走原生出网、无 CORS）"},
    "description": {"type": "string", "description": "一句话说明（写进 src/app.js 注释）"}},
    ["name", "pages"], "搭应用骨架")
def _ti_scaffold_webapp(a):
    import os
    import re
    name = str(a.get("name") or "").strip()
    pages = a.get("pages")
    if not isinstance(pages, list) or not pages:
        return {"ok": False, "error": "pages 必须是非空数组（如 [\"home\", \"stats\"]）"}
    clean = []
    for p in pages:
        p = str(p or "").strip()
        if not _SCAFFOLD_PAGE_RE.match(p):
            return {"ok": False, "error": "页名必须 ASCII 字母开头（可含数字/空格/_/-）：%r" % p}
        if _scaffold_pascal(p) in [_scaffold_pascal(x) for x in clean]:
            return {"ok": False, "error": "页名重复：%s" % p}
        clean.append(p)
    hosts = a.get("net_hosts")
    perms = set(a.get("permissions") or []) | {"run_script", "state"}
    if hosts:
        perms.add("net")   # 给了白名单就自动带 net 权限声明（防「配了 net_hosts 没声明权限」全被拒）
    manifest = {
        "entry": "index.js", "compat": "htm",
        "deps": a.get("deps") or {},
        "pip_deps": [],
        # 骨架的 api.py/usePyState 必然用到 run_script/state——自带声明防「首开不弹授权全被拒」（血泪）
        "permissions": sorted(perms),
    }
    net = a.get("net_allow")
    if net:
        manifest["net_allow"] = net
    if hosts:
        manifest["net_hosts"] = hosts
    files = _scaffold_files(clean, str(a.get("description") or "").strip())
    errs = _validate_webapp(name, manifest, files)
    if errs:
        return {"ok": False, "error": "骨架校验未通过：%s" % "；".join(errs[:4])}
    base = re.sub(r"[/\\]", "_", name).replace("..", "_")
    root = _webapps_dir()
    os.makedirs(root, exist_ok=True)
    appdir = os.path.join(root, base)
    if os.path.exists(appdir) or os.path.exists(os.path.join(_legacy_webapps_dir(), base)):
        return {"ok": False,
                "error": "同名应用已存在：%s（换个名字；要改它用 write_webapp_file/patch_webapp_file）" % base}
    manifest["name"] = base
    manifest["icon"] = "🌐"
    try:
        for rel, content in files.items():
            fp = os.path.join(appdir, _sanitize_webapp_relpath(rel))
            os.makedirs(os.path.dirname(fp), exist_ok=True)
            with open(fp, "w", encoding="utf-8") as f:
                f.write(content)
        with open(os.path.join(appdir, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f, ensure_ascii=False, indent=2)
    except Exception as e:
        return {"ok": False, "error": "落盘失败: %s" % e}
    return {"ok": True, "appId": base,
            "routes": [{"route": "/" if i == 0 else "/" + _scaffold_slug(p),
                        "file": "src/pages/%s.js" % _scaffold_pascal(p)} for i, p in enumerate(clean)],
            "hint": "骨架已就绪：write_webapp_file 逐页填充 src/pages/*.js（一页一文件，≤300 行），"
                    "后端脚本进 py/ 并在 src/api.js 加 facade；每页做完用 verify_webapp（带 route）验收"}


@tool("patch_webapp_file", "局部精确替换 WebApp 容器文件内容（改 bug 首选，比重写整文件稳）：edits=[{old,new}] 逐处替换，old 必须在文件中出现且仅出现一次；整文件重写用 write_webapp_file", {
    "app": {"type": "string", "description": "应用 id（目录名）"},
    "path": {"type": "string", "description": "容器内相对路径"},
    "edits": {"type": "array", "items": {"type": "object"},
              "description": "替换列表：[{old: 原文锚点（须唯一出现）, new: 新文本}]"}},
    ["app", "path", "edits"], "补丁改应用文件")
def _ti_patch_webapp_file(a):
    import os
    app = str(a.get("app") or "").strip()
    appdir = _webapp_appdir(app)
    if not os.path.isdir(appdir):
        return {"ok": False, "error": "应用不存在：%s" % app}
    rp = _sanitize_webapp_relpath(a.get("path"))
    if rp is None:
        return {"ok": False, "error": "非法文件路径/类型（限 %s）" % "/".join(sorted(_WEBAPP_TEXT_EXTS))}
    fp = os.path.join(appdir, rp)
    if not os.path.isfile(fp):
        return {"ok": False, "error": "文件不存在：%s/%s（新建文件请用 write_webapp_file）" % (app, rp)}
    edits = a.get("edits")
    if not isinstance(edits, list) or not edits:
        return {"ok": False, "error": "edits 必须是非空数组：[{old, new}]"}
    try:
        with open(fp, encoding="utf-8") as f:
            content = f.read()
    except Exception as e:
        return {"ok": False, "error": "读取失败: %s" % e}
    for i, e in enumerate(edits):
        if not isinstance(e, dict):
            return {"ok": False, "error": "第 %d 处替换不是对象 {old, new}" % (i + 1)}
        old, new = e.get("old"), e.get("new")
        if not isinstance(old, str) or not old:
            return {"ok": False,
                    "error": "第 %d 处替换的 old 为空——局部补丁必须有原文锚点；整文件重写请用 write_webapp_file" % (i + 1)}
        if not isinstance(new, str):
            return {"ok": False, "error": "第 %d 处替换的 new 必须是字符串（删除片段传空串）" % (i + 1)}
        cnt = content.count(old)
        if cnt == 0:
            return {"ok": False,
                    "error": "第 %d 处替换的 old 在 %s 里找不到——先 read_webapp_file 核对文件现状再改" % (i + 1, rp)}
        if cnt > 1:
            return {"ok": False,
                    "error": "第 %d 处替换的 old 在 %s 里出现 %d 次（不唯一）——扩大 old 上下文到唯一为止" % (i + 1, rp, cnt)}
        content = content.replace(old, new, 1)
    if len(content) > 512 * 1024:
        return {"ok": False, "error": "替换后单文件超 512KB"}
    if rp.endswith(".py"):
        errs = codecheck.validate(content)
        if errs:
            return {"ok": False, "error": "静态校验未通过：%s" % "；".join(errs[:3])}
    if rp.endswith((".js", ".jsx", ".mjs")):
        errs = _sanity_check_js(content)
        htm_err = _check_htm_import(content)
        if htm_err:
            errs = errs + [htm_err]
        if rp == _webapp_entry(appdir):   # 挂载护栏只管入口（页面模块由 createApp 路由挂载）
            mount_err = _check_mount_call(content)
            if mount_err:
                errs = errs + [mount_err]
        if errs:
            return {"ok": False, "error": "替换后 JS 粗检未通过：%s" % "；".join(errs[:3])}
    if rp == "manifest.json":
        try:
            m = json.loads(content)
        except Exception as e:
            return {"ok": False, "error": "替换后 manifest 不是合法 JSON: %s" % e}
        merrs = _validate_webapp("x", m, {m.get("entry") or "index.js": "x"})
        if merrs:
            return {"ok": False, "error": "替换后 manifest 校验未通过：%s" % "；".join(merrs[:3])}
    try:
        with open(fp, "w", encoding="utf-8") as f:
            f.write(content)
    except Exception as e:
        return {"ok": False, "error": "写入失败: %s" % e}
    return {"ok": True, "path": rp, "edits": len(edits),
            "hint": "已打补丁。改了 .py 就 run_webapp_script 试跑；改了页面就 verify_webapp 复查"}


@tool("run_webapp_script", "试跑 WebApp 容器里的 Python 脚本并拿输出（容器状态上下文已注入：panel.set 写到该应用状态，页面实时上屏）", {
    "app": {"type": "string", "description": "应用 id（目录名）"},
    "path": {"type": "string", "description": "容器内 .py 相对路径（JS 脚本跑在页面引擎，请在应用内验证）"},
    "params": {"type": "object", "description": "参数（可选，键值均字符串）"}}, ["app", "path"], "试跑应用脚本")
def _ti_run_webapp_script(a):
    import contextlib
    import io
    import os
    app = str(a.get("app") or "").strip()
    appdir = _webapp_appdir(app)
    rp = _sanitize_webapp_relpath(a.get("path"))
    if rp is None:
        return {"ok": False, "error": "非法文件路径"}
    if rp.endswith(".js"):
        return {"ok": False, "error": "JS 脚本在无头引擎执行，这里试跑不了；.py 脚本可以。页面里打开应用可全链路验证"}
    fp = os.path.join(appdir, rp)
    if not os.path.isfile(fp):
        return {"ok": False, "error": "脚本不存在：%s/%s" % (app, rp)}
    params = {str(k): str(v) for k, v in (a.get("params") or {}).items()}
    params["trigger"] = "agent"
    params["__panel_id"] = "webapp_" + app          # 与 WebAppBridge 注入同契约
    params["__panel_state_dir"] = _panel_state_dir()
    import runner
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            ok, err = runner.run_script(fp, json.dumps(params, ensure_ascii=False), 0)
    except Exception as e:
        return {"ok": False, "error": "执行异常: %s" % e}
    out = (buf.getvalue() + ("\n" + err if err else "")).strip()
    res = {"ok": bool(ok), "output": out[-1200:] or "（无输出）", "error": err or ""}
    if len(out) > 1200:
        res["truncated"] = True
        res["note"] = "输出已截断：只留尾部 1200 字符"
    return res


@tool("read_webapp_file", "读取 WebApp 容器里的文件内容（超长只回尾部 max_chars 字符——截尾方向与 ws_read 的 offset 顺序分页相反；排障用：logs/runtime.log 是页面运行时错误日志；也可读 index.js/manifest.json 等）", {
    "app": {"type": "string", "description": "应用 id（目录名）"},
    "path": {"type": "string", "description": "容器内相对路径，如 logs/runtime.log"},
    "max_chars": {"type": "integer", "description": "最多返回字符数（默认 4000，超出取尾部）"}},
    ["app", "path"], "读应用文件")
def _ti_read_webapp_file(a):
    import os
    app = str(a.get("app") or "").strip()
    # .log 仅读放行（工具描述承诺读 logs/runtime.log 排障——此前扩展名白名单拒收，模型照做即被打回）
    rp = _sanitize_webapp_relpath(a.get("path"), extra_exts={"log"})
    if rp is None:
        return {"ok": False, "error": "非法文件路径/类型"}
    fp = os.path.join(_webapp_appdir(app), rp)
    if not os.path.isfile(fp):
        return {"ok": False, "error": "文件不存在：%s/%s" % (app, rp)}
    try:
        max_chars = int(a.get("max_chars") or 4000)
    except (TypeError, ValueError):
        max_chars = 4000
    try:
        with open(fp, encoding="utf-8", errors="replace") as f:
            content = f.read()
    except Exception as e:
        return {"ok": False, "error": "读取失败: %s" % e}
    return {"ok": True, "path": rp, "size": len(content),
            "content": content[-max_chars:], "truncated": len(content) > max_chars}


@tool("list_webapps", "列出全部 WebApp 应用容器（appId/名称/图标/文件清单）", label="查看应用列表")
def _ti_list_webapps(_a):
    import os
    apps = []
    seen = set()
    # 工作区根 + 旧位置合并（同名 appId 工作区优先，与 Kotlin WebAppStore.scan 同规则）
    for root in (_webapps_dir(), _legacy_webapps_dir()):
        if not os.path.isdir(root):
            continue
        for d in sorted(os.listdir(root)):
            dirp = os.path.join(root, d)
            if d in seen or not os.path.isdir(dirp):
                continue
            seen.add(d)
            mf = os.path.join(dirp, "manifest.json")
            name, icon = d, "🌐"
            try:
                with open(mf, encoding="utf-8") as f:
                    m = json.load(f)
                name = m.get("name") or d
                icon = m.get("icon") or icon
            except Exception:
                pass
            files = sorted(
                os.path.relpath(os.path.join(dp, fn), dirp)
                for dp, _, fns in os.walk(dirp) for fn in fns
            )
            apps.append({"appId": d, "name": name, "icon": icon, "files": files})
    return {"ok": True, "apps": apps}


# ─── Termux 外挂互操作（路线 3：重型 shell 任务委托给本机 Termux；协议见 api/TermuxBridge.kt） ───

@tool("termux_run", "在本机 Termux 环境执行 shell 命令并拿回 stdout/stderr/退出码（ffmpeg 转码/原生计算/CLI 工具等超出 Python 沙箱的重型任务）。大输出请在命令里重定向到交换目录 /sdcard/Download/pyassist_termux/（已建好），再自行读取要点", {
    "command": {"type": "string", "description": "shell 命令（经 Termux sh -c 执行）"},
    "workdir": {"type": "string", "description": "工作目录（缺省 Termux home）"},
    "timeout_sec": {"type": "integer", "description": "超时秒数（默认 120，上限 600）"}},
    ["command"], "跑 Termux 命令")
def _ti_termux_run(a):
    cmd = (a.get("command") or "").strip()
    if not cmd:
        return {"ok": False, "error": "command 必填且非空"}
    try:
        timeout = int(a.get("timeout_sec") or 120)
    except (TypeError, ValueError):
        timeout = 120
    try:
        state = json.loads(_agent_api().termuxState()).get("state")
    except Exception as e:
        return {"ok": False, "error": "Termux 状态查询失败: %s" % e}
    if state == "not_installed":
        return {"ok": False, "error": "未安装 Termux——如实告诉用户：从 F-Droid 安装 Termux 后再试（Play 商店版已停更）",
                "state": state}
    if state == "not_granted":
        return {"ok": False, "error": "未授权 RUN_COMMAND 权限——引导用户去 设置 → 权限与授权 → Termux 联动 授权",
                "state": state}
    try:
        r = json.loads(_agent_api().termuxRun(cmd, str(a.get("workdir") or ""), timeout))
    except Exception as e:
        return {"ok": False, "error": "Termux 执行异常: %s" % e}
    out = {"ok": bool(r.get("ok")), "exit_code": r.get("exitCode", -1),
           "stdout": (r.get("stdout") or "")[-1500:], "stderr": (r.get("stderr") or "")[-500:]}
    if r.get("truncated"):
        out["truncated"] = True  # 输出被截断（单边 32KB；大输出应走交换目录）
    if r.get("errmsg"):
        out["errmsg"] = r.get("errmsg")
    if r.get("error"):
        out["ok"] = False
        out["error"] = r.get("error")
    return out


# ─── Shizuku shell 级执行（改进方向 8：uid 2000 系统面命令；协议见 api/ShizukuBridge.kt、pyext/shizuku.py） ───

@tool("shizuku_run", "经 Shizuku 以 shell（uid 2000）身份执行本机命令并拿回 stdout/stderr/退出码——cmd/settings put/input keyevent/appops/pm 类系统面操作无需 root。需用户已装并启动 Shizuku、在 工具 → Shizuku 完成授权与「允许脚本使用」开关；未就绪（state 字段）时如实引导去那里处理，别假装成功。大输出请在命令里重定向到文件再自行读取要点", {
    "command": {"type": "string", "description": "shell 命令（sh -c 执行，限 8192 字符）"},
    "timeout_sec": {"type": "integer", "description": "超时秒数（默认 30，上限 600）"}},
    ["command"], "跑 Shizuku 命令")
def _ti_shizuku_run(a):
    cmd = (a.get("command") or "").strip()
    if not cmd:
        return {"ok": False, "error": "command 必填且非空"}
    try:
        timeout = int(a.get("timeout_sec") or 30)
    except (TypeError, ValueError):
        timeout = 30
    try:
        from pyext import shizuku as _sz
        r = _sz.run(cmd, timeout)
    except Exception as e:
        return {"ok": False, "error": "Shizuku 执行异常: %s" % e}
    if not r.get("ok"):
        # 闸门/桥层失败：错误文案已含可操作引导，state 透传（not_installed/not_running/not_authorized/disabled）
        out = {"ok": False, "error": r.get("error") or r.get("stderr") or "Shizuku 执行失败"}
        if r.get("state"):
            out["state"] = r["state"]
        if r.get("timeout"):
            out["timeout"] = True
        return out
    out = {"ok": True, "exit_code": r.get("code", -1),
           "stdout": (r.get("stdout") or "")[-1500:], "stderr": (r.get("stderr") or "")[-500:]}
    if r.get("truncated"):
        out["truncated"] = True  # 单边 256KB 截断；大输出应走文件交换
    return out


# ─── 常驻服务管家（svc_*：upy supervisor 托管的 proot Ubuntu 常驻服务；门面 pyext/services.py） ───
# 只读面（list/status/tail_log）low 免确认；写面 create/start/stop/restart=mid（执行/定义面）、remove=high（删除类）。

def _svc_err(r, fallback):
    """门面错误透传（已含可操作引导文案），异常归一。"""
    return {"ok": False, "error": (r or {}).get("error") or fallback}


@tool("svc_list", "列出服务管家里的常驻服务（内置 Ubuntu 环境托管：名称/状态/运行时长/重启次数/自启/命令）。状态词：running 运行中、stopped 已停止、waiting 崩溃退避待重拉、failed 连崩超限待人工复活、def_error 定义文件坏了", label="列服务")
def _ti_svc_list(_a):
    try:
        from pyext import services as _sv
        r = _sv.list()
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    if not r.get("ok"):
        return _svc_err(r, "服务列表获取失败")
    services = r.get("services") or []
    for s in services:  # LLM 上下文友好：命令截断
        if isinstance(s, dict) and isinstance(s.get("cmd"), str) and len(s["cmd"]) > 160:
            s["cmd"] = s["cmd"][:160] + "…"
    out = {"ok": True, "count": len(services), "services": services[:50]}
    if len(services) > 50:
        out["truncated"] = True
    return out


@tool("svc_status", "查单个常驻服务的状态详单（pid/运行时长/连崩次数/上次退出码/下次重试倒计时等）", {
    "name": {"type": "string", "description": "服务名（先 svc_list 核对，别猜）"}},
    ["name"], "查服务状态")
def _ti_svc_status(a):
    name = (a.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "name 必填（先 svc_list 核对）"}
    try:
        from pyext import services as _sv
        r = _sv.status(name)
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    return r if r.get("ok") else _svc_err(r, "服务状态查询失败")


@tool("svc_tail_log", "看常驻服务的日志尾部（默认 200 行；排障先看它——服务起不来/崩溃的原因都在日志里）", {
    "name": {"type": "string", "description": "服务名"},
    "lines": {"type": "integer", "description": "尾行数（默认 200，上限 1000）"}},
    ["name"], "看服务日志")
def _ti_svc_tail_log(a):
    name = (a.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "name 必填（先 svc_list 核对）"}
    try:
        lines = int(a.get("lines") or 200)
    except (TypeError, ValueError):
        lines = 200
    try:
        from pyext import services as _sv
        r = _sv.tail_log(name, lines)
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    if not r.get("ok"):
        return _svc_err(r, "服务日志获取失败")
    log_text = "\n".join(str(l) for l in (r.get("lines") or []))
    out = {"ok": True, "name": name, "log": log_text[-3000:]}
    if len(log_text) > 3000:
        out["truncated"] = True  # 只留尾部 3000 字符；要看更多用 lines 参数或去 工具 → 服务管家
    return out


@tool("svc_create", "创建/更新常驻服务（同名覆盖）：一条 proot Ubuntu 命令交给 supervisor 托管（崩溃自动重拉、日志轮转、可选开机自启）。服务定义落在工作区 services/<名>.json。注意：工作区是 noexec 挂载——/root/shared 里的二进制/脚本不能直接当命令跑（chmod 无效），必须写进 bins 登台；解释器调用（python3 x.py）不受影响。frp 内网穿透/alist 网盘/NoneBot2 QQ bot 等常见服务，优先引导用户去 工具 → 服务管家 用预设一键安装（含下载与配置模板）", {
    "name": {"type": "string", "description": "服务名（1-32 位字母/数字/_/-）"},
    "cmd": {"type": "string", "description": "运行命令（proot 内 bash -lc 执行）"},
    "workdir": {"type": "string", "description": "工作目录（proot 内绝对路径，默认 /root/shared=工作区）"},
    "bins": {"type": "array", "items": {"type": "string"},
             "description": "二进制登台：/root/shared/ 下的可执行文件路径数组（启动时自动拷进 rootfs 并注入 PATH，cmd 里直接写文件名；noexec 唯一正解）"},
    "env": {"type": "object", "description": "环境变量（可选，字符串→字符串）"},
    "autostart": {"type": "boolean", "description": "开机自启（随 upy worker 拉起；默认 false）"},
    "restart": {"type": "string", "enum": ["no", "on-failure", "always"],
                "description": "重启策略（默认 on-failure：崩了才重拉，连崩 5 次进 failed 态）"},
    "host": {"type": "string", "enum": ["127.0.0.1", "0.0.0.0"],
             "description": "监听地址约定（默认 127.0.0.1 只本机；0.0.0.0 对外——确认用户确实要公开再写）"}},
    ["name", "cmd"], "建/改服务")
def _ti_svc_create(a):
    name = (a.get("name") or "").strip()
    cmd = (a.get("cmd") or "").strip()
    if not name or not cmd:
        return {"ok": False, "error": "name 与 cmd 必填且非空"}
    defn = _svc_defn_from_args(a, name, cmd)
    try:
        from pyext import services as _sv
        r = _sv.save(defn)
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    if not r.get("ok"):
        return _svc_err(r, "服务定义保存失败")
    return {"ok": True, "name": name,
            "note": "已登记「%s」—— svc_start 启动后常驻；autostart=%s" % (name, defn.get("autostart", False))}


def _svc_defn_from_args(a, name, cmd):
    """svc_create/svc_deploy 共用的定义组装：可选字段有值才带。"""
    defn = {"name": name, "cmd": cmd}
    if a.get("workdir"):
        defn["workdir"] = str(a["workdir"]).strip()
    if a.get("autostart") is not None:
        defn["autostart"] = bool(a.get("autostart"))
    if a.get("restart"):
        defn["restart"] = str(a["restart"])
    if a.get("host"):
        defn["host"] = str(a["host"])
    if isinstance(a.get("env"), dict):
        defn["env"] = {str(k): str(v) for k, v in a["env"].items()}
    bins = a.get("bins")
    if isinstance(bins, list) and bins:
        defn["bins"] = [str(b).strip() for b in bins if str(b).strip()]
    return defn


@tool("svc_deploy", "一站式部署常驻服务（装服务优先用它，别再手工 svc_create+svc_start+svc_tail_log 编排）：登记定义 →（bins 二进制登台——工作区 noexec，/root/shared 的可执行文件必须走 bins）→ 启动 → 3 秒后自检状态+日志尾 → 返回紧凑结果。失败带退出码与日志尾；keep_on_failure=false 时失败自动摘除定义回滚", {
    "name": {"type": "string", "description": "服务名（1-32 位字母/数字/_/-）"},
    "cmd": {"type": "string", "description": "运行命令（proot 内 bash -lc 执行）"},
    "workdir": {"type": "string", "description": "工作目录（proot 内绝对路径，默认 /root/shared）"},
    "bins": {"type": "array", "items": {"type": "string"},
             "description": "二进制登台：/root/shared/ 下的可执行文件路径数组（启动时拷进 rootfs 并注入 PATH，cmd 里直接写文件名）"},
    "env": {"type": "object", "description": "环境变量（可选，字符串→字符串）"},
    "autostart": {"type": "boolean", "description": "开机自启（默认 false）"},
    "restart": {"type": "string", "enum": ["no", "on-failure", "always"], "description": "重启策略（默认 on-failure）"},
    "host": {"type": "string", "enum": ["127.0.0.1", "0.0.0.0"], "description": "监听地址（默认 127.0.0.1）"},
    "keep_on_failure": {"type": "boolean", "description": "失败时保留定义便于排查（默认 true）；false=失败自动删定义回滚"}},
    ["name", "cmd"], "一站式部署服务")
def _ti_svc_deploy(a):
    name = (a.get("name") or "").strip()
    cmd = (a.get("cmd") or "").strip()
    if not name or not cmd:
        return {"ok": False, "error": "name 与 cmd 必填且非空"}
    defn = _svc_defn_from_args(a, name, cmd)
    keep = a.get("keep_on_failure") is not False
    try:
        from pyext import services as _sv
        r = _sv.save(defn)
        if not r.get("ok"):
            return _svc_err(r, "服务定义保存失败")
        r = _sv.start(name)
        if not r.get("ok"):
            return _svc_err(r, "服务启动失败（定义已登记，svc_tail_log 排查后 svc_restart 重试）")
        taskctx.sleep(3)
        st = _sv.status(name)
        svc = (st.get("service") or {}) if st.get("ok") else {}
        state = svc.get("state") or "unknown"
        log_r = _sv.tail_log(name, 5)
        tail = "\n".join(str(l) for l in (log_r.get("lines") or []))[-800:] if log_r.get("ok") else ""
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    out = {"ok": state == "running", "name": name, "state": state}
    if tail:
        out["log_tail"] = tail
    if state == "running":
        out["pid"] = svc.get("pid")
        out["note"] = "已部署并运行中（autostart=%s）" % svc.get("autostart", False)
        return out
    out["error"] = "部署后服务未在运行（state=%s，退出码 %s）" % (state, svc.get("last_exit_code"))
    if not keep:
        try:
            _sv.remove(name)
            out["rolled_back"] = True
            out["error"] += "——已按 keep_on_failure=false 回滚摘除定义"
        except Exception:
            pass
    else:
        out["error"] += "——定义已保留，按 log_tail 排查后 svc_restart 重试"
    return out


@tool("svc_start", "启动常驻服务（幂等；failed 态手动复活也用它）。启动后用 svc_status/svc_tail_log 验证真起来了再汇报", {
    "name": {"type": "string", "description": "服务名"}}, ["name"], "启动服务")
def _ti_svc_start(a):
    return _svc_action(a, "start", "启动")


@tool("svc_stop", "停止常驻服务（显式停止后不再自动重拉；开机自启仍会在下次 worker 拉起时复活——要彻底停先 svc_create autostart=false 或 svc_remove）", {
    "name": {"type": "string", "description": "服务名"}}, ["name"], "停止服务")
def _ti_svc_stop(a):
    return _svc_action(a, "stop", "停止")


@tool("svc_restart", "重启常驻服务（改了定义文件/配置后用它让新配置生效）", {
    "name": {"type": "string", "description": "服务名"}}, ["name"], "重启服务")
def _ti_svc_restart(a):
    return _svc_action(a, "restart", "重启")


@tool("svc_remove", "删除常驻服务（运行中先停；定义文件删除，日志保留在工作区 services/logs/）", {
    "name": {"type": "string", "description": "服务名"}}, ["name"], "删除服务")
def _ti_svc_remove(a):
    return _svc_action(a, "remove", "删除")


def _svc_action(a, op, op_label):
    """启停/重启/删除共用实现：name 校验 + 门面调用 + 错误透传。"""
    name = (a.get("name") or "").strip()
    if not name:
        return {"ok": False, "error": "name 必填（先 svc_list 核对）"}
    try:
        from pyext import services as _sv
        r = getattr(_sv, op)(name)
    except Exception as e:
        return {"ok": False, "error": "服务管家异常: %s" % e}
    if not r.get("ok"):
        return _svc_err(r, "%s服务失败" % op_label)
    return {"ok": True, "name": name, "note": "已%s「%s」" % (op_label, name)}


# ─── 通知内联回复（notify_*：读活动通知动作/内联回复/按钮动作/清除；Kotlin 端 NotifyActions） ───

@tool("notify_list", "列出当前通知栏的活动通知（含每条的动作标注：reply=可内联回复 / button=按钮动作；回复微信/QQ 消息前先调它拿 key 和动作 index）", label="看通知栏")
def _ti_notify_list(_a):
    try:
        r = json.loads(_agent_api().notifyListActive())
    except Exception as e:
        return {"ok": False, "error": "通知栏读取失败: %s" % e}
    return r


@tool("notify_reply", "内联回复一条通知（微信/QQ 消息不打开 App 直接回）。纪律：先用 notify_list 拿 key 与 reply 型动作的 index；回复内容确定后再发——发出去收不回", {
    "key": {"type": "string", "description": "notify_list 返回的通知 key"},
    "action_index": {"type": "integer", "description": "reply 型动作的 index（notify_list 的 actions 里 kind=reply 的那个）"},
    "text": {"type": "string", "description": "回复文本"}},
    ["key", "action_index", "text"], "回复通知")
def _ti_notify_reply(a):
    key = (a.get("key") or "").strip()
    text = (a.get("text") or "").strip()
    if not key or not text:
        return {"ok": False, "error": "key 与 text 均必填且非空"}
    try:
        idx = int(a.get("action_index"))
    except (TypeError, ValueError):
        return {"ok": False, "error": "action_index 必填且为整数"}
    try:
        return json.loads(_agent_api().notifyReply(key, idx, text))
    except Exception as e:
        return {"ok": False, "error": "回复失败: %s" % e}


@tool("notify_action", "触发通知的按钮型动作（如 归档/标已读/稍后提醒；回复型动作用 notify_reply 带文本）", {
    "key": {"type": "string", "description": "notify_list 返回的通知 key"},
    "action_index": {"type": "integer", "description": "button 型动作的 index"}},
    ["key", "action_index"], "点通知按钮")
def _ti_notify_action(a):
    key = (a.get("key") or "").strip()
    if not key:
        return {"ok": False, "error": "key 必填且非空"}
    try:
        idx = int(a.get("action_index"))
    except (TypeError, ValueError):
        return {"ok": False, "error": "action_index 必填且为整数"}
    try:
        return json.loads(_agent_api().notifyAction(key, idx))
    except Exception as e:
        return {"ok": False, "error": "动作触发失败: %s" % e}


@tool("notify_dismiss", "清除一条通知（ongoing 常驻通知系统不允许清除，会如实报错）", {
    "key": {"type": "string", "description": "notify_list 返回的通知 key"}}, ["key"], "清除通知")
def _ti_notify_dismiss(a):
    key = (a.get("key") or "").strip()
    if not key:
        return {"ok": False, "error": "key 必填且非空"}
    try:
        return json.loads(_agent_api().notifyDismiss(key))
    except Exception as e:
        return {"ok": False, "error": "清除失败: %s" % e}


# ─── 编码工作区（ws_*：filesDir/workspace 沙箱 + 快照回滚；实现在 pyext/workspace.py） ───

@tool("ws_list", "查看编码工作区目录树（自由项目区：多文件项目/数据处理器/文档都放这里）", {
    "path": {"type": "string", "description": "相对路径（缺省=工作区根）"},
    "max_depth": {"type": "integer", "description": "展开深度（默认 3）"}}, [], "看工作区")
def _ti_ws_list(a):
    from pyext import workspace
    try:
        depth = int(a.get("max_depth") or 3)
    except (TypeError, ValueError):
        depth = 3
    return workspace.list_tree(str(a.get("path") or "."), max_depth=depth)


@tool("ws_read", "读工作区文件（带行号分页：超长给 total_lines/has_more/next_offset 信号；没读全时用 offset=起始行号 按页续读，别当已读全文）", {
    "path": {"type": "string", "description": "工作区相对路径"},
    "max_lines": {"type": "integer", "description": "每页最多行数（默认 400；不给 offset 时超长取头尾各半）"},
    "offset": {"type": "integer", "description": "可选：起始行号（1 起），配合 max_lines 分页续读中段"}},
    ["path"], "读工作区文件")
def _ti_ws_read(a):
    from pyext import workspace
    try:
        ml = int(a.get("max_lines") or 400)
    except (TypeError, ValueError):
        ml = 400
    offset = a.get("offset")
    try:
        offset = int(offset) if offset is not None else None
    except (TypeError, ValueError):
        offset = None
    return workspace.read_file(str(a.get("path") or ""), max_lines=ml, offset=offset)


@tool("ws_search", "工作区全文检索：按正则（非法正则自动按字面量）搜索文件内容，返回 文件/行号/行内容——多文件项目定位符号/文本首选，比逐文件通读省轮次", {
    "pattern": {"type": "string", "description": "搜索模式（正则，如 def\\s+calc|TODO）"},
    "path": {"type": "string", "description": "相对路径（缺省=工作区根；可指定子目录或单文件）"},
    "case_sensitive": {"type": "boolean", "description": "大小写敏感（默认 false）"},
    "max_results": {"type": "integer", "description": "最多命中条数（默认 60，超出标 truncated）"}},
    ["pattern"], "搜工作区")
def _ti_ws_search(a):
    from pyext import workspace
    return workspace.search(str(a.get("pattern") or ""), str(a.get("path") or "."),
                            case_sensitive=bool(a.get("case_sensitive")),
                            max_results=a.get("max_results") or 60)


@tool("ws_write", "写工作区文件（创建/覆盖；覆盖前自动快照可回滚，父目录自动建）", {
    "path": {"type": "string", "description": "工作区相对路径"},
    "content": {"type": "string", "description": "完整新内容"}},
    ["path", "content"], "写工作区文件")
def _ti_ws_write(a):
    from pyext import workspace
    return workspace.write_file(str(a.get("path") or ""), a.get("content"),
                                validate_py=codecheck.validate)


@tool("ws_edit", "精确替换工作区文件内容（old_string 必须唯一，不唯一会报出现次数；改前自动快照）", {
    "path": {"type": "string", "description": "工作区相对路径"},
    "old_string": {"type": "string", "description": "要替换的原文（须在文件中唯一）"},
    "new_string": {"type": "string", "description": "替换后的新文本"}},
    ["path", "old_string", "new_string"], "改工作区文件")
def _ti_ws_edit(a):
    from pyext import workspace
    return workspace.edit_file(str(a.get("path") or ""), str(a.get("old_string") or ""),
                               str(a.get("new_string") or ""))


@tool("ws_delete", "删除工作区文件/空目录（删除前快照，可 ws_restore 找回；目录非空会拒绝）", {
    "path": {"type": "string", "description": "工作区相对路径"}}, ["path"], "删工作区文件")
def _ti_ws_delete(a):
    from pyext import workspace
    return workspace.delete_path(str(a.get("path") or ""))


@tool("ws_run", "运行工作区里的 .py/.js 文件并拿输出（写完代码必须用它验证再交付；日志页可见试跑记录）", {
    "path": {"type": "string", "description": "工作区相对路径（.py 同进程执行；.js 走无头 JS 引擎）"},
    "params": {"type": "object", "description": "参数（可选，键值均字符串）"}}, ["path"], "试跑工作区文件")
def _ti_ws_run(a):
    from pyext import workspace
    params = a.get("params")
    return workspace.run_file(str(a.get("path") or ""),
                              params if isinstance(params, dict) else None)


@tool("ws_history", "列出工作区某文件的快照清单（每次写/改/删/回滚前自动留一份）", {
    "path": {"type": "string", "description": "工作区相对路径"}}, ["path"], "看文件快照")
def _ti_ws_history(a):
    from pyext import workspace
    return workspace.history(str(a.get("path") or ""))


@tool("ws_restore", "把工作区文件回滚到指定快照（回滚前当前内容也会自动留一份快照）", {
    "path": {"type": "string", "description": "工作区相对路径"},
    "snapshot": {"type": "string", "description": "快照时间戳（ws_history 清单里的 ts）"}},
    ["path", "snapshot"], "回滚工作区文件")
def _ti_ws_restore(a):
    from pyext import workspace
    return workspace.restore(str(a.get("path") or ""), str(a.get("snapshot") or ""))


def _parse_verdict(reply):
    """视觉验收结论解析：取首个 { 到末个 } 的 JSON；不可解析一律 pass=False（验收宁严勿宽）。"""
    try:
        s = (reply or "").strip()
        i, j = s.find("{"), s.rfind("}")
        if i < 0 or j <= i:
            return {"pass": False, "problems": ["视觉模型输出非 JSON"], "summary": s[:120]}
        d = json.loads(s[i:j + 1])
        problems = d.get("problems")
        if not isinstance(problems, list):
            problems = [str(problems)] if problems else []
        return {"pass": bool(d.get("pass")), "problems": [str(p) for p in problems][:8],
                "summary": str(d.get("summary") or "")[:200]}
    except Exception:
        return {"pass": False, "problems": ["视觉模型输出不可解析"], "summary": (reply or "")[:120]}


def _webapp_uikit_lint(app):
    """UIKit v2 执法 lint（verify_webapp 附带，不拦验收只提示自修）：逐页统计内联 style=
    与裸 #hex 色值（设计规则①②③的机器核验；阈值 style>8 / hex>2）。
    返回 {"pages": {页名: {"style": n, "hex": m}}, "warnings": [超阈值提示]}。"""
    import os
    import re as _re
    appdir = _webapp_appdir(app)
    pages_dir = os.path.join(appdir, "src", "pages")
    out = {"pages": {}, "warnings": []}
    if not os.path.isdir(pages_dir):
        return out
    for fn in sorted(os.listdir(pages_dir)):
        if not fn.endswith(".js"):
            continue
        try:
            with open(os.path.join(pages_dir, fn), encoding="utf-8") as f:
                src = f.read()
        except Exception:
            continue
        n_style = len(_re.findall(r"style=", src))
        n_hex = len(_re.findall(r"#[0-9a-fA-F]{3,8}\b", src))
        out["pages"][fn] = {"style": n_style, "hex": n_hex}
        if n_style > 8:
            out["warnings"].append("%s 内联 style= %d 处（阈值 8）：排布改用 Stack/Row/Grid/Bento，颜色字号禁止内联" % (fn, n_style))
        if n_hex > 2:
            out["warnings"].append("%s 裸色值 #hex %d 处（阈值 2）：改用语义 token var(--lg-text-1/--lg-primary/…)" % (fn, n_hex))
    return out


@tool("verify_webapp", "交付前验收应用：离屏渲染页面截图 + 控制台错误采集 + 视觉模型检查（白屏/布局崩/报错叠层/数据空），返回结论与问题清单；验收不过就修好再验（最多 3 轮）", {
    "appId": {"type": "string", "description": "应用 id（list_webapps 可查）"},
    "route": {"type": "string", "description": "可选：hash 路由（如 \"/stats\"），截图前先切到该页（多页应用逐页验收用；缺省验首页）"},
    "hint": {"type": "string", "description": "可选：核心内容判据（如：应展示 7 天天气卡片与今日大数字）"}}, ["appId"], "截图验收应用")
def _ti_verify_webapp(a):
    app_id = (a.get("appId") or "").strip()
    if not app_id:
        return {"ok": False, "error": "appId 必填"}
    route = (a.get("route") or "").strip()
    try:
        prev = json.loads(_agent_api().webappPreview(app_id, route))
    except Exception as e:
        return {"ok": False, "error": "离屏渲染调用失败: %s" % e}
    out = {"ok": bool(prev.get("ok")), "title": prev.get("title") or "",
           "console": (prev.get("console") or [])[:15], "problems": prev.get("problems") or []}
    if not prev.get("ok"):
        out["error"] = prev.get("error")
        return out
    try:
        out["lint"] = _webapp_uikit_lint(app_id)   # UIKit v2 设计规则核验（超阈值提示自修）
    except Exception:
        pass
    try:
        import base64
        with open(prev.get("shot") or "", "rb") as f:
            b64 = base64.b64encode(f.read()).decode("ascii")
    except Exception as e:
        out["vision_error"] = "截图读取失败: %s" % e
        return out
    # 视觉模型判图（与 screen_act 同一 _RUN_CFG_TLS 配置；未配置/调用失败只回控制台面，降级不阻塞）
    try:
        from pyext import vision
        cfg = getattr(_RUN_CFG_TLS, "kwargs", None) or {}
        vc = vision._cfg(cfg.get("provider"), cfg.get("api_key"), cfg.get("ollama_url"),
                         cfg.get("ollama_model"), cfg.get("openai_base_url"), cfg.get("openai_model"),
                         cfg.get("vision_model"), cfg.get("timeout_sec"),
                         vision_provider=cfg.get("vision_provider"))
        hint = ("；核心内容判据：" + a["hint"].strip()) if (a.get("hint") or "").strip() else ""
        page_desc = ("路由 %s 的页面" % route) if route else "应用首页"
        reply = vision._vlm_reply(
            vc,
            "这是刚渲染的移动端%s截图。逐项验收：1) 是否白屏/全黑/只有空骨架 "
            "2) 有无报错叠层或红色错误文字 3) 布局是否明显错位/挤压/溢出 4) 核心内容是否真实出现%s。"
            "已知渲染环境限制（不计入失败）：三维/WebGL 区域可能呈黑块或空白（离屏软件渲染无硬件加速，真机正常）；"
            "视口固定 390dp 宽，超首屏的滚动内容只能看到前几项——核心内容存在但数量被裁切不算失败。"
            "只回 JSON：{\"pass\":true或false,\"problems\":[\"问题1\",\"问题2\"],\"summary\":\"一句话画面描述\"}" % (page_desc, hint),
            b64, int(prev.get("width") or 800),
            system="你是严格的移动端 UI 验收员。只看图说话，渲染环境限制明确豁免，其余拿不准就判不通过并说明；只输出 JSON。")
        out["vision"] = _parse_verdict(reply)
        out["pass"] = out["vision"]["pass"]
    except Exception as e:
        out["vision_error"] = str(e)
    return out


# ─── 技能沉淀（F6：agent 把验证过的流程造成技能，触发词/快捷面板/定时三通道复用） ───

@tool("read_skill", "读取指定技能的完整指令模板与工具白名单（语义匹配到某技能时先读再按其执行）", {
    "name": {"type": "string", "description": "技能名（可用技能清单里的名称，含内置）"}}, ["name"], "读技能模板")
def _ti_read_skill(a):
    name = (a.get("name") or "").strip()
    for s in _load_skills():
        if s.get("name") == name:
            return {"ok": True, "name": name,
                    "template": s.get("promptTemplate") or "",
                    "tools": s.get("allowedTools") or []}
    return {"ok": False, "error": "技能不存在：%s（先核对可用技能清单）" % name}


@tool("experiment_list", "查看自我实验账（Lab）：参数实验的立/跑/判定/采纳全状态", {
    "status": {"type": "string", "description": "可选：按状态筛选（proposed/running/analyzed/adopted/rejected），空=全部"}},
    [], "查看实验账")
def _ti_experiment_list(a):
    from pyext import lab
    exps = lab.list_exps()
    st = (a.get("status") or "").strip()
    if st:
        exps = [e for e in exps if e.get("status") == st]
    return {"ok": True, "experiments": exps[-20:]}


@tool("experiment_create", "立一个参数实验（自我进化）：假设某行为参数的另一个取值更好，shadow 双轨收集信号验证。仅限注册表白名单参数；只立提案不改行为（激活需 activate）", {
    "param": {"type": "string", "description": "参数名（experiment_list 或 capability 里看可实验面）"},
    "arm_a": {"type": "number", "description": "对照臂值（通常=当前默认值）"},
    "arm_b": {"type": "number", "description": "挑战臂值"},
    "duration_days": {"type": "integer", "description": "可选：实验天数（默认 3）"},
    "note": {"type": "string", "description": "可选：假设依据一句话"}},
    ["param", "arm_a", "arm_b"], "立参数实验")
def _ti_experiment_create(a):
    from pyext import lab
    return lab.create(str(a.get("param") or "").strip(),
                      a.get("arm_a"), a.get("arm_b"),
                      duration_days=int(a.get("duration_days") or 3),
                      note=str(a.get("note") or ""))


@tool("experiment_activate", "激活一个提案态实验（开始 shadow 双轨收集信号；同一参数同时只允许一个实验）", {
    "id": {"type": "string", "description": "实验 id（experiment_list 查）"}},
    ["id"], "激活实验")
def _ti_experiment_activate(a):
    from pyext import lab
    return lab.activate(str(a.get("id") or "").strip())


@tool("experiment_adopt", "采纳实验获胜臂（仅 analyzed 态；写入持久参数覆盖并立即生效——影响线上行为，须机主在任务内确认）", {
    "id": {"type": "string", "description": "实验 id"},
    "arm": {"type": "string", "enum": ["a", "b"], "description": "采纳哪一臂"}},
    ["id", "arm"], "采纳实验")
def _ti_experiment_adopt(a):
    from pyext import lab
    return lab.adopt(str(a.get("id") or "").strip(), str(a.get("arm") or "").strip())


@tool("create_skill", "把已验证成功的任务流程沉淀为技能（之后说触发词、或 AI 页快捷面板「我的技能」点按即可复用；schedule_cron 非空则定时自动跑）。同名技能已存在时会更新它而不是重复创建；触发词已被别的技能占用时默认拒绝（防静默改写/劫持其触发路由），换触发词或 overwrite=true 显式确认覆盖", {
    "name": {"type": "string", "description": "技能名"},
    "prompt_template": {"type": "string", "description": "提示词模板（执行时作为任务指令）"},
    "trigger_phrase": {"type": "string", "description": "触发词（可选，指令里提到即命中；至少 2 个字符，不能是「脚本/任务/提醒」这类通用词）"},
    "description": {"type": "string", "description": "一句话说明（可选）"},
    "schedule_cron": {"type": "string", "description": "可选：5 段 cron（如 0 9 * * 1 = 每周一 9 点），农历用 lunar:月-日 HH:MM（如 lunar:8-15 09:00）"},
    "overwrite": {"type": "boolean", "description": "可选：触发词冲突时 true=显式覆盖已有技能（默认 false：拒绝并报出现有技能名）"}},
    ["name", "prompt_template"], "沉淀为技能")
def _ti_create_skill(a):
    cron = str(a.get("schedule_cron") or "").strip()
    if cron:
        # E2 质量门：cron 合法性全量校验（croniter + 农历表；Kotlin 侧只兜形态），非法直接报错不落库
        import cron_helper
        if not cron_helper.validate(cron):
            return {"ok": False,
                    "error": "schedule_cron 非法：%s（应为 5 段 cron「分 时 日 月 周」或 lunar:月-日 HH:MM）" % cron}
    name = str(a.get("name") or "").strip()
    trigger = str(a.get("trigger_phrase") or "").strip()
    # E2b 触发词冲突前置校验（防静默劫持）：同触发词已存在且属于别的技能 → 默认拒绝，
    # 错误文案带现有技能名，指引换触发词或 overwrite=true 显式确认；同名同触发词=更新自己，
    # 照常放行。冲突检测 best-effort：清单读不到不拦（bridge 侧 upsert 是最后一道）。
    if trigger and not a.get("overwrite"):
        conflict = _skill_trigger_conflict(name, trigger)
        if conflict:
            return {"ok": False,
                    "error": "触发词「%s」已被技能「%s」占用——静默覆盖会劫持它的触发路由。"
                             "换个触发词，或确认要覆盖时带 overwrite=true 重试" % (trigger, conflict)}
    return _bridge_tool("createSkill", name, str(a.get("description") or ""),
                        trigger, str(a.get("prompt_template") or ""), cron)


@tool("list_packages", "列出运行时安装的 Python 包", label="查看已装包")
def _ti_list_packages(_a):
    return _list_packages_tool()


@tool("install_package", "pip 安装一个包（同步等待；纯 Python 包最稳；版本特定用「包名==1.2.3」）", {
    "name": {"type": "string", "description": "包名，可带 ==版本号"}}, ["name"], "安装依赖包")
def _ti_install_package(a):
    return _install_package_tool(a)


@tool("ensure_imports", "扫描一段 Python 代码的 import 依赖，自动安装缺失包并验证（生成代码后/执行前用）", {
    "code": {"type": "string", "description": "要检查的完整 Python 代码"}}, ["code"], "扫描安装依赖")
def _ti_ensure_imports(a):
    return _ensure_imports_tool(a)


# ─── 数据空间工具（A+B Phase 1：时序数据沉淀的查询面；写入侧是脚本里的 pyext.dspace.append） ───

def _list_data_spaces_tool(_args):
    from pyext import dspace
    return {"ok": True, "spaces": dspace.spaces()}


def _query_data_tool(args):
    from pyext import dspace
    try:
        rows = dspace.query(
            str(args.get("space") or ""), since=args.get("since"),
            where=args.get("where"), fields=args.get("fields"),
            limit=int(args.get("limit") or 200), order=str(args.get("order") or "desc"),
        )
        return {"ok": True, "space": args.get("space"), "count": len(rows), "rows": rows[:150]}
    except Exception as e:
        return {"ok": False, "error": str(e)}


def _data_stats_tool(args):
    from pyext import dspace
    try:
        base = {"ok": True, "stats": dspace.stats(str(args.get("space") or ""), str(args.get("field") or ""),
                                                 since=args.get("since"))}
        if args.get("daily"):
            base["daily"] = dspace.daily(str(args.get("space") or ""), str(args.get("field") or ""),
                                         days=int(args.get("days") or 30))
        return base
    except Exception as e:
        return {"ok": False, "error": str(e)}


@tool("list_data_spaces", "列出数据空间（脚本用 pyext.dspace.append 沉淀的时序数据，如体重/天气/开支）", {}, [], "查数据空间")
def _ti_list_data_spaces(a):
    return _list_data_spaces_tool(a)


@tool("query_data", "查询数据空间的原始数据行（时间范围/字段过滤）。数据行由脚本用 pyext.dspace.append 写入", {
    "space": {"type": "string", "description": "数据空间名（list_data_spaces 可查）"},
    "since": {"type": "string", "description": "可选：起始时间，如 -7d / -12h / epoch 毫秒"},
    "limit": {"type": "integer", "description": "可选：最多返回行数（缺省 200，新的在前）"},
    "where": {"type": "object", "description": "可选：字段等值过滤，如 {\"city\": \"杭州\"}"},
    "fields": {"type": "array", "description": "可选：只保留这些字段"},
    "order": {"type": "string", "description": "可选：asc 旧→新 / desc 新→旧（缺省 desc）"}},
    ["space"], "查数据行")
def _ti_query_data(a):
    return _query_data_tool(a)


@tool("data_stats", "数据空间字段统计（count/sum/avg/min/max），可附按天聚合——回答『最近一周平均 X』类问题用它", {
    "space": {"type": "string", "description": "数据空间名"},
    "field": {"type": "string", "description": "数值字段名"},
    "since": {"type": "string", "description": "可选：统计窗口，如 -30d"},
    "daily": {"type": "boolean", "description": "可选：true 时附最近 30 天逐日聚合"},
    "days": {"type": "integer", "description": "可选：daily 的天数（缺省 30）"}},
    ["space", "field"], "数据统计")
def _ti_data_stats(a):
    return _data_stats_tool(a)


@tool("submit_proposal", "向机主的建议收件箱提交一条建议（每日反思/主动观察场景专用）：机主采纳后你会收到 task 作为执行指令", {
    "title": {"type": "string", "description": "一句话标题（收件箱列表展示，如：把天气播报挂成工作日 8:30 定时）"},
    "detail": {"type": "string", "description": "依据与说明（1-3 句：观察到什么、建议做什么）"},
    "task": {"type": "string", "description": "机主采纳后你要执行的自然语言指令，写清楚具体参数（脚本名/cron/事件等）"}},
    ["title", "task"], "提建议")
def _ti_submit_proposal(a):
    return _bridge_tool("submitProposal", str(a.get("title") or ""), str(a.get("detail") or ""), str(a.get("task") or ""))


@tool("update_profile", "更新常驻用户画像 agent_profile.md（三段式：TA 是谁 / TA 在意什么 / 相处要点，≤800 字）。"
      "画像是跨会话长期体感的基础，只走每日反思蒸馏这一个入口——任务内不随手改（防幻觉写脏），交互通道调用会被拒", {
    "text": {"type": "string", "description": "完整画像正文（markdown 三段式）"}},
    ["text"], "更新用户画像")
def _ti_update_profile(a):
    """S2b 画像蒸馏写入口（同进程 import，不经 internal 通道、不收执行弹窗）。
    单入口纪律：仅无头通道（每日反思）可写；LLM 失败/未跑 → 画像维持旧版（天然最终一致）。"""
    if not _headless():
        return {"ok": False, "error": "画像只走每日反思蒸馏更新（无头通道），任务内不随手改；"
                                       "如需调整请等今晚反思或到技能页调整"}
    from pyext import profile
    return profile.write(a.get("text") or "")


# S4 回访断链修复：同任务记回访的频次兜底（线程本地，run() 每任务清零，与 _task_auth 同生命周期）
_FOLLOWUP_PER_TASK_MAX = 3


@tool("follow_up", "记一条待回访事项，过几天像朋友一样回访（回访断链 S4）。触发时机：用户说「再想想/改天弄」记 promise（2 天后回访）；任务交付后记 task（1 天后问体验）；问题悬而未决记 question（3 天后回访）。每任务最多记 3 条，同一件事项重复记录只会延后不会刷屏", {
    "kind": {"type": "string", "enum": ["promise", "task", "question"], "description": "回访类型"},
    "text": {"type": "string", "description": "事项一句话（用户原话最好，≤120 字）"}},
    ["kind", "text"], "记待回访")
def _ti_follow_up(a):
    """回访写入入口（Kotlin→Python 同进程直调 companion.add_followup，不经 internal 通道）。
    写操作入 mid 确认族（与沉淀技能同级，防滥记骚扰）；每日反思白名单=预授权免弹窗。"""
    n = getattr(_TASK_CONFIRM_TLS, "follow_up_n", 0) + 1
    _TASK_CONFIRM_TLS.follow_up_n = n
    if n > _FOLLOWUP_PER_TASK_MAX:
        return {"ok": False, "error": "本任务已记 %d 条待回访，先回访完再说（防刷屏）" % _FOLLOWUP_PER_TASK_MAX}
    from pyext import companion
    return companion.add_followup(str(a.get("kind") or "promise"), str(a.get("text") or ""))


@tool("device_status", "查本机（这台手机）设备状态：电量/WiFi/响铃模式——查对端设备状态用 remote 组 check_device", label="查设备状态")
def _ti_device_status(_a):
    return _device_status_tool()


@tool("notify", "发一条系统通知", {
    "title": {"type": "string"}, "text": {"type": "string"}}, ["title", "text"], "发通知")
def _ti_notify(a):
    return _notify_tool(a)


@tool("get_time", "获取当前时间", label="查时间")
def _ti_get_time(_a):
    return {"ok": True, "time": time.strftime("%Y-%m-%d %H:%M:%S %A", time.localtime())}


# ─── 跨设备面 ───
@tool("list_devices", "列出全部已配对设备（名称/通道/地址/备注/最后在线时间；凭证已剔除）", label="查看配对设备")
def _ti_list_devices(_a):
    return _list_devices_tool(_a)


@tool("check_device", "检查指定设备在线状态并读取其状态看板（电量/在跑脚本/时间）", {
    "name": {"type": "string", "description": "设备名（list_devices 里的 name）"}}, ["name"], "检查设备状态")
def _ti_check_device(a):
    return _check_device_tool(a)


@tool("device_capabilities", "拉取指定设备对外暴露的脚本能力清单（调用对端前必须先查，别猜别名）", {
    "name": {"type": "string"}}, ["name"], "查对端能力")
def _ti_device_capabilities(a):
    return _device_capabilities_tool(a)


@tool("call_device", "在指定设备上执行其暴露脚本（key=暴露别名；params=参数键值；wait=true 同步等结果）", {
    "name": {"type": "string"}, "key": {"type": "string"},
    "params": {"type": "object", "description": "参数（键值均为字符串）"},
    "wait": {"type": "boolean", "description": "默认 true 等待执行结果"}}, ["name", "key"], "跨设备执行")
def _ti_call_device(a):
    return _call_device_tool(a)


@tool("emit_event", "向指定设备发送 PyBus 内部事件（对端订阅该 topic 的触发器会响应；data 为任意 JSON）", {
    "name": {"type": "string"}, "topic": {"type": "string"},
    "data": {"type": "object", "description": "事件负载（可选）"}}, ["name", "topic"], "发跨设备事件")
def _ti_emit_event(a):
    return _emit_event_tool(a)


@tool("list_remote_files", "浏览指定远程设备上的目录（对端共享根起的路径围栏内），返回文件列表", {
    "name": {"type": "string"}, "path": {"type": "string", "description": "相对路径，空=根目录"}}, ["name"], "浏览远程文件")
def _ti_list_remote_files(a):
    return _list_remote_files_tool(a)


@tool("download_file", "从对端设备下载文件到本机（remote 跨设备面；自动断点续传；权限走配对 token；失败给明确原因）", {
    "name": {"type": "string"}, "path": {"type": "string", "description": "远程相对路径（对端共享根起）"},
    "local_name": {"type": "string", "description": "本机保存文件名（存到 downloads 目录，空=用原名）"}},
    ["name", "path"], "下载远程文件")
def _ti_download_file(a):
    return _download_file_tool(a)


# ─── 会话面（C4：跨会话引用其他对话的结论） ───
@tool("list_sessions", "列出全部聊天会话（id/标题/更新时间），用于引用其他会话的结论", label="查看会话列表")
def _ti_list_sessions(_a):
    return _bridge_tool("listSessions")


@tool("read_session", "读取指定聊天会话的最近消息（引用其他会话的结论/上下文用）", {
    "id": {"type": "integer", "description": "会话 id（list_sessions 里的）"},
    "limit": {"type": "integer", "description": "最近消息条数，默认 10，上限 30"}}, ["id"], "读会话内容")
def _ti_read_session(a):
    return _bridge_tool("readSessionMessages", int(a.get("id") or 0), int(a.get("limit") or 10))


# ─── 思维链与记忆面（D 轮：内置持久向量库 pyext/memdb，跨会话知识积累） ───

@tool("think", "内部思考：整理当前进展、评估上一步结果、规划下一步（不产生用户可见输出；复杂任务推进中随时使用，避免在死路上重复重试）", {
    "thought": {"type": "string", "description": "推理内容：已完成什么/结果如何/卡点在哪/下一步计划"}}, ["thought"], "整理思路")
def _ti_think(a):
    return {"ok": True, "note": "已记录，继续按计划推进"}


@tool("update_plan", "写/更新任务计划（plan-as-data）。复杂任务盘点后先写全量步骤；之后每完成或变更一步就调用一次更新状态（标 done 的步骤留 evidence 产物证据）——计划会每轮注入你的上下文，是长任务不漂移的锚", {
    "steps": {"type": "array", "description": "全量步骤列表（每次整表替换）", "items": {
        "type": "object",
        "properties": {"text": {"type": "string", "description": "步骤内容"},
                       "status": {"type": "string", "enum": ["pending", "in_progress", "done"]},
                       "evidence": {"type": "string", "description": "产物证据（≤200 字符：工作区相对路径/logId/输出摘要）：标 done 时留——路径/logId 会被系统机检，编假证据会被打回；无产物的纯查询步骤留一句说明即可"}},
        "required": ["text", "status"]}}}, ["steps"], "更新任务计划")
def _ti_update_plan(a):
    raw = a.get("steps") or []
    norm = []
    for s in raw:
        if not isinstance(s, dict):
            continue
        text = str(s.get("text") or "").strip()
        if not text:
            continue
        status = s.get("status") if s.get("status") in ("pending", "in_progress", "done") else "pending"
        step = {"text": text, "status": status}
        # S3 证据制：evidence 可选，存进计划数据（G5 收尾核验用）；不进 _format_plan 注入（省 token）
        evidence = str(s.get("evidence") or "").strip()[:200]
        if evidence:
            step["evidence"] = evidence
        norm.append(step)
    if not norm:
        return {"ok": False, "error": "steps 为空或无有效步骤"}
    _set_plan(norm)
    try:
        agentckpt.on_plan(norm)   # 断点续跑包刷新（无头 agent 任务才有线程上下文；其余 no-op）
    except Exception:
        pass
    return {"ok": True, "plan": _format_plan(norm), "note": "计划已更新并注入上下文；完成一步立即更新状态并留 evidence 产物证据"}


@tool("memory_save", "把一条可复用的结论/偏好/经验/知识写入持久记忆库（跨会话可检索；内容要具体，别存闲聊）", {
    "content": {"type": "string", "description": "要记住的内容（一句话，具体可复用）"},
    "kind": {"type": "string", "enum": ["knowledge", "experience", "preference"],
             "description": "knowledge=领域知识/事实；experience=任务经验/坑；preference=用户偏好；默认 knowledge"}},
    ["content"], "写入知识库")
def _ti_memory_save(a):
    return memdb.db().remember(a.get("kind") or "knowledge", a.get("content") or "", {"source": "agent"})


@tool("memory_search", "在持久记忆库中语义检索相关记忆（历史里没头绪时先查这里）", {
    "query": {"type": "string", "description": "检索语句"},
    "top_k": {"type": "integer", "description": "返回条数，默认 5"}}, ["query"], "检索知识库")
def _ti_memory_search(a):
    items = memdb.db().recall(a.get("query") or "", top_k=int(a.get("top_k") or 5))
    # token 瘦身 P1：content 截 _MEMORY_SEARCH_CHARS（id/kind/score/meta 保留，供后续操作定位）
    for it in items:
        c = str(it.get("content") or "")
        if len(c) > _MEMORY_SEARCH_CHARS:
            it["content"] = c[:_MEMORY_SEARCH_CHARS]
    return {"ok": True, "count": len(items), "items": items}


@tool("memory_forget", "从持久记忆库删除记忆：按 id 精确删，或按关键词模糊删（命中条目全删）", {
    "id": {"type": "integer", "description": "memory_search 结果里的 id"},
    "keyword": {"type": "string", "description": "关键词（无 id 时用）"}}, [], "删除记忆")
def _ti_memory_forget(a):
    mid = a.get("id")
    if mid:
        return memdb.db().forget(memory_id=int(mid))
    return memdb.db().forget(keyword=(a.get("keyword") or "").strip())


@tool("memory_stats", "查看持久记忆库规模（分类计数/总量）", label="查记忆库规模")
def _ti_memory_stats(_a):
    return memdb.db().stats()


# ─── 多空间向量库面（zvec：政策库/考点/应用数据等共享空间的检索与管理；私有记忆仍走 memory_*） ───

@tool("vdb_list_spaces", "列出向量记忆库的全部空间与规模（agent=你的私有记忆；shared:exam=共享知识库（自定义）；webapp:<应用id>=应用数据；script:<id>=脚本私有）", label="查向量库空间")
def _ti_vdb_list_spaces(_a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    return {"ok": True, "spaces": vdb.spaces(), "stats": vdb.stats()}


@tool("vdb_search", "在向量记忆库做语义+全文融合检索（用户问政策/考点/错题/某应用沉淀的数据时查对应空间；云端 embedding 开启后共享空间是真语义检索）", {
    "query": {"type": "string", "description": "检索语句（自然语言）"},
    "space": {"type": "string", "description": "空间名（缺省 agent；政策考点在 shared:exam；全部空间用 vdb_list_spaces 查）"},
    "top_k": {"type": "integer", "description": "返回条数，默认 5，上限 20"}},
    ["query"], "检索向量库")
def _ti_vdb_search(a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    space = (a.get("space") or "").strip() or "agent"
    topk = min(20, max(1, int(a.get("top_k") or 5)))
    items = vdb.recall_fused(a.get("query") or "", space=space, topk=topk)
    return {"ok": True, "count": len(items), "items": items}


@tool("vdb_scan", "浏览一个向量空间的条目清单（新的在前；可按 kind 过滤——错题本/政策条目/每日出题记录用它）", {
    "space": {"type": "string", "description": "空间名"},
    "kind": {"type": "string", "description": "可选：按 kind 精确过滤"},
    "limit": {"type": "integer", "description": "条数，默认 20，上限 100"}},
    ["space"], "浏览向量空间")
def _ti_vdb_scan(a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    space = (a.get("space") or "").strip()
    if not space:
        return {"ok": False, "error": "space 必填"}
    items = vdb.scan(space=space, kind=(a.get("kind") or "").strip() or None,
                     limit=min(100, max(1, int(a.get("limit") or 20))))
    return {"ok": True, "count": len(items), "items": items}


@tool("vdb_save", "向指定向量空间写入/更新一条知识（space 必填，不再默认 agent；同内容自动去重更新；你的私有记忆用 memory_save，这个用于共享空间/应用数据）", {
    "content": {"type": "string", "description": "内容（≤500 字，要具体）"},
    "space": {"type": "string", "description": "空间名（必填：agent=你的向量私有空间、shared:exam 等共享库、webapp:<应用id>=应用数据；日常私有记忆优先 memory_save）"},
    "kind": {"type": "string", "description": "可选：分类（默认 knowledge）"},
    "meta": {"type": "object", "description": "可选：元数据键值"}},
    ["content", "space"], "写入向量库")
def _ti_vdb_save(a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    space = (a.get("space") or "").strip()
    if not space:
        return {"ok": False, "error": "space 必填（agent/shared:<名>/webapp:<应用id>；私有日常记忆改用 memory_save）"}
    meta = a.get("meta")
    meta = dict(meta) if isinstance(meta, dict) else {}
    meta.setdefault("source", "agent")   # 来源标记：机内 agent 写入（MCP 外部 AI 写入为 mcp；管理页按此筛选）
    return vdb.remember(a.get("content") or "", kind=(a.get("kind") or "knowledge"),
                        meta=meta, space=space)


@tool("vdb_forget", "按主键删除向量空间条目（pk 来自 vdb_search/vdb_scan；⚠️ 不可恢复）", {
    "pks": {"type": "array", "description": "主键列表（删一个也传数组）", "items": {"type": "string"}},
    "space": {"type": "string", "description": "空间名（缺省 agent）"}},
    ["pks"], "删向量条目")
def _ti_vdb_forget(a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    pks = a.get("pks") or []
    if isinstance(pks, str):
        pks = [pks]
    if not pks:
        return {"ok": False, "error": "pks 必填"}
    space = (a.get("space") or "").strip() or "agent"
    return {"ok": True, "deleted": vdb.forget([str(p) for p in pks], space=space)}


# ─── 时光机面（只查不索引；索引是 internal:timemachine 通道的事，pyext/timemachine.py） ───

@tool("timemachine_search", "时光机：检索你过去看过的屏幕内容（你在某 App 里看过什么、什么时间的），情景回忆类问题先用它", {
    "query": {"type": "string", "description": "回忆线索（内容关键词）"},
    "pkg": {"type": "string", "description": "可选：限定 App 包名，如 com.tencent.mm"},
    "days": {"type": "integer", "description": "可选：只查最近 N 天，默认 7"}}, ["query"], "时光机检索")
def _ti_timemachine_search(a):
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    try:
        days = max(1, int(a.get("days") or 7))
    except (TypeError, ValueError):
        days = 7
    pkg = (a.get("pkg") or "").strip()
    try:
        items = vdb.recall_fused(a.get("query") or "", space="shared:timemachine", topk=8)
    except Exception as e:
        msg = str(e)
        if "space" in msg or "bind" in msg or "绑定" in msg:
            return {"ok": False, "error": "时光机尚未积累数据或索引未建"}
        return {"ok": False, "error": "时光机检索失败：%s" % msg}
    since_ms = int(time.time() * 1000) - days * 86400000
    out = []
    for it in items:
        meta = it.get("meta") if isinstance(it.get("meta"), dict) else {}
        ts_start = int(meta.get("ts_start") or 0)
        if ts_start and ts_start < since_ms:
            continue  # days 窗口外（meta 缺 ts_start 的条目不过滤——宁多勿漏）
        if pkg and str(meta.get("pkg") or "") != pkg:
            continue
        content = str(it.get("content") or "")[:200]
        stamp = time.strftime("%m-%d %H:%M", time.localtime(ts_start / 1000.0)) if ts_start else "未知时间"
        out.append({"pk": it.get("pk"), "score": it.get("score"),
                    "content": "[%s · %s] %s" % (stamp, meta.get("pkg") or "?", content),
                    "pkg": str(meta.get("pkg") or ""), "ts_start": ts_start,
                    "ts_end": int(meta.get("ts_end") or 0)})
    return {"ok": True, "count": len(out), "items": out}


# ─── 目标引擎面（用户立长期目标，每日早间引擎照计划推进；注册表 pyext/goals） ───

@tool("goal_create", "立一个长期目标（用户说「帮我立个目标/我要…/监督我…」时用；steps 写阶段目标并可拆 tasks 细分到可执行颗粒度，每项建议写成「内容｜可验证验收标准」并带 due 日期，如阶段「打底期」下拆「完成言语理解10题｜正确率≥70%｜12-21」；每日目标引擎照细分任务推进并验收）", {
    "title": {"type": "string", "description": "目标标题（如：三个月背完 6000 个单词）"},
    "detail": {"type": "string", "description": "可选：背景/约束/衡量标准"},
    "steps": {"type": "array", "description": "阶段步骤列表（每项为字符串「步骤｜验收标准」，或对象 {text,acceptance,tasks}；tasks 为细分可执行任务数组，每项可为字符串「任务｜验收标准」或对象 {text,acceptance,due}，due 写截止日期，如 2026-12-21 或 12-21）", "items": {"anyOf": [{"type": "string"}, {"type": "object", "properties": {"text": {"type": "string"}, "acceptance": {"type": "string"}, "tasks": {"type": "array", "items": {"anyOf": [{"type": "string"}, {"type": "object", "properties": {"text": {"type": "string"}, "acceptance": {"type": "string"}, "due": {"type": "string"}}, "required": ["text"]}]}}}, "required": ["text"]}]}}},
    ["title", "steps"], "立目标")
def _ti_goal_create(a):
    from pyext import goals
    return goals.add(a.get("title"), a.get("detail") or "", a.get("steps") or [])


@tool("goal_list", "查看全部目标（活跃/已归档，含阶段步骤状态、验收标准 acceptance、步骤证据 evidence、卡点 blocker、每步细分任务 tasks（含各自状态/验收/证据/卡点/截止 due）、下一步 next_action 与时间线）", label="查看目标")
def _ti_goal_list(_a):
    from pyext import goals
    return {"ok": True, "goals": goals.load()}


@tool("goal_update", "更新目标进展：重排计划/拆分细化 tasks 细分任务/按阶段或 task_index 更新任务状态/绑验收标准/写证据/标卡点/钉下一步/追加备注（标 done 必须附 evidence，证据来自实际运行/查询/验收结果，写具体数字结论，别只改状态）", {
    "id": {"type": "string", "description": "目标 id（goal_list 里 g_ 开头）"},
    "steps": {"type": "array", "description": "可选：整表替换计划 [{text,status,acceptance,blocker,tasks}]（同文本步骤保留证据/卡点/细分任务）", "items": {"type": "object", "properties": {"text": {"type": "string"}, "status": {"type": "string", "enum": ["pending", "in_progress", "done"]}, "acceptance": {"type": "string"}, "blocker": {"type": "string"}, "tasks": {"type": "array", "items": {"type": "object", "properties": {"text": {"type": "string"}, "status": {"type": "string", "enum": ["pending", "in_progress", "done"]}, "acceptance": {"type": "string"}, "blocker": {"type": "string"}, "due": {"type": "string"}}, "required": ["text"]}}}, "required": ["text"]}},
    "step_index": {"type": "integer", "description": "可选：阶段步骤序号（0 起）"},
    "task_index": {"type": "integer", "description": "可选：细分任务序号（0 起，须配合 step_index；给定时状态/验收/证据/卡点都作用于该任务，步骤状态自动汇总）"},
    "tasks": {"type": "array", "description": "可选：配合 step_index 整表替换该步骤的细分任务 [{text,status,acceptance,blocker,due}]（同文本任务保留证据/卡点/验收）", "items": {"type": "object", "properties": {"text": {"type": "string"}, "status": {"type": "string", "enum": ["pending", "in_progress", "done"]}, "acceptance": {"type": "string"}, "blocker": {"type": "string"}, "due": {"type": "string"}}, "required": ["text"]}},
    "add_tasks": {"type": "array", "description": "可选：配合 step_index 向该步骤追加细分任务（可传字符串「任务｜验收标准」或对象 {text,acceptance,due}；同文本自动去重）", "items": {"anyOf": [{"type": "string"}, {"type": "object", "properties": {"text": {"type": "string"}, "acceptance": {"type": "string"}, "due": {"type": "string"}}, "required": ["text"]}]}},
    "step_status": {"type": "string", "enum": ["pending", "in_progress", "done"]},
    "acceptance": {"type": "string", "description": "可选：配合 step_index（及可选 task_index）绑定/更新该步或该任务的可验证验收标准（空串清除）"},
    "evidence": {"type": "object", "description": "可选：配合 step_index（及可选 task_index）把验收/执行证据写回步骤或细分任务；kind=metric/run/query/artifact/web/screenshot/manual/note，summary 写具体数字结论，ref 写 run_log_id/文件/查询条件", "properties": {"kind": {"type": "string"}, "summary": {"type": "string"}, "ref": {"type": "string"}}, "required": ["summary"]},
    "blocker": {"type": "string", "description": "可选：写当前卡点（配合 step_index+task_index 写任务卡点；只给 step_index 写步骤卡点；都不给写目标卡点）；空串=解除卡点"},
    "clear_blocker": {"type": "boolean", "description": "可选：true 解除卡点（task_index/step_index 决定粒度，都不给解除目标卡点）"},
    "next_action": {"type": "string", "description": "可选：钉下一步/明日第一步（空串清除）"},
    "note": {"type": "string", "description": "可选：进展备注（≤300 字，写具体）"}},
    ["id"], "更新目标进展")
def _ti_goal_update(a):
    from pyext import goals
    gid = (a.get("id") or "").strip()
    if not gid:
        return {"ok": False, "error": "id 必填"}
    step_index = a.get("step_index")
    if step_index is not None:
        try:
            step_index = int(step_index)
        except (TypeError, ValueError):
            return {"ok": False, "error": "step_index 须为整数"}
    task_index = a.get("task_index")
    if task_index is not None:
        try:
            task_index = int(task_index)
        except (TypeError, ValueError):
            return {"ok": False, "error": "task_index 须为整数"}
        if step_index is None:
            return {"ok": False, "error": "task_index 需同时给 step_index（细分任务隶属具体步骤）"}
    evidence = a.get("evidence")
    if evidence is not None and step_index is None:
        return {"ok": False, "error": "evidence 需同时给 step_index（证据必须写回具体步骤或任务）"}
    if a.get("step_status") == "done" and step_index is not None and not evidence and a.get("steps") is None:
        g = goals.get(gid)
        if not g:
            return {"ok": False, "error": "目标不存在: %s" % gid}
        plan = g.get("plan") or []
        if not (0 <= step_index < len(plan)):
            return {"ok": False, "error": "步骤序号越界: %d（共 %d 步）" % (step_index, len(plan))}
        if task_index is not None:
            tasks = plan[step_index].get("tasks") or []
            if not (0 <= task_index < len(tasks)):
                return {"ok": False, "error": "任务序号越界: %d（步骤%d 共 %d 项）"
                                              % (task_index, step_index + 1, len(tasks))}
            if not (tasks[task_index].get("evidence") or []):
                return {"ok": False, "error": "标 done 必须附 evidence（kind+summary+ref，来自实际运行/查询/验收结果）"}
        elif not (plan[step_index].get("evidence") or []):
            return {"ok": False, "error": "标 done 必须附 evidence（kind+summary+ref，来自实际运行/查询/验收结果）"}
    if a.get("steps") is not None:
        r = goals.set_plan(gid, a.get("steps"))
        if not r.get("ok"):
            return r
    if a.get("tasks") is not None:
        if step_index is None:
            return {"ok": False, "error": "tasks 需同时给 step_index（替换某步骤的细分任务）"}
        r = goals.set_tasks(gid, step_index, a.get("tasks"))
        if not r.get("ok"):
            return r
    if a.get("add_tasks") is not None:
        if step_index is None:
            return {"ok": False, "error": "add_tasks 需同时给 step_index（向某步骤追加细分任务）"}
        r = goals.add_tasks(gid, step_index, a.get("add_tasks"))
        if not r.get("ok"):
            return r
    if step_index is not None and a.get("step_status"):
        if task_index is not None:
            r = goals.update_task(gid, step_index, task_index, a.get("step_status"))
        else:
            r = goals.update_step(gid, step_index, a.get("step_status"))
        if not r.get("ok"):
            return r
    if step_index is not None and a.get("acceptance") is not None:
        if task_index is not None:
            r = goals.set_task_acceptance(gid, step_index, task_index, a.get("acceptance"))
        else:
            r = goals.set_acceptance(gid, step_index, a.get("acceptance"))
        if not r.get("ok"):
            return r
    if evidence is not None:
        if isinstance(evidence, str):
            evidence = {"summary": evidence}
        if not isinstance(evidence, dict):
            return {"ok": False, "error": "evidence 须为对象 {kind,summary,ref}"}
        if task_index is not None:
            r = goals.record_task_evidence(gid, step_index, task_index,
                                           evidence.get("kind") or "manual",
                                           evidence.get("summary") or "", evidence.get("ref") or "")
        else:
            r = goals.record_evidence(gid, step_index, evidence.get("kind") or "manual",
                                      evidence.get("summary") or "", evidence.get("ref") or "")
        if not r.get("ok"):
            return r
    if a.get("blocker") is not None:
        if task_index is not None:
            r = goals.set_task_blocker(gid, step_index, task_index, a.get("blocker"))
        else:
            r = goals.set_blocker(gid, a.get("blocker"), step_index)
        if not r.get("ok"):
            return r
    elif a.get("clear_blocker"):
        if task_index is not None:
            r = goals.set_task_blocker(gid, step_index, task_index, "")
        else:
            r = goals.set_blocker(gid, "", step_index)
        if not r.get("ok"):
            return r
    if a.get("next_action") is not None:
        r = goals.set_next_action(gid, a.get("next_action"))
        if not r.get("ok"):
            return r
    if (a.get("note") or "").strip():
        r = goals.append_note(gid, a.get("note"))
        if not r.get("ok"):
            return r
    return {"ok": True, "goal": goals.get(gid)}


@tool("goal_archive", "归档目标（全部步骤完成或用户放弃时用；历史保留可查，活跃清单移除）", {
    "id": {"type": "string"},
    "done": {"type": "boolean", "description": "true=达成归档，false=放弃归档（默认 true）"}}, ["id"], "归档目标")
def _ti_goal_archive(a):
    from pyext import goals
    return goals.archive((a.get("id") or "").strip(), done=bool(a.get("done", True)))


@tool("api_lookup", "查询 pyassist/pyext 内置 API 的完整签名与失败语义（写脚本前对不确定的接口先查，禁止发明不存在的接口）", {
    "module": {"type": "string", "description": "模块名，如 bt / pyassist.voice / result / popup"},
    "func": {"type": "string", "description": "函数名（可选，缺省返回整模块清单）"}}, ["module"], "查 API 文档")
def _ti_api_lookup(a):
    return apiinfo.lookup((a.get("module") or "").strip(), (a.get("func") or "").strip() or None)


@tool("screen_act", "视觉操作手机屏幕（G2）：截屏交给多模态大模型看，自动点/滑/输入循环直到完成目标。慢且费 token，仅当其它工具搞不定时用；需无障碍授权，视觉模型在 设置→意图解析引擎 可单独配", {
    "task": {"type": "string", "description": "要完成的目标（如：把微信未读消息都点开）"},
    "max_steps": {"type": "integer", "description": "最多操作步数（默认 12）"}}, ["task"], "视觉操作屏幕")
def _ti_screen_act(a):
    from pyext import vision  # 延迟导入：依赖无障碍桥，host 测试环境无桥
    cfg = getattr(_RUN_CFG_TLS, "kwargs", None) or {}
    try:
        max_steps = int(a.get("max_steps") or 12)
    except (TypeError, ValueError):
        max_steps = 12
    return vision.act(a.get("task"), max_steps=max_steps, **cfg)




@tool("view_image", "看一张图片（多模态判图）：用户随消息发来的截图/照片（路径见消息末尾的附件清单），或工作区里的任意图片文件。回答「图里是什么/文字写了什么/画面细节」类问题；视觉模型在 设置→意图解析引擎 可单独配", {
    "path": {"type": "string", "description": "图片路径（用户消息附件清单里的绝对路径，或工作区相对路径）"},
    "question": {"type": "string", "description": "可选：想从图里知道什么（缺省=完整描述画面并转录文字）"}}, ["path"], "看图")
def _ti_view_image(a):
    import base64
    import os
    from pyext import vision, workspace  # 延迟导入：host 测试环境无视觉配置
    raw = str(a.get("path") or "").strip()
    if not raw:
        return {"ok": False, "error": "path 必填（用户消息附件清单里的路径，或工作区相对路径）"}
    # 路径安全：绝对路径只允许工作区根/应用目录内（防借看图读任意文件）；相对路径按工作区根
    root = os.path.realpath(workspace.ws_root())
    home = os.path.realpath(os.environ.get("HOME", "."))
    rp = os.path.realpath(raw if os.path.isabs(raw) else os.path.join(root, raw))
    if not (rp == root or rp.startswith(root + os.sep) or rp.startswith(home + os.sep)):
        return {"ok": False, "error": "路径越界（只允许工作区/应用目录内的图片）: %s" % raw}
    if not os.path.isfile(rp):
        return {"ok": False, "error": "图片不存在: %s" % raw}
    ext = rp.rsplit(".", 1)[-1].lower()
    if ext not in ("jpg", "jpeg", "png", "webp", "gif", "bmp"):
        return {"ok": False, "error": "不是图片文件（支持 jpg/png/webp/gif/bmp）: %s" % rp}
    if os.path.getsize(rp) > 8 * 1024 * 1024:
        return {"ok": False, "error": "图片过大（>8MB）——请让用户压缩后再发"}
    with open(rp, "rb") as f:
        b64 = base64.b64encode(f.read()).decode("ascii")
    q = (a.get("question") or "").strip()
    cfg = getattr(_RUN_CFG_TLS, "kwargs", None) or {}
    try:
        vc = vision._cfg(cfg.get("provider"), cfg.get("api_key"), cfg.get("ollama_url"),
                         cfg.get("ollama_model"), cfg.get("openai_base_url"), cfg.get("openai_model"),
                         cfg.get("vision_model"), cfg.get("timeout_sec"),
                         vision_provider=cfg.get("vision_provider"))
        reply = vision._vlm_reply(
            vc, q or "请描述这张图片的内容；图中如有文字请完整转录", b64, 1080,
            system="你是图片判读员。直接回答用户对图片的问题，简洁准确；只输出答案文本。")
        return {"ok": True, "path": rp, "answer": (reply or "").strip()}
    except Exception as e:
        return {"ok": False, "error": "视觉模型调用失败（检查 设置→意图解析引擎 的视觉模型配置）: %s" % e}


# ─── G2 工具分级加载（最大 token 杠杆） ───
# 核心常驻集每轮都发；领域组默认不发，模型调 enable_tools 按需展开（本轮起生效）。
# 只过滤发给 LLM 的 tools 参数——_DISPATCH 不动，已注册工具随时可执行（模型凭记忆/索引也能调）。
# 漂移守卫：tools/tests/test_agent_wave2.py 断言 核心集∪各组 == TOOLS 全集且互不重叠。
_CORE_TOOLS = (
    "list_scripts", "get_script", "create_script", "run_script", "stop_execution", "read_logs",
    "ws_list", "ws_read", "ws_search", "ws_write", "ws_edit", "ws_run",
    "memory_save", "memory_search",
    "think", "update_plan", "api_lookup", "capability_search", "read_skill",
    "goal_list", "query_data", "world_state",
    "device_status", "get_time", "notify",
    "enable_tools", "delegate",
)

# 领域组：组名 → (一句话说明, 成员工具名)
_TOOL_GROUPS = {
    "script_author": ("脚本修改与依赖安装（新建脚本用核心工具 create_script）", ("update_script", "patch_script", "rollback_script", "ensure_imports", "install_package", "list_packages")),
    "triggers": ("触发器管理（定时/事件/通知/实时 agent 触发）与 Watch 观察项（持续观察资源→条件→动作）", ("list_triggers", "create_trigger", "toggle_trigger", "create_agent_trigger", "watch_list", "watch_create", "watch_toggle")),
    "workflows": ("工作流与节点库", ("list_workflows", "run_workflow", "list_nodes")),
    "panels": ("控制面板（读状态/写状态/点卡）", ("list_panels", "get_panel_state", "set_panel_state", "run_panel_card")),
    "webapp": ("WebApp 应用产线（创建/改写/补丁/试跑/验收）", ("create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file", "run_webapp_script", "read_webapp_file", "list_webapps", "verify_webapp")),
    "device_ops": ("本机系统面重操作（全 high 每次确认）：Termux 重型 shell 委托（ffmpeg/原生计算/CLI 等超 Python 沙箱的任务；未装/未授权引导用户去 设置 → 权限与授权 → Termux 联动，别假装成功）、Shizuku shell 级执行（uid 2000 系统面命令 cmd/settings/input/appops/pm 类，无需 root；未装/未启动/未授权/被禁用引导用户去 工具 → Shizuku 处理，别假装成功）、视觉操作屏幕（无障碍+多模态，兜底手段）、view_image 看图（用户发来的图片/工作区图片文件）", ("termux_run", "shizuku_run", "screen_act", "view_image")),
    "services": ("常驻服务管家（proot Ubuntu 服务：定义/启停/日志，开机自启/崩溃重拉；装服务优先 svc_deploy 一站式；工作区 noexec——/root/shared 的二进制必须走 bins 登台才能跑；frp/alist/NoneBot2 等预设一键装；未就绪引导用户去 工具 → 服务管家 先装 Ubuntu 环境，别假装成功）",
                 ("svc_list", "svc_status", "svc_create", "svc_deploy", "svc_start",
                  "svc_stop", "svc_restart", "svc_tail_log", "svc_remove")),
    "notify_ops": ("通知栏操作（列表/内联回复/按钮/清除：消息类通知可不打开 App 直接回，回复发出去收不回）", ("notify_list", "notify_reply", "notify_action", "notify_dismiss")),
    "data_spaces": ("数据空间查询与统计（timeline 时间线=应用使用会话/位置轨迹每 15 分钟采集、notify=通知、actions=agent 写操作留痕；query_data 已入核心常驻）", ("list_data_spaces", "data_stats", "world_rename")),
    "remote": ("跨设备联动（配对/能力/调用/文件）", ("list_devices", "check_device", "device_capabilities", "call_device", "emit_event", "list_remote_files", "download_file")),
    "sessions": ("跨会话引用（读其他会话结论）", ("list_sessions", "read_session")),
    "agent_meta": ("agent 自我沉淀与自我进化（create_skill 沉淀技能模板；submit_proposal 提案投稿；update_profile 画像蒸馏；follow_up 回访；experiment_* 参数实验：立/激活/采纳；ur_resolve 统一资源寻址）", ("create_skill", "submit_proposal", "update_profile", "follow_up", "experiment_list", "experiment_create", "experiment_activate", "experiment_adopt", "ur_resolve")),
    "memory": ("记忆库管理与多空间向量库（memory_* 管持久记忆删除/规模；vdb_* 管向量空间：shared:=自定义共享知识库、webapp:<应用id>=应用沉淀数据、script:<id>=脚本私有；timemachine_search=时光机：检索你看过的屏幕内容；agent 私有记忆走核心工具 memory_save/memory_search）", ("memory_forget", "memory_stats", "vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save", "vdb_forget", "timemachine_search")),
    "ws_admin": ("工作区维护（删除/快照历史/回滚；ur_deps=删前查引用）", ("ws_delete", "ws_history", "ws_restore", "ur_deps")),
    "goals": ("长期目标引擎（立目标/推进备注/归档：每日目标引擎照 steps 推进并汇报；查看目标用核心工具 goal_list）", ("goal_create", "goal_update", "goal_archive")),
    "jobs": ("任务队列（B3：延迟执行/失败退避重试/运行窗口（只在某时段跑，支持跨夜）/幂等键防重复排队/任务链 A 成功→自动入队 B；排队≠直跑，适合「下载完再处理/晚间批量/网络抖动自愈」）", ("job_enqueue", "job_list", "job_cancel")),
    "mcp_admin": ("MCP 服务管理（装 MCP 的标准流程：mcp_search 找包 → mcp_install 一站式装到本机 Ubuntu 托管（自动握手自检，verified=true 本任务即可用；只有自检未过才补 mcp_test）；手头已有服务 URL 用 mcp_register 登记、mcp_remove 移除；装好的服务工具以 mcp__ 前缀并入，默认不进工具表——需要时 enable_tools(groups=[\"mcp\"]) 或 groups=[\"mcp:服务名\"] 展开）",
                  ("mcp_search", "mcp_install", "mcp_test", "mcp_register", "mcp_remove")),
}

# 组中文别名：组名 → 中文别名清单（2026-09-29 评估报告第二梯队⑤）。enable_tools 组名/别名都命中；
# 报错 available 清单与组索引同列「组名（别名）」，模型一次就能猜中。键与 _TOOL_GROUPS 一一对应
# （漂移守卫顺带校验：wave2 钉死 16 组；别名不得撞两组——见 test_agent_wave2 新增断言）。
_GROUP_CN_ALIAS = {
    "script_author": ("脚本", "写脚本", "改脚本"),
    "triggers": ("触发器", "定时任务"),
    "workflows": ("工作流",),
    "panels": ("面板",),
    "webapp": ("网页应用", "WebApp", "应用"),
    "device_ops": ("设备重操作", "系统操作"),
    "services": ("常驻服务", "服务管家"),
    "notify_ops": ("通知", "通知栏"),
    "data_spaces": ("数据空间",),
    "remote": ("跨设备", "远程设备"),
    "sessions": ("会话记录",),
    "agent_meta": ("自我沉淀", "沉淀"),
    "memory": ("记忆", "记忆库"),
    "ws_admin": ("工作区维护",),
    "goals": ("目标",),
    "jobs": ("任务队列", "排队", "重试"),
    "mcp_admin": ("MCP管理", "MCP 服务管理"),
}

# 组名/中文别名 → 规范组名（组名本身恒命中；别名冲突以先注册者为准——注册序即 _GROUP_CN_ALIAS 序，
# 冲突由 test_agent_wave2 的别名唯一性断言钉死，不会静默歧义）。
_GROUP_ALIASES = {}
for _g, _als in _GROUP_CN_ALIAS.items():
    _GROUP_ALIASES[_g] = _g
    for _a in _als:
        _GROUP_ALIASES.setdefault(_a, _g)

# mcp 虚拟组（不入 _TOOL_GROUPS——成员是动态的 mcp__ 前缀外部工具，进静态组会破漂移守卫 101/75 钉死值；
# 组索引注入与 enable_tools 均特判登记）：
# - groups=["mcp"] 展开全部已并入的外部 MCP 工具；groups=["mcp:<服务名>"] 只展开某服务（分级加载，
#   治「装几个 MCP 服务 schema 就膨胀回去」——外部工具默认不进 schema，与内置组同规则）
# - 服务名按工具名中段匹配：mcp__<服务>__<工具>（服务段=注册表名的 mcpc._clean 形，与 capability
#   检索/MCP 条目展示同源）；mcp_install/mcp_test 验证通过会就地热展开该服务（「verified 即可用」契约）
_MCP_GROUP = "mcp"
_MCP_GROUP_INDEX_LINE = (
    "- mcp（外部工具/MCP）：已并入的外部 MCP 服务工具（mcp__ 前缀），默认不进工具表；需要外部能力"
    "（浏览器/翻译/文件系统等）时 enable_tools(groups=[\"mcp\"]) 展开全部、或 groups=[\"mcp:服务名\"]"
    " 只开某个服务（服务名用 capability_search 查 MCP 条目）")

# 内置技能命中时自动展开的领域组（无白名单的内置技能靠名字映射；用户白名单技能按白名单覆盖组展开）
_SKILL_GROUPS = {
    "WebApp 创作": ("webapp", "script_author"),
    "记忆检索": ("memory",),
}

# 任务内已启用的领域组（线程本地；run() 开始重置，enable_tools 写入）
_ENABLED_GROUPS_TLS = threading.local()

# 任务内已展开的 mcp 外部工具服务集（线程本地；同生命周期）：元素=服务名段（mcpc._clean 形），
# 特殊成员 "*"=全部。enable_tools(groups=["mcp"]/["mcp:服务名"]）写入，disable 可减；run() 开始重置。
_ENABLED_MCP_TLS = threading.local()


def _enabled_groups():
    g = getattr(_ENABLED_GROUPS_TLS, "groups", None)
    if g is None:
        g = set()
        _ENABLED_GROUPS_TLS.groups = g
    return g


def _enabled_mcp():
    s = getattr(_ENABLED_MCP_TLS, "svcs", None)
    if s is None:
        s = set()
        _ENABLED_MCP_TLS.svcs = s
    return s


def _parse_group_token(tok):
    """单个组令牌 → ("builtin", 规范组名) / ("mcp", None)=全部外部工具 / ("mcp", 服务名段) / None=不认识。
    组名与 _GROUP_CN_ALIAS 中文别名都命中；mcp 系：mcp=全部已并入 mcp__ 工具，mcp:<服务名>=按服务
    （服务名归一为工具名中段 mcpc._clean 形，中文服务名也能命中）。"""
    t = str(tok or "").strip()
    if not t:
        return None
    low = t.lower()
    if low == _MCP_GROUP:
        return ("mcp", None)
    if low.startswith(_MCP_GROUP + ":"):
        svc = mcpc._clean(t.split(":", 1)[1])
        return ("mcp", svc) if svc else None
    canon = _GROUP_ALIASES.get(t)
    return ("builtin", canon) if canon else None


def _available_groups():
    """报错/索引用的可用组清单：内置组「组名（别名）」+ mcp 虚拟组两种形态，组名与中文别名同列。"""
    out = ["%s（%s）" % (g, "/".join(_GROUP_CN_ALIAS[g])) for g in sorted(_TOOL_GROUPS)]
    out.append("%s（外部工具/MCP：全部已并入的外部服务工具）" % _MCP_GROUP)
    out.append("%s:<服务名>（按服务展开；服务名见 capability_search 的 MCP 条目）" % _MCP_GROUP)
    return out


def _mcp_enabled_tools(ext_tools):
    """G2 分级加载的出口过滤器：按已展开 mcp 服务集筛外部工具 schema（默认全不进——与内置组同规则）。
    ext_tools 为 run() 持有的可变列表（_EXT_TLS 热刷新就地改内容，本函数每轮按引用现筛，锚点不破）。"""
    svcs = _enabled_mcp()
    if not svcs or not ext_tools:
        return []
    if "*" in svcs:
        return list(ext_tools)
    out = []
    for t in ext_tools:
        parts = (t.get("function") or {}).get("name", "").split("__")
        if len(parts) >= 3 and parts[1] in svcs:
            out.append(t)
    return out


def _mcp_hot_enable(svc_name):
    """mcp_install/mcp_test 成功后调用：把该服务加进本任务已展开的 mcp 集（线程本地）。
    「verified 即本任务可用」契约在分级加载下保持成立——否则工具进了 ext_tools 但 schema 未展开。
    白名单场景 ext_tools 恒空，加进来也无泄漏；disable=["mcp:服务名"] 可随时收回。"""
    if svc_name:
        _enabled_mcp().add(mcpc._clean(svc_name))


def _groups_covering(tool_names):
    """覆盖给定工具名集合所需的领域组（白名单技能/子代理的自动展开用）。"""
    names = set(tool_names or ())
    return {g for g, (_d, members) in _TOOL_GROUPS.items() if names & set(members)}


def _request_tool_schemas(enabled, allowed=None):
    """G2 本轮请求的工具 schema：核心常驻 ∪ 已启用领域组；allowed 非空再按白名单交集。
    返回列表保持 TOOLS 注册序（稳定，利于端侧前缀缓存）。"""
    names = set(_CORE_TOOLS)
    for g in enabled:
        names.update(_TOOL_GROUPS.get(g, (None, ()))[1])
    if allowed is not None:
        names &= set(allowed)
    return [t for t in TOOLS if t["function"]["name"] in names]


@tool("enable_tools", "启用/关闭领域工具组（本轮起生效；组名或中文别名均可，如「memory」或「记忆」；外部 MCP 工具走 mcp 组：groups=[\"mcp\"] 展开全部 mcp__ 工具、groups=[\"mcp:服务名\"] 按服务展开；装好的服务经 mcp_test/mcp_install 验证后自动展开对应服务）。默认只加载核心工具，需要某领域能力前先展开对应组；长任务后段可用 disable 关掉不再用的组给 schema 瘦身", {
    "groups": {"type": "array", "items": {"type": "string"},
               "description": "要启用的组：组名/中文别名/mcp/mcp:服务名（可用组见系统提示里的工具组索引）"},
    "disable": {"type": "array", "items": {"type": "string"},
                "description": "要关闭的已展开组（语法同 groups；与 groups 至少传一个）"}},
    [], "启停工具组")
def _ti_enable_tools(a):
    """启用/关闭领域组（模型 → 本工具 → 线程本地 enabled 集合；主循环每轮按集合重建 schema）。
    groups 只增、disable 只减——线程本地集合支持删减后 schema 随之瘦身（2026-09-29 评估报告⑤）。"""
    groups = a.get("groups")
    disable = a.get("disable") or []
    if not isinstance(disable, list):
        return {"ok": False, "error": "disable 必须是数组", "available": _available_groups()}
    if (not isinstance(groups, list) or not groups) and not disable:
        return {"ok": False, "error": "groups 必须是非空数组（或只传 disable 关闭已展开的组）",
                "available": _available_groups()}
    parsed, bad = [], []
    for g in (groups or []):
        p = _parse_group_token(g)
        (parsed.append(p) if p is not None else bad.append(str(g)))
    if bad:
        return {"ok": False, "error": "未知工具组：%s（从 available 里选，组名和中文别名都可以）" % "、".join(bad),
                "available": _available_groups()}
    enabled = _enabled_groups()
    mcp_svcs = _enabled_mcp()
    newly, closed, skipped = [], [], []
    for kind, key in parsed:
        if kind == "builtin":
            if key not in enabled:
                newly.append(key)
            enabled.add(key)
        elif key is None:                    # mcp=全部已并入外部工具
            if "*" not in mcp_svcs:
                newly.append(_MCP_GROUP)
            mcp_svcs.add("*")
        else:                                # mcp:<服务名>
            if key not in mcp_svcs:
                newly.append("%s:%s" % (_MCP_GROUP, key))
            mcp_svcs.add(key)
    for d in disable:
        p = _parse_group_token(d)
        if p is None:
            skipped.append(str(d))           # 关闭名单里不认识的条目（可能已被摘除），忽略不报错
            continue
        kind, key = p
        if kind == "builtin":
            if key in enabled:
                enabled.discard(key)
                closed.append(key)
        elif key is None:
            if mcp_svcs:
                mcp_svcs.clear()
                closed.append(_MCP_GROUP)
        elif key in mcp_svcs:
            mcp_svcs.discard(key)
            closed.append("%s:%s" % (_MCP_GROUP, key))
    out = {"ok": True, "enabled": sorted(newly), "disabled": closed}
    if skipped:
        out["skipped_disable"] = skipped
    notes = []
    if newly:
        notes.append("已展开：%s；其工具现在可直接调用" % "、".join(sorted(newly)))
    if closed:
        notes.append("已关闭：%s" % "、".join(closed))
    out["note"] = "；".join(notes) or "无变化（目标组均已在对应状态）"
    return out


@tool("capability_search", "检索本机全部资源与能力（内置工具组/核心工具/外部 MCP 服务/暴露脚本/WebApp/工作流/面板/触发器/常驻服务/记忆空间/远程设备，11 类统一资源目录）。拿不准有什么能力、该启用哪个组、怎么调用时先查它；每条带统一资源 uri（pyres://），配 ur_resolve 一跳换调用指引", {
    "query": {"type": "string", "description": "检索词（中英文均可，如「通知」「翻译」「截图」）"},
    "limit": {"type": "integer", "description": "最多返回条数（默认 8）"}}, ["query"], "检索能力")
def _ti_capability_search(a):
    """统一能力注册表检索入口（数据源见 pyext/capability.py；结果截 1500 字符防爆上下文）。"""
    return capability.search_result_json(a.get("query"), limit=a.get("limit") or 8, max_chars=1500)


@tool("ur_resolve", "统一资源寻址：把资源 uri（pyres://<kind>/<key>，来自 capability_search 结果）换成一跳调用指引（tool+args 或 open 深链）。只给指引不代执行——拿到指引后照常发起工具调用；支持按暴露名/服务名等别名寻址", {
    "uri": {"type": "string", "description": "统一资源 uri，如 pyres://script/42 或 pyres://service/frpc"}}, ["uri"], "资源寻址")
def _ti_ur_resolve(a):
    uri = (a.get("uri") or "").strip()
    if not uri:
        return {"ok": False, "error": "uri 必填（capability_search 结果里的 uri 字段）"}
    try:
        return capability.resolve(uri)
    except Exception as e:
        return {"ok": False, "error": "寻址失败: %s" % e}


@tool("ur_deps", "查一个脚本被谁引用（触发器/存活队列任务/插件登记）——删除或大改前先做尽职调查，别静默弄断别人的自动化", {
    "id": {"type": "integer", "description": "脚本 id（list_scripts 可查）"}}, ["id"], "查资源引用")
def _ti_ur_deps(a):
    try:
        sid = int(a.get("id"))
    except (TypeError, ValueError):
        return {"ok": False, "error": "id 必须是整数"}
    return _bridge_tool("impactOf", sid)


# ─── G3 分级委派 delegate 子代理（只读/可写两级 + 多级委派） ───
# 只读底座白名单（list_*/get_*/read_*/检索类），复用技能白名单机制在 _exec_tool 层拦截越权工具；
# write 模式追加保守可写面（_DELEGATE_WRITE_EXTRA，原则=产物创建可给，系统/执行/外发/删除不给）。
# 多级委派：主=0，子代理最深第 2 层（第 2 层白名单不含 delegate）；轮数上限随层递减（8→5）；
# 全局并发闸 _DELEGATE_ACTIVE ≤3 防失控。线程本地 _PLAN_TLS/_TASK_CONFIRM_TLS 天然隔离计划与确认状态。
_DELEGATE_TOOLS = frozenset({
    "list_scripts", "get_script", "list_triggers", "list_workflows", "list_nodes",
    "list_panels", "list_webapps", "list_packages", "list_data_spaces", "list_devices",
    "list_remote_files", "list_sessions", "goal_list", "get_panel_state", "get_time",
    "read_webapp_file", "read_skill", "read_session", "read_logs",
    "ws_list", "ws_read", "ws_search", "query_data", "data_stats", "notify_list",
    "memory_search", "memory_stats",
    "vdb_list_spaces", "vdb_search", "vdb_scan",
    "api_lookup", "think", "device_status",
})

# write 模式追加的保守可写面（全部不在 _DANGER_LEVEL 内=免确认即可执行；成员逐一甄别）：
# - create_script/update_script/patch_script/create_webapp/write_webapp_file/scaffold_webapp/patch_webapp_file/
#   ws_write/ws_edit：产物创建面，沙箱内 + codecheck 静态校验/版本历史/快照回滚兜底
# - memory_save/vdb_save：记忆与向量写入（forget/delete 系一律不给）
# - goal_update：目标进展备注/整表重排（数据产物；goal_create/goal_archive 自 S0 起入 mid 确认族——
#   创建=每日自主烧 token 的执行面、归档=停引擎无反向出口，回主代理弹窗，与 create_skill E2 排除同原则）
# 明确排除：执行面（run_script/ws_run/run_workflow/install_package/verify_webapp/stop_execution 等 mid 族——
# 子代理线程弹不了确认窗，产物由主代理试跑验收）、触发器/通知外发/远程设备写/删除回滚（high 族）、
# download_file（S0 起 mid 确认族）、
# create_skill（E2 起入 mid 确认族——技能沉淀回主代理弹窗执行）、
# rollback_script（回滚是修复操作，与 create_skill 排除同原则——留给主代理）、
# termux_run/set_panel_state/submit_proposal（系统态或外发）、svc_* 服务管理（执行/定义面，含 mid/high 确认——
# 常驻服务启停与定义归主代理）、mcp 外部工具（白名单场景本就不并入）。
_DELEGATE_WRITE_EXTRA = frozenset({
    "create_script", "update_script", "patch_script",
    "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
    "ws_write", "ws_edit",
    "memory_save", "vdb_save",
    "goal_update",
})

_DELEGATE_MAX_DEPTH = 2               # 委派最深到第 2 层（主 agent=0）
_DELEGATE_MAX_ROUNDS = {1: 8, 2: 5}   # 每层子代理轮数上限（随层递减，防深层空转）
_DELEGATE_MAX_CONCURRENT = 3          # 全局同时在跑的委派线程上限（防失控）
_DELEGATE_ANSWER_CHARS = 2500         # 结论回传阈值：超出落盘工作区、只回摘要+文件路径。
                                      # 口径：answer≤2500 + 前置键（message/full_report/note）后整体 <3000，
                                      # 远低于主循环 tool 结果 8000 截断线，双截断不打架
_DELEGATE_LOCK = threading.Lock()
_DELEGATE_ACTIVE = [0]                # 全局在跑委派线程数（进程级，跨线程共享）
# 子代理线程标记：__PA__ 事件带 delegate=true（主 agent 事件流不混淆）；depth=本线程所处委派层
_DELEGATE_TLS = threading.local()


def _delegate_allowed(mode, child_depth):
    """子代理白名单：只读底座 +（write 模式）保守可写面；未满最深层的带 delegate（可再委派一层）。"""
    tools = set(_DELEGATE_TOOLS)
    if mode == "write":
        tools |= _DELEGATE_WRITE_EXTRA
    if child_depth < _DELEGATE_MAX_DEPTH:
        tools.add("delegate")
    return tools


def _write_delegate_report(task, answer, mode, depth, elapsed):
    """超长结论落盘 <工作区>/shared/delegate/report-*.md，返回工作区相对路径（失败 None）。
    走 workspace.write_file（与 ws_write 工具同通道：沙箱前缀校验/父目录自建；.md 不过 py 校验），
    父代理随后用既有 ws_read 即可读全文。"""
    try:
        import uuid
        from pyext import workspace
        rel = "shared/delegate/report-%s-%s.md" % (
            time.strftime("%Y%m%d-%H%M%S"), uuid.uuid4().hex[:6])
        header = ("# 子代理结论全文\n\n- 任务：%s\n- 模式：%s｜层级：第 %d 层｜耗时：%.1f 秒\n"
                  "- 全文 %d 字符\n\n---\n\n" % (
                      " ".join((task or "").split())[:80],
                      "write" if mode == "write" else "readonly", depth, elapsed, len(answer)))
        r = workspace.write_file(rel, header + answer)
        if isinstance(r, dict) and r.get("ok"):
            return r.get("path") or rel
        print("[delegate] 结论落盘失败：%s" % (r.get("error") if isinstance(r, dict) else r))
    except Exception as e:
        print("[delegate] 结论落盘失败（忽略）: %s" % e)
    return None


@tool("delegate", "派一个子代理在新线程独立上下文干活并回汇报。默认只读（mode=readonly）：并行调查/盘点，「查清楚 X 再回来汇报」——同一轮里发起多个 delegate 调用会真并发执行（多路调查请放同一轮一起派），全部完成后进下一轮。mode=write 开放保守可写面：建改脚本/工作区文件/WebApp、写记忆/目标进展等产物——但执行试跑、触发器、通知外发、远程、删除一律没有，需用户确认的动作它会给建议、由你自己执行确认。子代理可再委派一层（全局最深 2 层、同时最多 3 个在跑）", {
    "task": {"type": "string", "description": "子任务指令（写清楚要什么结论/产物）"},
    "mode": {"type": "string", "enum": ["readonly", "write"],
             "description": "readonly（默认，只读调查）| write（可创建/修改产物）"},
    "max_rounds": {"type": "integer", "description": "子代理最多思考轮数（默认按层：第 1 层 8、第 2 层 5）"}},
    ["task"], "派子代理")
def _ti_delegate(a):
    task = (a.get("task") or "").strip()
    if not task:
        return {"ok": False, "error": "task 必填且非空"}
    mode = str(a.get("mode") or "readonly").strip().lower()
    if mode not in ("readonly", "write"):
        return {"ok": False, "error": "mode 只能是 readonly 或 write"}
    depth = int(getattr(_DELEGATE_TLS, "depth", 0) or 0)  # 本线程所处层：主 agent=0
    child_depth = depth + 1
    if child_depth > _DELEGATE_MAX_DEPTH:
        return {"ok": False, "error": "已达委派深度上限（最深第 %d 层），请自己完成或把结论带回上层"
                                      % _DELEGATE_MAX_DEPTH}
    limit = _DELEGATE_MAX_ROUNDS.get(child_depth, 5)
    try:
        mr = min(limit, max(1, int(a.get("max_rounds") or limit)))
    except (TypeError, ValueError):
        mr = limit
    # 全局并发闸：超上限直接拒绝（可自愈——稍后或自己干），不放任线程失控
    with _DELEGATE_LOCK:
        if _DELEGATE_ACTIVE[0] >= _DELEGATE_MAX_CONCURRENT:
            return {"ok": False, "error": "委派通道繁忙：全局已有 %d 个子代理在跑（上限 %d），"
                                          "请稍后再派或自己直接做" % (
                                              _DELEGATE_ACTIVE[0], _DELEGATE_MAX_CONCURRENT)}
        _DELEGATE_ACTIVE[0] += 1
    cfg = getattr(_RUN_CFG_TLS, "kwargs", None) or {}
    parent_log = taskctx.get()  # A1：父任务归属（子代理新线程 TLS 为空，必须捕获显式透传）
    box = {}
    mode_label = "可写" if mode == "write" else "只读"
    brief = " ".join(task.split())[:12]

    def _work():
        _DELEGATE_TLS.active = True        # 本线程 __PA__ 事件打 delegate 标记
        _DELEGATE_TLS.depth = child_depth  # 嵌套委派时据此算下一层
        taskctx.bind_thread(parent_log)    # A1：子代理线程输出归属父任务 logId（Kotlin 线程表）
        try:
            box["final"] = run(task,
                               provider=cfg.get("provider") or "openai",
                               api_key=cfg.get("api_key"),
                               ollama_url=cfg.get("ollama_url"),
                               ollama_model=cfg.get("ollama_model"),
                               openai_base_url=cfg.get("openai_base_url"),
                               openai_model=cfg.get("openai_model"),
                               timeout_sec=cfg.get("timeout_sec"),
                               vision_model=cfg.get("vision_model"),
                               history=None,            # 全新上下文，不背主 agent 历史
                               allowed_tools=_delegate_allowed(mode, child_depth),
                               max_rounds=mr,
                               source="子代理(%s·第%d层)" % (mode_label, child_depth))
        except Exception as e:
            box["error"] = "%s" % e
        finally:
            taskctx.unbind_thread()

    print("[delegate] 子代理启动（%s·第%d层·≤%d轮·全局 %d/%d）：%s" % (
        mode_label, child_depth, mr, _DELEGATE_ACTIVE[0], _DELEGATE_MAX_CONCURRENT, task[:80]))
    # 可观测：委派层级/模式上屏（AI 页状态行 + 运行日志步骤；AgentEventParser 对 stage 通用解析）
    _emit_ui("stage", name="子代理·%s（%s·第%d层）" % (brief, mode_label, child_depth))
    t0 = time.time()
    th = threading.Thread(target=_work, daemon=True, name="agent-delegate-d%d" % child_depth)
    try:
        th.start()
        th.join()   # 工具调用本身是阻塞语义：等子代理跑完再回填结论
    finally:
        with _DELEGATE_LOCK:
            _DELEGATE_ACTIVE[0] -= 1
    elapsed = time.time() - t0
    if "error" in box:
        _emit_ui("stage", name="子代理·%s 失败（%.0f秒）" % (brief, elapsed))
        return {"ok": False, "error": "子代理执行异常: %s" % box["error"]}
    final = (box.get("final") or "").strip()
    print("[delegate] 子代理完成（%s·第%d层·耗时%.1f秒）：%s" % (
        mode_label, child_depth, elapsed, final[:80]))
    _emit_ui("stage", name="子代理·%s 完成（%.0f秒）" % (brief, elapsed))
    # 回填键序 = 截断安全序：message/truncated/full_report/note 前置，answer 殿后——
    # 主循环 tool 结果统一截 8000，即使再裁一刀，落盘路径与 ws_read 指引也保得住（dict 序=json 序）
    out = {"ok": True,
           # message 进 _brief_result 摘要键 → 层级/模式/耗时落进日志步骤与思维链工具条目
           "message": "子代理完成（%s·第%d层·耗时%.1f秒）" % (mode_label, child_depth, elapsed),
           "truncated": len(final) > _DELEGATE_ANSWER_CHARS}
    if out["truncated"]:
        rel = _write_delegate_report(task, final, mode, child_depth, elapsed)
        if rel:
            out["full_report"] = rel
            out["note"] = "结论过长：全文在工作区文件 %s，需要细节时用 ws_read 读取；answer 是开头摘要" % rel
        else:
            out["note"] = "结论过长已截断（落盘失败，全文不可用）；answer 是开头摘要"
    out["answer"] = final[:_DELEGATE_ANSWER_CHARS]
    return out


# ─── MCP 管理面（mcp_admin 组：找包 → 装到本机托管 → 注册 → 验证；实现 pyext/mcpc_admin） ───

# 本任务外部 MCP 工具表热刷新（mcp_test 验证通过 → 本任务立刻并入）：
# run() 启动时把 ext_tools/ext_dispatch 的可变引用落线程本地；mcp_test 成功后就地重采刷新
# （列表/字典就地变更——主循环每轮 tools_req = ... + ext_tools 与 _exec_tool(ext_dispatch) 都按
# 引用读，下一轮请求即带新工具）。白名单技能场景不并入外部工具（ctx=None，刷新静默 no-op）。
_EXT_TLS = threading.local()


def _refresh_ext_tools():
    """重采外部 MCP 工具表并就地刷新本任务工具面（mcp_test 成功后调用）。
    返回 True=本任务工具表已更新；False=当前任务无外部工具面（白名单场景）或刷新失败——
    静默不放大：下个任务 run() 启动自然重采，绝不因刷新失败把「验证通过」改判成失败。"""
    ctx = getattr(_EXT_TLS, "ctx", None)
    if not ctx:
        return False
    try:
        mcpc.reset_agent_tools_cache()
        tools, dispatch = mcpc.agent_tools(timeout=_MCP_LIST_TIMEOUT)
        ctx["tools"][:] = tools
        ctx["dispatch"].clear()
        ctx["dispatch"].update(dispatch or {})
        return True
    except Exception as e:
        print("[agent] 外部工具表热刷新失败（忽略，下个任务重采）: %s" % e)
        return False


@tool("mcp_search", "搜索可安装的 MCP 服务包（npmmirror + MCP 官方注册表，返回包名/描述/版本候选，官方源不可达自动降级注明）。装 MCP 的标准流程：mcp_search 找包 → mcp_install 一站式装+自检", {
    "query": {"type": "string", "description": "检索词（如 filesystem、notion、time、fetch）"},
    "limit": {"type": "integer", "description": "每个来源最多返回条数（默认 5）"}},
    ["query"], "搜 MCP 包")
def _ti_mcp_search(a):
    return mcpc_admin.search(a.get("query"), limit=a.get("limit") or 5)


@tool("mcp_install", "一站式安装托管 MCP 服务到本机 Ubuntu 环境（npm/pip 包 → 127.0.0.1 常驻 HTTP 端点，自动登记进 MCP 客户端并开自启，App 重启自动复活）。装包在主进程跑（最长 ~15 分钟，输出不占上下文），装完自动握手自检并返回 tools 数——verified=true 即本任务可用（mcp__ 前缀工具热并入），不用再手工 mcp_test。标准流程：mcp_search 找包 → mcp_install 装+自检", {
    "name": {"type": "string", "description": "服务名（小写字母/数字起头，≤32 位可含 -_；登记后叫 ubuntu-<name>）"},
    "channel": {"type": "string", "enum": ["npm", "pip"], "description": "安装通道（npm 包 / pypi 包）"},
    "package": {"type": "string", "description": "包名（如 @modelcontextprotocol/server-filesystem、mcp-server-time）"},
    "start_cmd": {"type": "string", "description": "启动命令（缺省按通道推导：npm=npx -y <包>，pip=python3 -m <包名横线转下划线>；包无 __main__.py 时须显式给 console script 形态）"},
    "port": {"type": "integer", "description": "代理端口（缺省池内自动分配，一般别传）"}},
    ["name", "channel", "package"], "装 MCP 服务")
def _ti_mcp_install(a):
    r = mcpc_admin.install(a.get("name"), a.get("channel"), a.get("package"),
                           start_cmd=a.get("start_cmd"), port=a.get("port"))
    if r.get("ok"):
        # 装完即热并入本任务工具面（注册表已变——2026-09 普查实证：缺这步时 verified=true 后
        # 模型调 mcp__ 工具必吃「未知工具」+熔断；白名单场景/刷新失败不放大，如实标注）；
        # 分级加载（2026-09-29）：同时就地展开 mcp:<服务> 组——工具进了 ext_tools 但 schema
        # 不展开的话模型照样拿不到定义（注册名=ubuntu-<name>，与 ext_tools 服务段同源）
        merged = _refresh_ext_tools()
        _mcp_hot_enable("ubuntu-" + str(a.get("name") or ""))
        r["note"] = (r.get("note") or "") + (
            "；本任务工具表已热并入并自动展开该服务，可直接调用 mcp__ 前缀工具" if merged
            else "；本任务未热并入（白名单场景或刷新未成），下个任务自动可用")
    return r


@tool("mcp_register", "注册外部 MCP 服务进客户端（手头已有服务 URL 时；本机要新装服务别用这个，走 mcp_install）。注册表由系统写入并校验（名称冲突/URL 非法/注册表损坏会如实报错），别用 ws_edit 裸改注册表文件", {
    "name": {"type": "string", "description": "服务名（唯一键，agent 按名引用；勿含空白）"},
    "url": {"type": "string", "description": "服务 URL（http(s)://...，Streamable HTTP 单端点）"},
    "token": {"type": "string", "description": "Bearer token（可选）"}},
    ["name", "url"], "注册 MCP 服务")
def _ti_mcp_register(a):
    r = mcpc_admin.register(a.get("name"), a.get("url"), token=a.get("token"))
    if r.get("ok"):
        mcpc.reset_agent_tools_cache()   # 注册表已变：清 tools/list 缓存（新服务无缓存，防御性一致性）
        r["note"] = "已注册；用 mcp_test 验证连通后，新任务起其工具以 mcp__ 前缀自动并入"
    return r


@tool("mcp_remove", "移除 MCP 服务：外部服务摘注册表；本机托管自定义服务（ubuntu- 前缀）连进程/端点/登记/标记全量卸载；托管预设服务停止并注销（安装标记保留，管理页可重启）", {
    "name": {"type": "string", "description": "服务名（注册表里的 name）"}},
    ["name"], "移除 MCP 服务")
def _ti_mcp_remove(a):
    r = mcpc_admin.remove(a.get("name"))
    if r.get("ok"):
        mcpc.reset_agent_tools_cache()   # 注册表已变：清 tools/list 缓存
    return r


@tool("mcp_test", "测试 MCP 服务连通性（握手 + 拉工具清单；托管服务冷启动会自动等就绪，最长约 2 分钟）。装完/注册完立刻用它验证——通过后本任务后续即可直接调用该服务的 mcp__ 工具", {
    "name": {"type": "string", "description": "服务名（注册表里的 name）"},
    "timeout": {"type": "integer", "description": "等就绪秒数（默认 120，覆盖托管服务冷启动）"}},
    ["name"], "测 MCP 服务")
def _ti_mcp_test(a):
    r = mcpc_admin.test(a.get("name"), wait_ready_s=a.get("timeout") or 120)
    if r.get("ok"):
        merged = _refresh_ext_tools()
        # 分级加载：验证通过就地展开 mcp:<服务> 组，「本任务即可直接调用」契约保持成立
        _mcp_hot_enable(a.get("name"))
        r["note"] = ("验证通过：本任务工具表已刷新并自动展开该服务，现在即可直接调用其工具（mcp__ 前缀）"
                     if merged else
                     "验证通过：下个任务起该服务工具以 mcp__ 前缀自动并入工具表")
    return r


_finalize_registry()


# ═══ _tool_gateway 统一工具网关（S2a：散在主循环的策略收编为五道闸）═══
# 编排链（括号=执行位）：
#   Gate 1 SchemaGate     参数形态闸：合法 JSON 但非 object（数组/标量）明确拒绝，不再静默改 {}
#                         （_exec_tool 内，内置/MCP 通道同构）
#   Gate 2 CircuitBreaker 结果感知熔断：窗口元素=（语义指纹, 结果签名）对，拿到结果后记窗，
#                         同对窗内第 3 次 → 回填结果替换为熔断错误（主循环 _finish_call——
#                         跨调用窗口状态在循环侧，并发 delegate 收尾也在主循环过闸，无竞态）
#   Gate 3 RiskGate       危险分级确认：low 免 / mid 三态任务内缓存 / high 每次；长参数弹窗可滚动看全文
#                         （_exec_tool 内）
#   Gate 4 Journal        行动留痕：固定写类集合 + mcp__ 只读启发（_exec_tool 执行成功后）
#   Gate 5 ResultShaper   结果塑形：回填文本 8000 截断 + 读类分页指引 / 执行类截断标记（_finish_call 回填出口）
# G7 recoverable 契约为网关统一出口（_exec_tool 包装层）。除 Gate 1 拒绝非 dict、Gate 2 指纹归一化、
# Gate 3 长参数全文三处明确增强外均为既有逻辑收编、行为不变（test_agent_gateway.py + 既有 wave/s0 用例钉死）。

# ─── Gate 1 SchemaGate：参数形态闸 ───

def _gate_parse_args(args_str):
    """解析工具参数，返回 (args, None) 合法 / (None, 错误 dict) 拒绝。
    合法 JSON 但不是 object（数组/字符串/数字等）：旧行为静默改 {}，工具带着空参数乱报「必填」
    或误执行——现明确拒绝。文案含「参数」→ G7 recoverable=True（模型改用对象参数即可自愈）。
    内置与 MCP 透传通道同构（_exec_tool_impl 统一在分发前过闸）。"""
    try:
        args = json.loads(args_str) if args_str else {}
    except Exception:
        return None, {"ok": False, "error": "工具参数不是合法 JSON"}
    if not isinstance(args, dict):
        kind = {list: "数组", str: "字符串", bool: "布尔", int: "数字", float: "数字",
                type(None): "null"}.get(type(args), "非标量")
        return None, {"ok": False, "error":
                      "工具参数必须是 JSON object（{...}），收到的是%s；请改用对象参数（键值对）重试" % kind}
    return args, None


# ─── Gate 2 CircuitBreaker：结果感知熔断（v2）───
# v1 在执行前记窗、成功/失败同等计数：patch_script 对同脚本打第 3 个补丁、轮询查状态第 3 次
# 都被误熔，而无进展空调用反而不熔。v2 窗口元素=（语义指纹, 结果签名）对：
#   - 指纹沿用目标归一化（参数换皮逃不掉，见 _breaker_fingerprint）；
#   - 结果签名=ok标志+结果摘要归一哈希（摘要取 _brief_result 同款关键字段，纯函数可测）；
#   - 记窗点挪到拿到结果后（主循环 _finish_call）；熔断判定=同（指纹,签名）对窗内第 3 次——
#     该次调用已执行（结果才知道是否无进展），其回填结果被替换为熔断错误（recoverable=False）。
# 行为语义：① 同目标同错误第 3 次 → 熔（同错重试）；② 成功的写类调用永不熔（副作用=真实推进，
# ack 文本相同不算空转——补丁逐段填充正道）；成功的查询类调用结果各异不熔（轮询有进展），
# 相同则熔（③ 无进展空调用）。豁免（think/update_plan）与窗口 6 不变。
_BREAKER_WINDOW = 6        # 近 N 次调用窗口
_BREAKER_TRIP = 3          # 窗口内同（指纹,签名）对第 N 次熔断

# P5：熔断指纹豁免——think/update_plan 以相同参数重复调用是合法行为（重复梳理思路/原表刷新
# 计划），各自有 think nudge/计划收尾拦截兜底，不构成死循环；计入指纹会误伤（重复调用熔断）。
_BREAKER_EXEMPT = {"think", "update_plan"}

# 写入类工具面（熔断 v2 的成功豁免 + think nudge v2 的「有进展」判定共用）：前缀命中
# （ws_write/ws_edit/patch_*/create_*/write_*/scaffold_*/update_* 一族）或精确在册。
# mcp__ 外部工具保守按非写类（查询面）处理。
_WRITE_TOOL_PREFIX = ("ws_write", "ws_edit", "patch_", "create_", "write_", "scaffold_", "update_")
_WRITE_TOOL_EXACT = {"memory_save", "vdb_save", "rollback_script", "ws_delete", "ws_restore",
                     "set_panel_state", "goal_create", "goal_update"}


def _is_write_tool(name):
    """写入类判定（纯函数）：有产物/状态推进的工具面——成功调用即视为有进展。"""
    n = str(name or "")
    return n.startswith(_WRITE_TOOL_PREFIX) or n in _WRITE_TOOL_EXACT


def _result_signature(result, tool_name):
    """结果签名（纯函数可测）= ok标志 + 结果摘要归一哈希（md5 前 10 位）。
    摘要取 _brief_result 同款关键字段（错误首段/实体紧凑表/path+content 头/count/output/message 等），
    空白坍缩归一——同一份「无进展」结果签名必相同，结果有任何实质变化签名即变。"""
    if not isinstance(result, dict):
        return "x|" + hashlib.md5(repr(result).encode("utf-8")).hexdigest()[:10]
    ok = "1" if result.get("ok") is not False else "0"
    brief = " ".join(_brief_result(result, tool_name).split())
    return ok + "|" + hashlib.md5(brief.encode("utf-8")).hexdigest()[:10]

# 目标参数键（小写精确命中）与后缀命中：路径/id/name/url/命令——「同一目标」的判定基准
_BREAKER_TARGET_KEYS = ("path", "url", "id", "name", "command")
_BREAKER_TARGET_SUFFIX = ("_id", "_path", "_name", "_url", "_command")
# mcp__ 专用目标键表（外部工具高频参数名）：换皮重试同服务同工具（改无关参数、同 query 再发）
# 也归一同指纹，（指纹,签名）计数拦得住——诊断：死服务换参重试逃熔断死循环到 30 分钟强杀
_MCP_BREAKER_TARGET_KEYS = ("query", "q", "text", "sql", "uri", "key", "city")
# 翻页参数：归一原值参与指纹（不同页=不同调用，保护分页续读不被误熔断）
_BREAKER_PAGE_KEYS = ("offset", "page", "cursor")

# 引号归一字符表（首尾剥除）：半角/全角/中文引号
_BREAKER_QUOTES = "\"'`「」『』“”‘’"


def _norm_scalar(v):
    """标量归一（熔断指纹用，纯函数）：空白坍缩为单空格、首尾引号剥除、
    数值/数字字符串规范化（5 = 5.0 = "5"，防表示法换皮逃熔断）。"""
    if isinstance(v, bool):
        return "1" if v else "0"
    if isinstance(v, (int, float)):
        return str(int(v)) if float(v).is_integer() else repr(float(v))
    s = " ".join(str(v).split()).strip(_BREAKER_QUOTES)
    try:
        f = float(s)
        return str(int(f)) if f.is_integer() else repr(f)
    except (TypeError, ValueError):
        return s


def _norm_deep(v):
    """递归归一（无目标参数工具的全参指纹用，纯函数）：dict 键序归一、list 保序、标量走 _norm_scalar。"""
    if isinstance(v, dict):
        return {str(k): _norm_deep(v[k]) for k in sorted(v, key=str)}
    if isinstance(v, (list, tuple)):
        return [_norm_deep(x) for x in v]
    return _norm_scalar(v)


def _breaker_fingerprint(name, args_str):
    """归一化熔断指纹（纯函数可测）= 工具名 + 目标归一化，全长 cap 240。
    - 有目标参数：只取目标参数（宁粗勿细——同目标的参数微调统统同指纹，换皮重试逃不掉）；
      命令类只取首词（"ls -la /tmp" 与 "ls /home" 同为「ls」）；翻页参数归一原值附加（保护续读）。
    - 无目标参数：全参深度归一（memory_save 不同内容不算重试；同内容重发仍熔）。
    - 非法 JSON / 非 object：原文空白坍缩（同一段坏参数重发同样会熔）。"""
    try:
        args = json.loads(args_str) if args_str else {}
    except Exception:
        return ("%s|!%s" % (name, " ".join(str(args_str or "").split())))[:240]
    if not isinstance(args, dict):
        return ("%s|!%s" % (name, _norm_scalar(args)))[:240]
    targets = []
    target_keys = _BREAKER_TARGET_KEYS + (_MCP_BREAKER_TARGET_KEYS
                                          if str(name).startswith("mcp__") else ())
    for k in sorted(args, key=str):
        lk = str(k).lower()
        if lk in _BREAKER_PAGE_KEYS:
            targets.append("#%s=%s" % (lk, _norm_scalar(args[k])))
        elif lk in target_keys or lk.endswith(_BREAKER_TARGET_SUFFIX):
            v = _norm_scalar(args[k])
            if lk == "command" or lk.endswith("_command"):
                v = v.split(" ", 1)[0]   # 命令首词（参数部分不参与，宁粗）
            targets.append("%s=%s" % (lk, v))
    if targets:
        return ("%s|%s" % (name, ";".join(targets)))[:240]
    return ("%s|~%s" % (name, json.dumps(_norm_deep(args), ensure_ascii=False, sort_keys=True)))[:240]


def _gate_breaker(name, args_str, sig, ok, recent_pairs):
    """结果感知熔断闸（拿到结果后调用；recent_pairs=循环侧持有的 （指纹,签名) 窗口）。
    返回 None=结果正常回填 / 熔断错误 dict（调用处把回填结果替换为该错误，recoverable=False 过 G7）。
    语义不变式：豁免工具不记窗不熔断；成功的写类调用记窗但永不熔断（副作用=真实推进）；
    被熔调用同样记窗（窗口未滑出前持续熔）；窗口超 _BREAKER_WINDOW 滑出最旧。"""
    fp = _breaker_fingerprint(name, args_str)
    if name in _BREAKER_EXEMPT:
        return None
    pair = (fp, sig)
    trip = not (ok and _is_write_tool(name)) and recent_pairs.count(pair) >= _BREAKER_TRIP - 1
    recent_pairs.append(pair)
    if len(recent_pairs) > _BREAKER_WINDOW:
        recent_pairs.pop(0)
    if trip:
        return {"ok": False, "error":
                "重复调用熔断：同一工具+同一目标已连续 2 次得到完全相同的结果（同错重试/轮询无进展），"
                "第 3 次的重复结果已被系统拦截不再回喂。停止重试，调 think 重新评估方案，"
                "换一种做法，或如实向用户说明障碍。"}
    return None


# ─── Gate 3 RiskGate：危险分级确认（系统级弹窗，非模型自律）───
# 执行前 popup.confirm 阻塞等用户；拒绝/超时/无悬浮窗权限一律不执行（错误回流给 LLM，禁止同参数重试）。
# 分级：low 免确认 / mid 任务内一次 / high 每次确认。
# low = 写沙箱 + 有 codecheck 静态校验/版本历史/TRY_RUN 兜底（create_script/update_script/
#       create_webapp/write_webapp_file/scaffold_webapp/patch_webapp_file），弹窗只会打断正常交付
# mid = 执行面/安装面/停止面，三态弹窗：允许一次=任务内同工具不再重复弹；
#       本次任务都允许=任务内全部 mid 免弹（连环弹窗疏导，high 不受影响）
# high = 外部副作用/删除类，每次确认（拒绝过一次则本任务内直接拒绝不再弹）
_DANGER_LEVEL = {
    "run_script": "mid", "run_workflow": "mid", "run_panel_card": "mid",
    "run_webapp_script": "mid",  # 与 run_script 同执行面（容器内 Python 试跑），不漏确认闸门
    "verify_webapp": "mid",  # 离屏渲染会真实触发页面取数脚本（与 run_webapp_script 同执行面）
    "ensure_imports": "mid", "install_package": "mid",
    "stop_execution": "mid",  # B1：停别人=执行面同级（任务内一次）；停自己由工具内部分流拒绝
    "create_skill": "mid",  # E2：技能会劫持触发词路由/挂定时，影响面超出沙箱——任务内一次确认
    "experiment_activate": "mid",  # Lab：running 实验臂值真分叉 runtime 行为——任务内一次确认
    "experiment_adopt": "mid",  # Lab：写持久参数覆盖——任务内一次确认（机主可见可回滚）
    "follow_up": "mid",  # S4：回访写入会与机主产生后续交互（几天后主动开口）——与沉淀技能同级，任务内一次确认
    "goal_create": "mid",  # S0：创建即每日自主烧 token 的执行面（目标引擎照计划推进）——任务内一次确认
    "goal_archive": "mid",  # S0：无 unarchive 反向出口，归档=停引擎——与创建同级
    "job_enqueue": "mid",  # B3：入队=持久自动化面（延迟执行/退避重试/任务链会自主烧资源）——与 goal_create 同级
    "call_device": "high", "emit_event": "high",
    "download_file": "mid",  # S0：只读对端+写本机 downloads（可逆），自 high 降——与执行面同级
    "memory_forget": "high", "screen_act": "high", "vdb_forget": "high",
    "toggle_trigger": "high", "create_trigger": "high", "create_agent_trigger": "high",
    "watch_create": "high",  # Watch=持久自主观察面（长期烧资源+自主动作）——与 create_trigger 同级
    "watch_toggle": "high",  # 启停持久自动化面——与 toggle_trigger 同级
    "ws_run": "mid",  # 与 run_script 同执行面（工作区试跑）
    "ws_delete": "high", "ws_restore": "high",  # 删除/回滚覆盖现场（虽有快照兜底，仍每次确认）
    "termux_run": "high",  # Termux 环境能碰共享存储，权限面比工作区沙箱大——每次确认
    "shizuku_run": "high",  # uid 2000 系统面（settings/appops/pm 都能碰），与 termux_run 同级——每次确认
    # 常驻服务管家：只读面（svc_list/svc_status/svc_tail_log）不入表 = low 免确认
    "svc_create": "mid",  # 定义落盘工作区（autostart 会随 worker 拉起执行）——与安装面同级
    "svc_deploy": "mid",  # 一站式部署=定义落盘+执行面复合——与 svc_create 同级（任务内一次）
    "svc_start": "mid", "svc_restart": "mid",  # 常驻进程执行面——与 run_script 同级（任务内一次）
    "svc_stop": "mid",  # 停止驻留进程（不再自动重拉），与执行面同级
    "svc_remove": "high",  # 删除类（定义文件消失）——与 ws_delete/memory_forget 同级，每次确认
    "notify_reply": "high", "notify_action": "high",  # 对外副作用（替用户发消息/点对方 App 按钮）
    "notify_dismiss": "mid",  # 清通知仅本机状态，与执行面同级
    "mcp_register": "mid",  # 写 MCP 注册表=持久配置面——任务内一次确认
    "mcp_install": "high",  # 装包进 Ubuntu 环境=执行面+持久托管面——每次确认
    "mcp_remove": "high",  # 移除服务/卸载托管面（配置消失）——每次确认
    # notify_list 只读不入表 = low 免确认
    # ws_write/ws_edit 不入表 = low：写沙箱 + codecheck 校验 + 快照可回滚（同 create_script 一族）
}

# 任务内授权缓存（线程本地）：granted=已允许的 mid 工具；denied=用户明确拒绝过的工具
_TASK_CONFIRM_TLS = threading.local()

# 确认弹窗参数展示：≤200 字符单行摘要（旧形态不变）；>200 走全文通道——弹窗内容区可滚动看全文
# （PopupApi 确认弹窗 ScrollView），超此上限保护性截尾并标注（悬浮窗/桥传输保护）
_CONFIRM_ARGS_CHARS = 4000


def _task_auth(tool, granted=None):
    """granted=None 查询（True=已允许/False=已拒绝/None=未记录）；否则记录。"""
    cache = getattr(_TASK_CONFIRM_TLS, "auth", None)
    if cache is None:
        cache = {}
        _TASK_CONFIRM_TLS.auth = cache
    if granted is None:
        return cache.get(tool)
    cache[tool] = granted


def _task_mid_all(granted=None):
    """任务级「mid 类都允许」标记（弹窗第三态「本次任务都允许」写入）：
    granted=None 查询（bool）；True 写入。high 级不看此标记（仍每次弹）。"""
    if granted is None:
        return bool(getattr(_TASK_CONFIRM_TLS, "mid_all", False))
    _TASK_CONFIRM_TLS.mid_all = bool(granted)

def _headless():
    """无头任务判定（run() 由无交互入口发起：定时/事件/反思/目标/MCP run_task/通知摘要——
    extras trigger 非 "voice"；聊天页/语音助手 = "voice" 交互通道，silent=true 只是不 TTS）。
    无头任务的确认弹窗没人看，120s 死等到超时是纯烧时间——需确认工具直接短路报明确错误。"""
    try:
        return bool((getattr(_RUN_CFG_TLS, "kwargs", None) or {}).get("headless"))
    except Exception:
        return False


def _auto_allow(name, level):
    """无头预授权判定（纯读取）：发起方经 extras auto_allow 显式委托——
    "mid" = 放行全部 mid 级（high 永远不含，含外部 MCP 写工具——它们按 mid 分级）；
    或逗号分隔工具名清单（任意级别逐一放行，如 "ws_delete,run_script"）。
    这是发起链路（如「教一遍就会」的 RecordGeneralizer）代表用户对该次无人值守任务的
    预先授权——extras 由发起方构造，agent/技能自身无法写入该键，不能用它自我抬权。"""
    try:
        spec = str((getattr(_RUN_CFG_TLS, "kwargs", None) or {}).get("auto_allow") or "").strip()
    except Exception:
        return False
    if not spec:
        return False
    if spec == "mid":
        return level == "mid"
    return name in {t.strip() for t in spec.split(",") if t.strip()}


def _confirm_dangerous(name, args_str, ext=None, allowed=None):
    """危险分级确认。返回 None=放行；否则错误 dict（不执行）。
    - skill 白名单（allowed 命中）= 用户建技能时的预先授权，直接放行（调用方在白名单拦截之后才进这里）
    - 外部 MCP 工具：readOnlyHint 免确认；其余按 mid 三态（「本次任务都允许」可免连环弹——
      MCP 一律 high 每次弹 120s 窗的连环弹已收口）
    - 无头场景（_headless：定时/反思/目标/MCP run_task 等 trigger≠voice 的 silent 任务）：
      需确认的工具不等 120s 弹窗，直接返回明确错误（recoverable=False）
    - low 免确认；mid 任务内首次确认后缓存（三态弹窗：允许一次=本工具免弹 /
      本次任务都允许=全部 mid 免弹 / 拒绝）；high 每次确认（用户拒绝过一次则本任务内直接拒绝不再弹）
    - 确认通道 = 悬浮窗弹窗（需 SYSTEM_ALERT_WINDOW 权限），不可用时 fail-closed 并给明确错误；
      参数 >200 字符时走全文通道（弹窗内可滑动看全文，截 _CONFIRM_ARGS_CHARS 保护），三态协议不变
    - 评审 #15 分流：弹窗超时未响应（None）≠ 用户主动拒绝（False）——超时不写 denied 缓存
      （下次同工具调用会重新弹窗），错误文案单独标注「确认超时」；拒绝才写 denied（任务内不再弹）"""
    if name.startswith("mcp__"):
        tgt = (ext or {}).get(name)
        if tgt is not None and len(tgt) > 2 and tgt[2]:
            return None  # 只读外部工具免确认
        level = "mid"
    else:
        level = _DANGER_LEVEL.get(name)
        if level is None:
            return None  # low / 非危险工具
    if allowed is not None and name in allowed:
        return None  # skill 白名单 = 预授权
    if _headless():
        if _auto_allow(name, level):
            return None  # 无头预授权：发起方代表用户显式委托（如录制泛化授权 mid 执行面）
        return {"ok": False, "error": "无头场景无法弹确认窗（%s 需用户确认），操作未执行；"
                                      "请在聊天中让用户确认后使用" % _TOOL_LABELS.get(name, name)}
    if _task_auth(name) is False:
        return {"ok": False, "error": "用户此前已拒绝「%s」，本任务内不再重复请求；如确需执行请重新发起任务并在弹窗中选择允许" % _TOOL_LABELS.get(name, name)}
    if level == "mid" and (_task_auth(name) is True or _task_mid_all()):
        return None  # 任务内已授权过同类执行（本工具缓存 或 「本次任务都允许」全量放行）
    label = _TOOL_LABELS.get(name, name)
    raw_args = args_str or ""
    if len(raw_args) <= 200:
        args_view = raw_args.replace("\n", " ")   # 短参数：单行摘要（旧形态不变）
    else:
        # 长参数全文通道：弹窗内容区可滚动看全文（Kotlin 侧 ScrollView 封顶高度）；
        # 超 _CONFIRM_ARGS_CHARS 保护性截尾并标注，不截成 200 让用户盲批
        args_view = raw_args[:_CONFIRM_ARGS_CHARS]
        if len(raw_args) > _CONFIRM_ARGS_CHARS:
            args_view += "…（参数共 %d 字符，已截尾）" % len(raw_args)
    try:
        from pyext import popup
        if level == "mid":
            # mid 三态弹窗：允许一次（本工具免弹）/ 本次任务都允许（全部 mid 免弹）/ 拒绝
            r = popup.confirm_allow_all("AI 助手请求操作（执行风险）",
                                        "%s\n%s" % (label, args_view),
                                        timeout=120, ok="允许一次",
                                        ok_all="本次任务都允许", cancel="拒绝")
        else:
            r = popup.confirm("AI 助手请求操作（%s风险）" % "高",
                              "%s\n%s" % (label, args_view),
                              timeout=120, ok="允许", cancel="拒绝")
    except Exception as e:
        return {"ok": False, "error": "确认通道不可用（%s），操作未执行；可在设置授予悬浮窗权限后重试" % e}
    if r is True or r == "ok":
        if level == "mid":
            _task_auth(name, True)
        return None
    if r == "ok_all":
        # 「本次任务都允许」：任务级全量放行（所有 mid 工具本任务免弹；high 不受影响仍每次弹）
        _task_mid_all(True)
        _task_auth(name, True)
        return None
    if r is False or r == "cancel":
        _task_auth(name, False)  # 明确拒绝：本任务内不再重复弹（per 工具名，换参硬拒是特性）
        return {"ok": False, "error": "用户拒绝了本次操作（%s）" % label}
    # None = 120s 超时未响应（或弹窗未弹出：无悬浮窗权限）——用户多半根本没看见，不算拒绝：
    # 不写 denied 缓存（下次同工具调用会重新弹窗）；文案带「确认超时」（_UNRECOVERABLE_PATTERNS 在册，
    # 禁止立即同参数重试狂弹窗，先告知用户）
    return {"ok": False, "error": "确认超时未响应（%s）：用户可能没看到弹窗，操作未执行；"
                                  "这不算拒绝——告知用户后可再试，若弹窗根本没弹出请检查悬浮窗权限" % label}


# ─── Gate 4 Journal：行动留痕（主动智能 A3）——自主动作统一记 dspace「actions」空间 ───
# 机主随时可问「你替我做了什么」——agent 的写类动作全在这本账上，附来源与参数摘要。
_JOURNAL_TOOLS = {
    "create_script", "update_script", "patch_script", "rollback_script", "create_trigger", "toggle_trigger",
    "create_agent_trigger",  # 持久自动化面（实时 agent 触发器），与 create_trigger 同族必留痕
    "watch_create", "watch_toggle",  # Watch=持久自主观察面（high），与触发器同族必留痕（Step2 补齐历史缺口）
    "job_enqueue", "job_cancel",  # B3：任务队列入队/取消=持久自动化面（延迟/重试/任务链），与 create_trigger 同族必留痕
    "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
    "set_panel_state", "run_panel_card", "create_skill", "stop_execution",
    "experiment_adopt",  # Lab：持久参数覆盖=写类必留痕（采纳依据实验 id 可回溯）
    "follow_up",  # S4：回访写入（承诺/悬而未决），机主问「替我记了什么」可追
    "memory_save", "vdb_save", "install_package", "ensure_imports",
    "memory_forget", "vdb_forget",  # 两个 high 删除面，留痕可追「替我删了什么」
    "goal_create", "goal_update", "goal_archive",
    "ws_write", "ws_edit", "ws_delete", "ws_restore",
    "termux_run", "shizuku_run",
    "svc_create", "svc_deploy", "svc_remove", "svc_start", "svc_stop", "svc_restart",
    "call_device", "emit_event", "download_file",  # 远程三面（high/mid 皆在账上）
    "notify",  # 外发收不回，至少留痕可查
    "notify_reply", "notify_action", "notify_dismiss",
    "mcp_register", "mcp_install", "mcp_remove",  # MCP 配置面增删装（可追「替我装/删了什么服务」）
}


# mcp__ 外部工具名是动态前缀、不在固定集合：只读启发——工具段分词后以 list/get/read/search/query
# 开头的视为只读不留痕（token 前缀匹配，防 "forget"/"target" 误中子串 "get"）；其余写类留痕，
# source 标注 MCP 服务名。
_MCP_READONLY_WORDS = ("list", "get", "read", "search", "query")


def _mcp_journal(name):
    """mcp__ 工具留痕判定（纯函数）。名字形态 mcp__{服务}__{工具}（mcpc.agent_tools 拼装）。
    返回 (是否留痕, 服务名)；形态不符返回 (False, "")。"""
    parts = name.split("__", 2)
    if len(parts) < 3 or not parts[2]:
        return False, ""
    server, tool = parts[1], parts[2]
    tokens = [t for t in _re.split(r"[^a-z0-9]+", tool.lower()) if t]
    readonly = any(t.startswith(w) for t in tokens for w in _MCP_READONLY_WORDS)
    return (not readonly), server


# 撤销定位白名单（缺口① Step2 行动审计）：tool → (kind, id 取值路径)。
# 路径首段 "result"/"args" 选来源 dict，其余键逐级下钻；取不到/空 → 该笔仅留痕不可撤销。
# kind 集合与 Kotlin data/ActionAudit.UNDOABLE_KINDS 对齐（tools/tests/test_agent_journal_ref.py 钉死）。
# 注意：job_cancel/goal_archive 本身即"停用优先"终态，再撤一次是无效 no-op → 不在 spec（仅留痕）；
# toggle 停用向、goal_update 显式归档同理由 _journal_ref 内守卫拦下。
_JOURNAL_REF_SPECS = {
    "create_trigger": ("trigger", ("result", "id")),
    "create_agent_trigger": ("trigger", ("result", "id")),
    "toggle_trigger": ("trigger", ("args", "id")),
    "watch_create": ("watch", ("result", "id")),
    "watch_toggle": ("watch", ("args", "id")),
    "create_skill": ("skill", ("result", "id")),
    "job_enqueue": ("job", ("result", "id")),
    "goal_create": ("goal", ("result", "goal", "id")),
    "goal_update": ("goal", ("args", "id")),
    "follow_up": ("followup", ("args", "text")),
    "create_script": ("script", ("result", "id")),
    "update_script": ("script", ("args", "id")),
    "patch_script": ("script", ("args", "id")),
    "rollback_script": ("script", ("args", "id")),
    "ws_write": ("ws_file", ("args", "path")),
    "ws_edit": ("ws_file", ("args", "path")),
    "ws_delete": ("ws_file", ("args", "path")),
    "ws_restore": ("ws_file", ("args", "path")),
    "memory_save": ("memory", ("result", "id")),
}


def _journal_ref(name, args, result):
    """写类动作的撤销定位 ref（纯函数）：{kind, id[, snap]}；不在白名单/取不到 id → None。
    id 一律 str 化（Kotlin 侧按 kind 解析数字 id 或原串）；ws_file 附改前快照 ts（result.snapshot，
    撤销=精确恢复到该快照）。无干净逆操作的动作仅留痕不留 ref：memory_save 同内容合并更新
    （updated=True，删它会灭掉动作前就存在的旧记忆）；toggle 停用向（再停用是 no-op，
    反向重新启用超出停用优先力度）；goal_update 显式归档（同 goal_archive）。"""
    spec = _JOURNAL_REF_SPECS.get(name)
    if not spec:
        return None
    kind, path = spec
    a = args if isinstance(args, dict) else {}
    if name in ("toggle_trigger", "watch_toggle") and not a.get("enabled", True):
        return None
    if name == "goal_update" and str(a.get("status") or "") == "archived":
        return None
    if kind == "memory" and isinstance(result, dict) and result.get("updated") is True:
        return None
    src = result if path[0] == "result" else args
    cur = src if isinstance(src, dict) else {}
    for k in path[1:]:
        cur = cur.get(k) if isinstance(cur, dict) else None
    if cur is None or not str(cur).strip():
        return None
    ref = {"kind": kind, "id": str(cur).strip()}
    if kind == "ws_file" and isinstance(result, dict) and result.get("snapshot"):
        ref["snap"] = str(result["snapshot"])
    return ref


def _journal_action(name, args, result):
    """写类工具成功后留痕（尽力而为，绝不阻塞工具主路径）。
    固定集合见 _JOURNAL_TOOLS；mcp__ 外部工具走只读启发（_mcp_journal），source 追加标注服务名。
    来源经 extras 的 skill_name 识别（每日反思/MCP 任务/技能名；缺省=聊天页手动任务）。
    每条带 aid（撤销对账键）+ ref（撤销定位，白名单工具才有）——行动审计页据此逐笔复核/撤销。"""
    mcp_server = ""
    if name in _JOURNAL_TOOLS:
        pass
    elif name.startswith("mcp__"):
        hit, mcp_server = _mcp_journal(name)
        if not hit:
            return
    else:
        return
    if not isinstance(result, dict) or result.get("ok") is False:
        return
    try:
        src = ""
        try:
            src = (getattr(_RUN_CFG_TLS, "kwargs", None) or {}).get("source") or ""
        except Exception:
            src = ""
        if not src:
            try:
                from pyassist import intent_extra
                src = (intent_extra() or {}).get("skill_name") or ""
            except Exception:
                src = ""
        src = src or "聊天任务"
        if mcp_server:
            src = "%s·MCP:%s" % (src, mcp_server)   # 外部写：标注 MCP 服务名（可追「哪个服务改的」）
        brief = " ".join(str(v) for v in list((args or {}).values())[:2])[:80]
        import uuid
        from pyext import dspace
        rec = {
            "tool": name, "label": _TOOL_LABELS.get(name, name),
            "brief": brief, "source": src,
            "aid": uuid.uuid4().hex[:12],
        }
        ref = _journal_ref(name, args, result)
        if ref:
            rec["ref"] = ref
        dspace.append("actions", rec)
    except Exception:
        pass


# ─── Gate 5 ResultShaper：结果塑形统一出口 ───

_TOOL_RESULT_CHARS = 8000   # 单条 tool 结果回填上限（字符）：读类工具靠分页信号续读，
                            # 总预算超支由 G4 压缩兜底（压缩阈值不动，单条放宽不冲爆全局）
_READ_PAGE_TOOLS = {"ws_read", "get_script", "read_webapp_file", "read_session", "svc_tail_log"}


def _gate_shape_result(result, name):
    """结果 dict → 回填文本统一塑形（纯函数；_finish_call 回填出口调用）。
    超 _TOOL_RESULT_CHARS 截断：读类工具给分页续读指引（别让模型当已读全文），
    执行/清单类只标截断事实（尾部信息一般最要紧）。"""
    result_text = json.dumps(result, ensure_ascii=False)
    if len(result_text) > _TOOL_RESULT_CHARS:
        if name in _READ_PAGE_TOOLS:
            # 读类：内容没读完——引导分页续读，别让模型当已读全文
            result_text = result_text[:_TOOL_RESULT_CHARS] + (
                "…（结果过长已截断：还有剩余——ws_read 用 offset 参数按页续读；"
                "read_webapp_file 调 max_chars；get_script 大脚本别求全量，用 patch_script 锚点改造）")
        else:
            # 执行/清单类：尾部信息一般最要紧，标记截断事实即可
            result_text = result_text[:_TOOL_RESULT_CHARS] + "…（结果过长，输出已截断）"
    return result_text


# mcp__ 超限结果落盘目录（工作区相对；诊断：结果双重序列化 + 大结果截断丢信息）
_MCP_DUMP_DIR = "shared/mcp"


def _shape_mcp_result(result, name):
    """mcp__ 结果回填塑形（mcp 透传通道出口，Gate 5 前置）：
    ① 去二次转义：content[0].text（=result["text"]）是合法 JSON 对象/数组时解析后按对象回填
       （data 键，删除 text——否则 Gate 5 再 json.dumps 一次成双重转义，模型读不懂）；
    ② 超 _TOOL_RESULT_CHARS：全文落盘 <工作区>/shared/mcp/<服务>-<工具>-<时间戳>.json
       （走 workspace.write_file 沙箱通道，照 _write_delegate_report 套路），回填
       摘要+文件路径+ws_read 指引——键序路径前置（dict 序=json 序，Gate 5 再截也保得住路径）；
    ③ 落盘失败回落原结果（Gate 5 截断兜底，不丢错误）。"""
    if not isinstance(result, dict):
        return result
    parsed = None
    text = result.get("text")
    if isinstance(text, str) and text.strip()[:1] in ("{", "["):
        try:
            p = json.loads(text)
            if isinstance(p, (dict, list)):
                parsed = p
        except Exception:
            parsed = None
    if parsed is not None:
        result = dict(result)
        result.pop("text", None)
        result["data"] = parsed
    try:
        if len(json.dumps(result, ensure_ascii=False)) <= _TOOL_RESULT_CHARS:
            return result
        full_text = json.dumps(result, ensure_ascii=False, indent=1)
    except Exception:
        return result
    parts = name.split("__", 2)
    tag = "-".join(_re.sub(r"[^A-Za-z0-9_-]+", "_", p).strip("_") or "mcp" for p in parts[1:]) \
        if len(parts) >= 3 else "mcp"
    rel = None
    try:
        import uuid
        from pyext import workspace
        want = "%s/%s-%s-%s.json" % (_MCP_DUMP_DIR, tag,
                                     time.strftime("%Y%m%d-%H%M%S"), uuid.uuid4().hex[:4])
        w = workspace.write_file(want, full_text)
        if isinstance(w, dict) and w.get("ok"):
            rel = w.get("path") or want
    except Exception as e:
        print("[agent] mcp 结果落盘失败（忽略）: %s" % e)
    if not rel:
        return result
    out = {"ok": bool(result.get("ok"))}
    if result.get("error"):
        out["error"] = str(result["error"])[:300]
    if isinstance(result.get("recoverable"), bool):
        out["recoverable"] = result["recoverable"]  # 死服务掐链的显式分级必须穿透落盘塑形
    out["message"] = "外部工具结果共 %d 字符，已全文落盘工作区" % len(full_text)
    out["full_result"] = rel
    out["note"] = ("结果过长已落盘：全文用 ws_read(path=\"%s\") 按页读取（大文件带 offset 分页）；"
                   "preview 只是开头，别当全量" % rel)
    out["preview"] = full_text[:2000]
    return out


# ─── G7 工具错误可恢复性统一契约（规则表实现，不改各工具实现） ───
# True=模型可自愈：参数错/目标不存在/网络类暂时故障——换参数重试、先 list 核对、稍后再试；
# False=重试无意义：用户拒绝/熔断/技能白名单拦截——必须换做法或如实告知用户后停下。
_UNRECOVERABLE_PATTERNS = (
    "用户拒绝", "用户此前已拒绝", "确认超时", "确认通道不可用",
    "重复调用熔断", "当前技能不允许",
    "无头场景无法弹确认窗",  # 无头短路：本任务内重试必败，只能回聊天通道确认后使用
    "该服务当前不可用",      # MCP 死服务掐链（_mcp_dead_gate）：停止重试，告知用户
)
_RECOVERABLE_PATTERNS = (
    # 参数与格式类
    "参数", "必填", "非法", "不是合法 JSON", "为空", "校验未通过", "缺",
    # 目标不存在类
    "不存在", "未配对", "找不到", "未找到", "未知工具",
    # 网络/对端暂时性故障
    "超时", "连不上", "连接", "网络", "离线", "不可达", "HTTP 5", "HTTP 429",
)


def _with_recoverable(result):
    """G7 统一出口：ok=False 的错误结果补 recoverable 字段（bool）；成功结果不附加。
    调用方已显式分级（recoverable 已是 bool，如 MCP 死服务掐链 _mcp_dead_gate）时尊重不覆盖。"""
    if not isinstance(result, dict) or result.get("ok") is not False:
        return result
    if isinstance(result.get("recoverable"), bool):
        return result
    err = str(result.get("error") or "")
    if any(p in err for p in _UNRECOVERABLE_PATTERNS):
        result["recoverable"] = False
    elif any(p in err for p in _RECOVERABLE_PATTERNS):
        result["recoverable"] = True
    else:
        result["recoverable"] = True  # 未知错误缺省按可自愈（鼓励分析后换路重试一次，而非直接放弃）
    return result


# ─── MCP 死服务掐重试链（诊断：死服务 recoverable=true + 换参逃熔断 → 死循环到 30 分钟强杀） ───
# mcpc.call 错误结果带 {server, tool, phase} 结构化字段，基础设施级故障（连续超时/5xx/连接拒绝）
# 另标 infra=True。任务内同服务连续 infra 故障第 _MCP_INFRA_TRIP 次判死：recoverable=False +
# 文案「该服务当前不可用，停止重试，告知用户」（G7 契约见 _UNRECOVERABLE_PATTERNS）。
# 成功/业务错误（服务活着，只是这次调用的问题）清零重计。
_MCP_INFRA_TLS = threading.local()   # 任务内同服务连续 infra 故障计数（run() 启动清零，不跨任务）
_MCP_INFRA_TRIP = 2                  # 第 2 次连续 infra 故障判死（首次仍按可自愈让模型换参试一次）


def _mcp_dead_gate(result, name):
    """mcp__ 错误结果分级（原地补字段后返回）：infra 标记的连续故障达 _MCP_INFRA_TRIP →
    recoverable=False + 掐链文案；其余（成功/业务错）清该服务计数。
    计数键取工具名的服务段（mcp__<服务>__<工具>——成功结果没有 server 字段，
    拿 result["server"] 当键会让成功清零打错键）。"""
    if not isinstance(result, dict):
        return result
    streaks = getattr(_MCP_INFRA_TLS, "streaks", None)
    if streaks is None:
        streaks = {}
        _MCP_INFRA_TLS.streaks = streaks
    parts = str(name).split("__", 2)
    key = parts[1] if len(parts) >= 3 and parts[1] else str(result.get("server") or name)
    if result.get("ok") is not False or not result.get("infra"):
        streaks.pop(key, None)
        return result
    n = streaks.get(key, 0) + 1
    streaks[key] = n
    if n >= _MCP_INFRA_TRIP:
        result["recoverable"] = False
        result["error"] = "%s（该服务当前不可用，停止重试，告知用户）" % (result.get("error") or "")
        print("[agent] MCP 服务「%s」连续 %d 次 infra 故障，掐重试链（recoverable=False）" % (key, n))
    return result


def _exec_tool(name, args_str, allowed=None, ext=None):
    """执行一个工具调用，返回结果 dict（永不抛异常——工具失败也是信息）。
    allowed 非空时=skill 工具白名单：不在其中拒绝执行；在其中的视为预授权（不再弹确认）。
    ext 非空时=外部 MCP 工具 dispatch（mcpc.agent_tools 产物），命中即透传到外部服务。
    出口统一经 _with_recoverable 补 recoverable 字段（G7 错误契约）。"""
    return _with_recoverable(_exec_tool_impl(name, args_str, allowed, ext))


def _exec_tool_impl(name, args_str, allowed=None, ext=None):
    """_exec_tool 的执行体——网关薄编排：预闸（技能白名单/子代理弹窗 fail-closed）→
    Gate 1 参数形态 → Gate 3 危险确认 → 执行（MCP 透传/内置分发）→ Gate 4 成功留痕。
    Gate 2 结果感知熔断在主循环回填侧（_finish_call，拿到结果后记窗判定），
    Gate 5 塑形在回填出口（_finish_call），recoverable 标注在包装层统一补。"""
    if allowed is not None and name not in allowed:
        return {"ok": False, "error": "当前技能不允许使用工具「%s」" % name}
    # 子代理线程 fail-closed：需用户确认的工具（_DANGER_LEVEL 在册/外部 MCP 非只读）一律拒绝。
    # 白名单预授权路径（allowed 非空会跳过 _confirm_dangerous）也拦——悬浮确认窗是单例卡片，
    # 并发子代理弹窗会互相顶掉、归因不可靠；需确认的动作带回主对话由主代理弹窗执行。
    if getattr(_DELEGATE_TLS, "active", False) and (name.startswith("mcp__") or name in _DANGER_LEVEL):
        return {"ok": False,
                "error": "确认通道不可用（子代理线程内不支持弹系统确认窗）：「%s」需用户确认、未执行；"
                         "请把它作为建议写进结论带回，由主代理直接调用（主对话可正常弹确认）"
                         % _TOOL_LABELS.get(name, name)}
    # Gate 1 SchemaGate：非 object 的合法 JSON 明确拒绝（不再静默改 {}）；内置/MCP 通道同构
    args, denied = _gate_parse_args(args_str)
    if denied is not None:
        return denied
    # Gate 3 RiskGate：危险分级确认（三态协议；长参数弹窗可滚动看全文）
    if allowed is None:
        denied = _confirm_dangerous(name, args_str, ext)
        if denied is not None:
            return denied
    if ext and name in ext:
        try:
            result = mcpc.agent_call(ext, name, args)
        except Exception as e:
            return {"ok": False, "error": "外部工具 %s: %s" % (name, e)}
        _journal_action(name, args, result)   # Gate 4：mcp__ 外部写按只读启发留痕
        # 死服务掐重试链（连续 infra 故障 → recoverable=False）→ 结果塑形（去二次转义/超限落盘）
        return _shape_mcp_result(_mcp_dead_gate(result, name), name)
    fn = _DISPATCH.get(name)
    if fn is None:
        return {"ok": False, "error": "未知工具 %s" % name}
    try:
        result = fn(args)
        _journal_action(name, args, result)   # Gate 4：固定写类集合留痕
        return result
    except Exception as e:
        return {"ok": False, "error": "%s: %s" % (name, e)}


# ─── Skill（任务模板；用户技能 bridge 拉取 + 内置技能常量，prompt 注入 + 触发词匹配 + 工具白名单） ───

# 内置技能表（P2 分层）：结构同用户技能 dict，随 _load_skills() 追加在用户技能之后
# （_match_skill 先命中先赢 → 用户技能优先，同名触发词可覆盖内置）。
# builtin=True 标记：命中后只注入指令模板，绝不施加工具白名单（run() 注入分支跳过白名单）。
_BUILTIN_SKILLS = [
    {
        "name": "记忆检索",
        "description": "涉及历史/偏好/经验类问题时，先检索记忆再动手",
        "triggerPhrase": "上次|之前|还记得|习惯|偏好|经验|踩过|怎么又|照旧",
        "promptTemplate": "用户在问与历史/偏好/经验相关的问题。严格按以下顺序执行：\n"
            "1. 先调 memory_search 检索你的私有记忆（agent 空间：经验/知识/偏好）；\n"
            "2. 涉及共享知识（政策/考点/错题/某应用沉淀的数据）时，用 vdb_list_spaces 查全部空间，再 vdb_search 查对应空间；\n"
            "3. 检索结果不足时，向用户澄清关键信息后再动手，别凭印象编造。",
        "allowedTools": [],
        "builtin": True,
    },
    {
        "name": "WebApp 创作",
        "description": "做个应用/网页应用/小组件/面板页面：WebApp 2.0 约定式多文件架构（scaffold 骨架 → 逐页填充 → 补丁改 bug → 逐页验收）",
        "triggerPhrase": "re:(做|来|搭|写|搞).{0,8}(个|款)?(应用|页面|工具|网页)|re:(网页|web|Web)app|小组件|面板页面|做个应用|做个页面",
        # 模板 = WebApp 2.0 架构教学：组件目录与 ui/*.js 导出保持同步（tools/tests/test_webapp_uikit.py 漂移守卫）
        "promptTemplate": """用户要「做个应用/网页应用/小组件页面」时，走 WebApp 2.0 约定式多文件架构（零构建）：
【流程】1) scaffold_webapp(name, pages=[...]) 一次搭好骨架（薄入口 index.js + src/app.js 路由表 + src/pages/<页名>.js 桩件 + src/store.js + src/api.js + py/ 目录；manifest 可写 "theme":{"preset":"glass-dark|glass-light|plain|warm","mode":"auto|light|dark","hue":222}——仪表盘/智能家居选 glass-dark，效率/列表工具选 plain，日记/手账选 warm，hue 0-359 换品牌色，默认 222 蓝紫）；2) write_webapp_file 逐页填充 src/pages/*.js（一页一文件，单文件 ≤300 行）；3) 改 bug 用 patch_webapp_file（old/new 精确替换，old 必须唯一出现），整页重写才用 write_webapp_file；4) verify_webapp 带 route 参数逐页验收（最多 3 轮重修）；旧单文件容器兼容照旧（create_webapp 仍可用，但新应用一律 scaffold）。
【页面写法】每页开头两行固定：import { html, usePyState, useState, useEffect } from 'appkit'（按需挑；hooks 由 appkit 转发 preact/hooks，从 appkit 导入即可，漏导入渲染必白屏）与 import { AppShell, GlassCard, Btn } from 'ui'（按需要挑）；export default function 页名()，写 html`...` 模板（不是 JSX）；页面骨架一律 <${AppShell} title="页名">…<//>（sticky 玻璃顶栏+安全区；带底部导航传 tabbar=${true}，右下主操作球传 onFab=${fn}）；禁止自己 render 挂载（createApp 内部做）；全局状态集中 src/store.js（createStore），页面先 import { store } from './store.js' 再 store.use(key) 订阅；容器状态双向绑定 usePyState(key, initial)（脚本 panel.set 实时上屏）；后端调用一律收口 src/api.js 的 facade：api.py('py/x.py', {...}) / api.logic('logic/x.js') / api.lib('脚本名')——脚本输出末行 print 一个 {"result": 数据} 即结构化返回；页面禁止直接 PyAssist.runScript；PyAssist.toast/notify/vdb 等桥方法可直接用，页内轻提示统一 showToast('文字','ok|err')，危险操作统一 if (await uiConfirm({title, message, danger})) {…}。
【设计规则（硬性，verify_webapp 会 lint）】① 界面只用 ui 组件拼装，禁止裸 <button>/<input>/<select>/<textarea>/<a>（库组件自带触控目标/焦点/主题适配）；② 禁止 style="…" 内联：间距排布用 Stack/Row/Grid/Bento，个别布局微调每页最多 2 处且只许布局属性（margin/padding/width/flex），颜色/字号/圆角一律禁止内联；③ 颜色只用语义 token：var(--lg-text-1)、var(--lg-text-2)、var(--lg-text-3)、var(--lg-primary)、var(--lg-danger)、var(--lg-ok)、var(--lg-surface-2)、var(--lg-surface-3)、var(--lg-outline)（主题自动换肤，禁止 #十六进制 与 rgb() 写死）；④ 图标一律 <${Icon} name="键名" size=${20}/>，键名表：home/search/settings/user/plus/minus/close/check/chevron-left/chevron-right/chevron-down/chevron-up/arrow-left/arrow-right/arrow-up/arrow-down/more/menu/link/refresh/back/filter/share/edit/trash/copy/download/upload/eye/send/star/heart/bookmark/bell/info/alert/lock/calendar/clock/map-pin/image/camera/mic/play/pause/list/grid/layers/tag/folder/file/book/mail/message/phone/wifi/battery/zap/sun/moon/cloud/droplet/thermometer/activity/bar-chart/trending-up/trending-down/dollar/cart/package（emoji 可传但键名优先）；⑤ 加载/空态/错误态必须做（Loading/EmptyState/ErrorCard），别只写正常路径。
【组件库目录】（import { ... } from 'ui'；完整 props 见 /shell/ui/*.js 头注释）
骨架布局：AppShell(title?, left?, right?, tabbar?, onFab?) v2 页面骨架（新页面一律用它）｜Page(title?, right?) v1 骨架（存量兼容，新页面别用）｜Stack(gap?) 竖排｜Row(gap?, align?, justify?) 横排｜Grid(cols?, gap?) 等宽栅格｜Bento(gap?)+BentoItem(span?, rowSpan?) bento 仪表盘网格｜GlassCard 玻璃卡｜PageCard(title, sub?, right?) 带头卡｜SectionTitle(right?) 分区小标题｜Collapse(title, open?, onChange?) 折叠面板
导航：TopBar(title, left?, right?) 页内标题行｜Segmented(options, value, onChange) 分段切换｜BottomNav(items:[{path, icon, label, badge?}]) v2 底栏（配 tabbar=${true}）｜TabBar(items) v1 底栏（存量兼容）
表单：Field(label, hint?) 包裹｜Input(value, onInput)｜TextArea(value, onInput, rows?)｜Select(options, value, onChange)｜Picker(options, value, onChange, title?) 底部弹出选择（表单选择首选）｜Switch(checked, onChange)｜Checkbox(checked, onChange, label?)｜RadioGroup(options, value, onChange)｜SearchBar(value, onInput)｜Slider(value, min?, max?, step?, onInput)｜Stepper(value, onChange, min?, max?, step?)
数据：ListItem(icon?, title, sub?, right?, chevron?, onClick?) 列表行｜KVRow(k, v) 键值行｜StatTile(value, label, trend?, unit?, icon?) 大数字瓦片｜Progress(value, max?, color?) 进度条｜Spark(data:number[], width?, height?) 迷你走势图｜Avatar(text, size?) 头像｜Tag 中性标签｜Badge(variant:ok/danger, dot?) 状态徽章｜Chip(active?, onClick) 筛选片｜Timeline(items:[{time?, title, sub?}]) 时间线｜InfiniteList(onLoadMore, hasMore?, loading?) 无限列表｜EmptyState(icon?, text, action?) 空态
反馈：showToast(text, variant?) 轻提示｜uiConfirm({title, message, okText?, danger?}) 确认框（Promise<boolean>）｜Dialog(open, title?, onClose?, actions?) 居中弹窗｜ActionSheet(open, title?, actions?, onClose?) 底部动作面板｜Sheet(open, title?, onClose?) 底部弹出层容器｜PullRefresh(onRefresh) 下拉刷新｜SwipeCell(actions:[{label, danger?, onClick}]) 左滑操作｜Loading(lines?) 骨架屏｜ErrorCard(error, onRetry?) 错误卡｜ErrorBoundary 局部错误边界（createApp 已包页面级）
图标：Icon(name, size?)（键名表见设计规则④；存量类 lg-page/lg-card/lg-btn/lg-input/lg-nav 等仍有效，老页面可用）
【页面范式（照骨架写，别自创布局）】列表页=AppShell(title)+SearchBar+Stack[PullRefresh[SwipeCell[ListItem]…]]+InfiniteList，空态 EmptyState(action 引导)；详情页=AppShell(title, left=IconBtn(arrow-left)+history.back(), right=IconBtn(edit))+GlassCard[StatTile/Progress]+GlassCard[KVRow…]+Timeline；仪表盘=AppShell(title)+Segmented(日/周/月)+Bento[GlassCard(BentoItem span=2)[Spark]、GlassCard[StatTile]、GlassCard[StatTile]、GlassCard(BentoItem rowSpan=2)[Timeline]]；表单页=AppShell(title)+GlassCard[Stack[Field[Input]、Field[Picker]、Field[Switch]]]+Btn(primary) 保存（危险操作先 uiConfirm）；设置页=AppShell(title)+SectionTitle(分组)+GlassCard[ListItem(icon, 标题, right=Switch/Badge, chevron, onClick)…]。
【纪律】npm 依赖 manifest.deps pin 精确版本（echarts 这类跨包 instanceof 敏感的库必须用子路径形态 "echarts/dist/echarts.esm.min.js":"5.6.0"）；页面 import 的裸包必须在 deps 精确声明（落盘前交叉核对，漏声明直接打回）；相对 import 必须指向 files 里真实存在的文件（含 .js 扩展名，落盘前交叉检查）；permissions 只声明用到的（run_script/state 骨架自带）；页面取数首选 PyAssist.fetch（manifest 写 net_hosts 域名白名单 + permissions 声明 "net"，scaffold 给 net_hosts 会自动带；原生出网无 CORS，https 强制，白名单内 host 也可直接用 window.fetch 透明路由）；net_allow（WebView 页面子资源出网）默认不写（页面禁网）；交付前 .py 脚本必须 run_webapp_script 试跑；页面报错用 read_webapp_file 读 logs/runtime.log 排障；verify_webapp 附带内联样式/裸色值 lint（每页 style= >8 处或 #hex 裸色 >2 处会在结果里提示，按提示改完再交）。""",
        "allowedTools": [],
        "builtin": True,
    },
    {
        "name": "网页浏览",
        "description": "需要真浏览器时（JS 渲染页面/网页点击填表/截图/盯网页变化）：用 playwright MCP 工具族",
        "triggerPhrase": "re:(打开|访问|看看|浏览).{0,12}(网页|网站|链接|页面)|网页填表|网页截图|帮我抢|盯.{0,6}(价格|网页|网站|更新)|re:(京东|淘宝|拼多多|闲鱼).{0,8}(价格|商品)",
        "promptTemplate": "用户要的操作需要真浏览器（JS 渲染页面/网页交互/网页截图）。严格按以下节奏执行：\n"
            "1. 浏览器工具在 ubuntu-playwright 服务下（工具名形如 mcp__ubuntu-playwright__browser_navigate 等）；"
            "若工具表里没有它们，先调 mcp_test playwright 确认服务状态，未安装则用 mcp_install(name=\"playwright\", channel=\"npm\", package=\"@playwright/mcp\") 安装（安装含 chromium 下载，可能几分钟，如实告知用户等待）；\n"
            "2. 节奏：先用 mcp__ubuntu-playwright__browser_navigate 打开页面，再调 mcp__ubuntu-playwright__browser_snapshot 拿无障碍树文本快照（元素带 ref 编号），"
            "按 ref 用该服务的 click/type 工具交互，完事再取一次快照确认结果；\n"
            "3. 截图：mcp__ubuntu-playwright__browser_take_screenshot 的图像内容不会回传给你（服务配置如此），文件落在工作区 browser-output/ 下——需要判图时用 ws_read 确认路径后经视觉链路处理，或如实告诉用户截图位置；\n"
            "4. 网页是动态/登录态的：快照里出现验证码/登录墙就停下来报告用户，别硬闯；\n"
            "5. 只是抓静态文本（新闻/文档页）时优先用 ubuntu-fetch（更轻），浏览器留给必须渲染/交互的场景。",
        "allowedTools": [],
        "builtin": True,
    },
]


def _load_skills():
    """拉启用技能清单：用户技能（bridge）在前 + 内置技能在后（先命中先赢，用户可覆盖内置）。
    bridge 失败打印原因并只返回内置技能（离线兜底，不阻塞 agent 主流程）。"""
    try:
        resp = json.loads(_agent_api().listEnabledSkills())
        skills = resp.get("skills") or []
        print("[agent] 加载技能 %d 个（另含内置 %d 个）" % (len(skills), len(_BUILTIN_SKILLS)))
        return skills + [dict(s) for s in _BUILTIN_SKILLS]
    except Exception as e:
        print("[agent] 加载用户技能失败（仅用内置）: %s" % e)
        return [dict(s) for s in _BUILTIN_SKILLS]


def _split_trigger(tp):
    """触发词按顶层「|」切分：括号深度 0 处才切——re: 正则备选内部的 (a|b) 不被切碎
    （此前朴素 split 把正则拦腰斩断成非法片段，全部失配）。"""
    parts, buf, depth = [], [], 0
    for ch in tp:
        if ch == "(":
            depth += 1
        elif ch == ")" and depth > 0:
            depth -= 1
        if ch == "|" and depth == 0:
            parts.append("".join(buf))
            buf = []
        else:
            buf.append(ch)
    parts.append("".join(buf))
    return parts


def _match_skill(task, skills):
    """触发词命中：任务文本包含某 skill 的触发词即返回该 skill（先命中先赢）。
    触发词支持「|」分隔多词（各 strip 后任一子串命中即中）；空触发词不匹配。
    「re:」前缀的备选按正则匹配（re.search；非法正则回落子串匹配，防用户技能炸车）——
    子串触发词覆盖不了自然口语变体（实测：「做个番茄钟应用」不含「做个应用」子串）。"""
    for s in skills:
        tp = (s.get("triggerPhrase") or "").strip()
        if not tp:
            continue
        for t in (p.strip() for p in _split_trigger(tp)):
            if not t:
                continue
            if t.startswith("re:"):
                try:
                    if _re.search(t[3:], task):
                        return s
                    continue
                except _re.error:
                    t = t[3:]
            if t in task:
                return s
    return None


def _skill_trigger_conflict(name, trigger, skills=None):
    """create_skill 触发词冲突前置校验（纯函数可单测）：同触发词已存在且属于别的技能 →
    返回该技能名（调用方据此报错）；同名同触发词=更新自己不算劫持；无冲突/无法判定 → None。
    skills=None 时经 _load_skills() 取（用户技能在前+内置在后，与 _match_skill 同一份清单）。
    查重口径与 Kotlin createSkill 的 upsert 查重对齐：整串相等（strip 后），不做子串/正则
    模糊匹配（「上班打卡」与「下班打卡」互不冲突）。已知残留口：被停用的技能不在
    listEnabledSkills 清单里，Python 侧看不见；AgentApi 的全量查重+updated=true 回执是
    最后一道（disabled 同名触发词仍可能被 upsert 覆盖，需 Kotlin 侧开全量面才能堵死）。"""
    trigger = (trigger or "").strip()
    if not trigger:
        return None
    if skills is None:
        try:
            skills = _load_skills()
        except Exception:
            return None
    for s in skills:
        if (str(s.get("triggerPhrase") or "").strip() != trigger):
            continue
        if (str(s.get("name") or "").strip() == (name or "").strip()):
            return None   # 同名同触发词=更新自己
        return str(s.get("name") or "").strip() or "未命名技能"
    return None


def _failure_lesson(meta):
    """失败教训判定（S1b 注入标注）：meta.completed is False 或 fail_tools 非空。
    容忍 meta 为 JSON 字符串（zvec 直读形态）/非 dict；手动 memory_save 条目无这些键 → False。"""
    if isinstance(meta, str):
        try:
            meta = json.loads(meta) if meta else {}
        except Exception:
            meta = {}
    if not isinstance(meta, dict):
        return False
    return meta.get("completed") is False or bool(meta.get("fail_tools"))


def _recall_thresholds():
    """Lab L2：召回阈值三级解析——模块全局（默认或已采纳覆盖）为基线，
    running 实验存在 → 臂值覆盖（时间块轮换臂，见 lab.arm_for）。无实验零开销短路。"""
    strong, minv = _RECALL_INJECT_STRONG, _RECALL_INJECT_MIN
    try:
        from pyext import lab as _lab
        e = _lab.running_for("recall_strong")
        if e:
            strong = e["arms"][_lab.arm_for(e)]
        e = _lab.running_for("recall_min")
        if e:
            minv = e["arms"][_lab.arm_for(e)]
    except Exception:
        pass
    return strong, minv


def _format_recall_injection(recalled):
    """S2a 分级注入（纯函数可单测；阈值经 _recall_thresholds 三级解析）：
    - ≥ _RECALL_INJECT_STRONG（0.45）：确定相关，正常注入（≤ _RECALL_INJECT_MAX 条）；
    - 0.30–0.45：弱注入「（可能相关）」前缀（≤ _RECALL_INJECT_WEAK_MAX 条，排在确定条之后——
      前缀让模型自行折扣，防弱相关带偏）；
    - < 0.30（recall 内部已过 0.12 下限）：不注入；仍有未注入的相关余量时末尾保留 memory_search 引导行；
    - 失败教训（S1b：自动沉淀只记失败后的条目）标注「（失败教训）」；
    - 无确定/弱注入条目 → None（不注入）。
    recalled 元素契约：memdb.db().recall() 返回的 [{"id","kind","score","content","meta"}]。"""
    if not recalled:
        return None
    _thr_strong, _thr_min = _recall_thresholds()
    strong, weak, leftover = [], [], False
    for r in recalled:
        try:
            score = float(r.get("score") or 0)
        except Exception:
            score = 0.0
        if score >= _thr_strong:
            strong.append(r)
        elif score >= _thr_min:
            weak.append(r)
        else:
            leftover = True
    if not strong and not weak:
        return None

    def _line(r, prefix=""):
        return "- %s[%s]%s %s" % (prefix, r.get("kind") or "knowledge",
                                  "（失败教训）" if _failure_lesson(r.get("meta")) else "",
                                  str(r.get("content") or "")[:_RECALL_INJECT_CHARS])

    lines = [_line(r) for r in strong[:_RECALL_INJECT_MAX]]
    lines += [_line(r, "（可能相关）") for r in weak[:_RECALL_INJECT_WEAK_MAX]]
    if leftover or len(strong) > _RECALL_INJECT_MAX or len(weak) > _RECALL_INJECT_WEAK_MAX:
        lines.append("（更多相关记忆可用 memory_search 检索）")
    return "记忆库中与本任务相关的历史经验/知识：\n" + "\n".join(lines)


# ─── 飞轮 P1：跨空间融合召回 + 中途二次检索 ──────────────────

def _recall_cross_space(task, top_k=5):
    """跨空间融合召回（飞轮 P1）：私有 memdb + 共享空间（timemachine/shared）各取 top，
    按 score 融合排序去重（同 content 不双计），返回统一 [{id,kind,score,content,meta}] 形态。
    任一空间失败不影响其余（best-effort）。"""
    seen_content = set()
    merged = []

    def _norm_key(c):
        return (c or "").strip()[:80]

    # ① 私有 memdb（经验/知识/偏好）
    try:
        for r in (memdb.db().recall(task, top_k=top_k) or []):
            k = _norm_key(r.get("content"))
            if k and k not in seen_content:
                seen_content.add(k)
                merged.append(r)
    except Exception as e:
        print("[agent] 跨空间召回 memdb 失败（忽略）: %s" % e)

    # ② 共享空间（时光机屏幕文本 + 共享知识）
    for space in ("shared:timemachine", "shared"):
        try:
            from pyassist import vdb as _vdb
            items = _vdb.recall_fused(task, space=space, topk=3) or []
            for r in items:
                k = _norm_key(r.get("content"))
                if k and k not in seen_content:
                    seen_content.add(k)
                    merged.append({
                        "id": r.get("pk"),
                        "kind": r.get("kind") or "screen",
                        "score": r.get("score") or 0,
                        "content": r.get("content") or "",
                        "meta": r.get("meta") or {},
                    })
        except Exception as e:
            print("[agent] 跨空间召回 %s 失败（忽略）: %s" % (space, e))

    merged.sort(key=lambda x: -float(x.get("score") or 0))
    return merged[:max(1, top_k)]


def _secondary_recall(messages, tool_name, tool_ok, reason="", deferred=None):
    """中途二次检索（飞轮 P1）：工具失败/熔断换路时，用当前上下文文本查一次记忆，
    强相关才注入（复用 _format_recall_injection 阈值，防 token 爆炸）。
    deferred 非空时只暂存注入消息（工具轮次由主循环在全部 tool 回填后统一追加，
    避免 system 夹在 assistant(tool_calls) 与 tool 结果之间触发 API 400）。
    返回 True=有注入 / False=无。best-effort 不影响主循环。"""
    # 取最近的用户/工具文本当查询（比空泛 task 更贴近现场）
    q = ""
    for m in reversed(messages[-8:]):
        c = str(m.get("content") or "").strip()
        if c and len(c) > 8:
            q = c[:120]
            break
    if not q:
        return False
    try:
        recalled = _recall_cross_space(q, top_k=3)
        injection = _format_recall_injection(recalled)
        if injection:
            tag = "失败" if not tool_ok else "换路"
            recall_msg = {"role": "system", "content":
                          "（%s工具 %s 后的补救提示）%s" % (tag, tool_name or "?", injection)}
            (deferred if deferred is not None else messages).append(recall_msg)
            print("[agent] 二次检索注入（%s %s）" % (tag, tool_name))
            return True
    except Exception as e:
        print("[agent] 二次检索失败（忽略）: %s" % e)
    return False


# ─── Agent 主循环 ───
# 单条 tool 结果回填上限 _TOOL_RESULT_CHARS 与读类分页表 _READ_PAGE_TOOLS 已收进
# 上方 _tool_gateway 区段（Gate 5 ResultShaper），此处不再重复定义。

def _verify_evidence(evidence):
    """G5 证据机检（标 done 步骤的产物证据，收尾核验时逐条过）：机检替代自报。
    - 形态像 logId（纯数字；容忍「logId:123」/「产物：123」标签前缀）→ 桥 readLogs 查存在性；
    - 形态像工作区相对路径（无空白且含 / 或带扩展名）→ 经 workspace 沙箱解析（_resolve 防逃逸）
      后查 os.path.exists；越界/解析失败=核验失败；
    - 都不像（纯文本说明）→ 放行，打印「未机检」标注（纯查询步骤的如实说明出口不破坏）；
    - 桥不可达（host 无桥环境）→ 放行并标注未机检（不因此拦死收尾）。
    返回 True=放行 / False=核验失败（调用处视同无 evidence）。机检路径走既有桥/沙箱注入点，
    host 测试可 mock _bridge_tool 或落真实工作区文件打桩。"""
    import os
    s = str(evidence or "").strip().strip("'\"`")
    for sep in ("：", ":"):
        if sep in s:
            s = s.rsplit(sep, 1)[-1].strip()   # 容忍「产物：xx」标签前缀，取末段再判形态
    if re.fullmatch(r"\d{1,12}", s):
        try:
            ok = bool(_bridge_tool("readLogs", int(s), 1).get("ok"))
        except Exception as e:
            print("[agent] 证据机检：logId %s 桥不可达（%s），放行（未机检）" % (s, e))
            return True
        print("[agent] 证据机检：logId %s %s" % (s, "存在" if ok else "不存在"))
        return ok
    if s and not re.search(r"\s", s) and ("/" in s or re.search(r"\.[\w]{1,8}$", s)):
        from pyext import workspace as _w
        p = _w._resolve(s)
        ok = bool(p) and os.path.exists(p)
        print("[agent] 证据机检：路径 %s %s" % (s, "存在" if ok else "不存在或越界"))
        return ok
    print("[agent] 证据机检：纯文本说明，放行（未机检）：%s" % s[:40])
    return True


# ─── G6 产物验证闸（自我验收硬化）：产物工具成功 → 登记「未验证产物」；验证工具成功 → 核销 ───
# 背景：G5 计划拦回只在有 update_plan 计划的任务生效；不写计划的简单任务里
# create_script/create_webapp/create_trigger 之后 SYSTEM_PROMPT 只是「要求」试跑验证，
# 模型跳过了没人拦（用户实测「显示成功其实没做完」）。本闸把「交付物必须验证」升成系统硬闸门：
# run() 收尾轮（无 tool_calls）未验证产物非空 → 拦回注入纠偏（照 G5 形态，上限 2 次后放行防死循环）。
# 登记/核销都是纯函数（pending/verified_scripts 由 run() 传入并原地改），
# tools/tests/test_agent_verify_gate.py 直测全矩阵。

# 产物工具（结果 ok 才登记；失败调用不登记）：脚本/应用/触发器/技能/MCP 五族。
# svc_deploy 不在列——ok=部署后自检通过（自带自检核销自身），失败本来就不登记。
_ARTIFACT_REG_TOOLS = frozenset({
    "create_script", "update_script", "patch_script", "rollback_script",
    "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
    "create_trigger", "create_skill", "mcp_install",
})
# 验证工具（结果 ok 才核销）：run_script 试跑 / run_webapp_script 容器试跑 / verify_webapp 截图验收 /
# ws_run 工作区真实执行 / mcp_test 握手核销 mcp_install。list_triggers 这类只读复核不算（必须真实执行或截图）。
_ARTIFACT_VERIFY_TOOLS = frozenset({
    "run_script", "run_webapp_script", "verify_webapp", "ws_run", "mcp_test",
})


def _artifact_register(name, args, result, verified_scripts, verified_any):
    """G6 产物登记（纯函数）：产物工具且 ok 时返回待验条目 {kind,id,name,brief}，否则 None。
    豁免（不登记）：
    - mcp_install 结果 verified=true：装完握手自检已过（svc_deploy 同款自带自检）；自检未过才登记，等 mcp_test 核销；
    - create_trigger(script_id=X)：X 在本任务已 run_script 试跑通过（verified_scripts）——触发器可验证的
      实质是目标脚本能跑，已验不重复登记；
    - create_skill：本任务已有任一验证成功（verified_any）——技能沉淀的是已验证流程（工具契约语义：已验证成功才沉淀）。"""
    if not result.get("ok"):
        return None
    if name in ("create_script", "update_script", "patch_script", "rollback_script"):
        try:
            sid = int(result.get("id") or args.get("id") or 0)
        except (TypeError, ValueError):
            sid = 0
        sname = str(result.get("name") or "").strip() or ("id=%d" % sid)
        return {"kind": "script", "id": sid, "name": sname, "brief": "脚本「%s」" % sname}
    if name in ("create_webapp", "scaffold_webapp"):
        app = str(result.get("appId") or args.get("name") or "").strip()
        return {"kind": "webapp", "id": 0, "name": app, "brief": "应用「%s」" % app}
    if name in ("write_webapp_file", "patch_webapp_file"):
        app = str(args.get("app") or "").strip()
        return {"kind": "webapp", "id": 0, "name": app,
                "brief": "应用「%s」的文件 %s" % (app, str(args.get("path") or ""))}
    if name == "create_trigger":
        try:
            sid = int(args.get("script_id") or 0)
        except (TypeError, ValueError):
            sid = 0
        if sid and sid in verified_scripts:
            return None   # 目标脚本本任务已试跑通过——触发器实质已验
        return {"kind": "trigger", "id": sid, "name": "", "brief": "脚本 id=%d 的触发器" % sid}
    if name == "watch_create":
        # 动作=script 时实质依赖目标脚本能跑——沿 create_trigger 口径登记待验（run_script(id) 核销）；
        # notify/workflow 动作无脚本试跑语义，不登记。
        try:
            sid = int(((args.get("config") or {}).get("action") or {}).get("scriptId") or 0)
        except (TypeError, ValueError):
            sid = 0
        if sid and sid in verified_scripts:
            return None   # 动作脚本本任务已试跑通过——Watch 实质已验
        if sid:
            return {"kind": "trigger", "id": sid, "name": "",
                    "brief": "Watch「%s」的动作脚本（id=%d）" % (str(args.get("name") or "").strip(), sid)}
        return None
    if name == "create_skill":
        if verified_any:
            return None   # 沉淀的是本任务已验证的流程
        sname = str(args.get("name") or "").strip()
        return {"kind": "skill", "id": 0, "name": sname, "brief": "技能「%s」" % sname}
    if name == "mcp_install":
        if result.get("verified"):
            return None   # 装完自检已过（自带自检核销自身）
        sname = str(args.get("name") or "").strip()
        return {"kind": "mcp", "id": 0, "name": sname, "brief": "MCP 服务「%s」" % sname}
    return None


def _clear_latest(pending, kind):
    """宽匹配兜底：核销同类产物中最后登记的那个（id/名对不上时的设计语义），返回条目或 None。"""
    for i in range(len(pending) - 1, -1, -1):
        if pending[i]["kind"] == kind:
            return pending.pop(i)
    return None


def _artifact_verify(name, args, result, pending, verified_scripts):
    """G6 验证核销（纯函数，原地改 pending/verified_scripts）：验证工具且 ok 才核销，失败不核销。
    匹配规则（宽匹配，别过度设计）：
    - run_script(id=X)：核销同一 id 的脚本产物 + 挂在 X 上的触发器产物，X 记入已试跑集；
      对不上 id 时核销最后登记的脚本产物（其 id 同样入集）；
    - run_webapp_script(app=A)：核销应用 A 的 webapp 产物，对不上名核销最后登记的 webapp 产物；
    - verify_webapp：全量验收语义——核销全部 webapp 类产物；
    - ws_run：工作区真实执行信号——核销最近登记的一条产物（不限类）；
    - mcp_test(name)：按名核销 mcp_install 产物，对不上核销最后登记的 mcp 产物。
    返回核销条目列表（日志/断言用）。"""
    if not result.get("ok"):
        return []
    cleared = []
    if name == "run_script":
        try:
            sid = int(args.get("id") or 0)
        except (TypeError, ValueError):
            sid = 0
        if sid:
            verified_scripts.add(sid)
            for i in range(len(pending) - 1, -1, -1):
                if pending[i]["kind"] in ("script", "trigger") and pending[i]["id"] == sid:
                    cleared.append(pending.pop(i))
        if not cleared:
            c = _clear_latest(pending, "script")
            if c:
                if c["id"]:
                    verified_scripts.add(c["id"])
                cleared.append(c)
        return cleared
    if name in ("run_webapp_script", "verify_webapp"):
        if name == "verify_webapp":
            cleared.extend(e for e in pending if e["kind"] == "webapp")
            pending[:] = [e for e in pending if e["kind"] != "webapp"]
            return cleared
        app = str(args.get("app") or "").strip()
        for i in range(len(pending) - 1, -1, -1):
            if pending[i]["kind"] == "webapp" and pending[i]["name"] == app:
                cleared.append(pending.pop(i))
        if not cleared:
            c = _clear_latest(pending, "webapp")
            if c:
                cleared.append(c)
        return cleared
    if name == "ws_run":
        if pending:
            cleared.append(pending.pop())   # 最近登记的一条，不限类（宽匹配兜底）
        return cleared
    if name == "mcp_test":
        tgt = str(args.get("name") or "").strip()
        for i in range(len(pending) - 1, -1, -1):
            if pending[i]["kind"] == "mcp" and pending[i]["name"] == tgt:
                cleared.append(pending.pop(i))
        if not cleared:
            c = _clear_latest(pending, "mcp")
            if c:
                cleared.append(c)
        return cleared
    return []


# ─── 副驾驶（任务中途插话纠偏）：用户在任务执行中发的话落 steer 文件，主循环每轮拾取 ───
# Kotlin 侧契约（别改）：AiChatViewModel.steer() 把纠偏文本追加写 filesDir/steer_voice.txt
# （一行一条）；本侧每轮读完即删（防重复注入），注入为最高优先级 user 消息。
_STEER_FILE = "steer_voice.txt"   # 与 AiChatViewModel.STEER_FILE 同词（契约常量）


def _steer_path():
    """steer 文件路径：filesDir/steer_voice.txt。filesDir 不直接注入 env——由 checkpoint 目录
    （filesDir/checkpoints）向上推一级；env/回落语义与 pyassist._checkpoint._dir() 同源
    （agentckpt 同款），但读取方不触发 _dir() 的 makedirs 副作用（文件缺失=零开销）。"""
    import os
    from pyassist import _checkpoint
    d = os.environ.get(_checkpoint.DIR_ENV) or os.path.join(os.getcwd(), ".checkpoints")
    return os.path.join(os.path.dirname(d), _STEER_FILE)


def _steer_take():
    """读取并删除 steer 文件（读完即删，防下轮重复注入）；无文件/空文件/失败均返回 None（静默）。
    竞态说明：读与删之间 Kotlin 新追加的行会被一并删掉（丢一条纠偏，用户可再发）——
    追加写与读删无锁，最坏情况可接受，不上锁。"""
    import os
    try:
        p = _steer_path()
        if not os.path.isfile(p):
            return None
        with open(p, encoding="utf-8", errors="replace") as f:
            text = f.read().strip()
        try:
            os.remove(p)   # 读完即删（含空文件：清掉防下轮再读）
        except OSError:
            pass
        return text or None
    except Exception:
        return None


def run(task, provider="openai", api_key=None, ollama_url=None, ollama_model=None,
        history=None, memory=None, on_delta=None, on_stage=None, max_rounds=None,
        allowed_tools=None, openai_base_url=None, openai_model=None, timeout_sec=None,
        vision_model=None, source=None, max_tokens=None, context_budget_chars=None,
        token_budget=None, headless=False, auto_allow=None, persona_name="", persona_prompt="", ckpt_ctx=None,
        vision_provider="follow"):
    """跑一轮 Agent 任务（多轮 tool_calls 直到 LLM 出最终回答）。

    max_rounds=None/0 = 不限思考轮次（用户决策：复杂任务跑到完成为止）；失控保护由
    执行超时（助手 30 分钟强杀）与连续失败熔断提示兜底。显式传数值可恢复旧上限语义。
    token_budget=None/0 = 不启用 token 软预算（默认，行为与旧版一致）；>0 时主循环每轮
    按 _estimate_tokens 记账估算累计，超预算不再调 LLM，走「做到这里」式如实收尾并告知
    用户（软预算：只拦总量止损，不硬砍单轮输出；解析链 显式参数 > store 键
    agent_token_budget > 0=不限）。
    allowed_tools 非空时=skill 工具白名单（集合），不在其中的工具调用被拒绝。
    timeout_sec: LLM 请求超时秒数（设置页「请求超时」），None/<=0 用内置默认 180s。
    max_tokens: LLM 输出上限（None 走 openai_llm.resolve_max_tokens 解析链）；
    输出被截断时不执行半截工具调用，纠偏指令回填让模型拆写续写。
    context_budget_chars: 上下文压缩预算（估算 token=消息字符×0.8 超过即两档压缩；
    None 走 _context_budget：store 键 agent_context_budget > 60000）。
    vision_model: 视觉模型名（screen_act 用；None=回落 openai_model/ollama_model）。
    source: 行动留痕（A3）的任务来源（每日反思/MCP 任务/技能名；assistant 主线程透传——
    extras 线程本地，工作线程读不到）。缺省=聊天页手动任务。
    headless: 无头任务标记（assistant 按 extras trigger≠voice 推导：定时/反思/目标/
    MCP run_task 等无交互入口）——需确认工具不弹 120s 死等窗，直接返回明确错误。
    auto_allow: 无头预授权（发起方经 extras 显式委托，如「教一遍就会」授权生成+试跑）——
    "mid"=放行全部 mid 级；或逗号分隔工具名清单。high 级只有被点名才放行。
    persona_name/persona_prompt: 人格卡注入（dispatcher 交互通道经 extras 透传，assistant
    主线程捕获后随调用传入）——persona_prompt 非空时在 SYSTEM_PROMPT 前插人格块
    「你扮演的角色是 {name}：{prompt}」+ 纪律声明（人格只影响语气与风格，工具使用纪律/
    输出协议优先级始终更高）。空串=无人格，消息链与旧版完全一致。
    ckpt_ctx: 断点续跑上下文（assistant 主线程按 extras 经 agentckpt.context_from_extras
    构造，仅无头任务携带；extras 线程本地，工作线程读不到故显式透传）——非 None 时
    本段维护续跑包 agent_<chain>.json（update_plan 实时刷新，收尾由 assistant 清除）；
    resume=True 时先按 chain 读上一段续跑包注入「从断点继续」系统消息并恢复计划锚。
    Returns: 最终回答文本（失败兜底为错误说明）。
    """
    task = (task or "").strip()
    if not task:
        return "没听清要做什么"
    _set_plan(None)  # 新任务清空上一任务的计划（线程本地，防跨任务串台）
    _TASK_CONFIRM_TLS.auth = {}  # 同步清任务内授权缓存（mid 允许/拒绝不跨任务）
    _TASK_CONFIRM_TLS.mid_all = False  # 「本次任务都允许」同样不跨任务
    _TASK_CONFIRM_TLS.follow_up_n = 0  # S4：记回访频次计数不跨任务（同 _task_auth 生命周期）
    _MCP_INFRA_TLS.streaks = {}  # MCP 死服务连续 infra 计数不跨任务（每任务独立掐链）
    _EXT_TLS.ctx = None  # 外部工具面引用每任务重挂（mcp_test 验证通过后的热刷新锚点）
    # 断点续跑（internal:assistant 无头任务）：先读上一段续跑包（resume=True 时），再建本段档
    # （begin 覆盖写同一路径，顺序不可颠倒）；delegate 子代理线程（depth>0）不建档——
    # 子计划属子任务上下文，污染主任务续跑包会让换段后从子任务断点续跑（错位）。
    _ckpt_resume_msg = None
    if ckpt_ctx and not getattr(_DELEGATE_TLS, "depth", 0):
        try:
            _chain = str(ckpt_ctx.get("chain") or "")
            if ckpt_ctx.get("resume"):
                _prev = agentckpt.load(_chain)
                _ckpt_resume_msg = agentckpt.resume_message(_prev, int(ckpt_ctx.get("seg") or 0))
                _prev_plan = [s for s in ((_prev or {}).get("plan") or []) if isinstance(s, dict)]
                if _prev_plan:
                    _set_plan(_prev_plan)   # 计划锚恢复：计划注入/G5 收尾核验跨段连续
                print("[agent] 断点续跑：第 %d 段接续链 %s（上一段包 %s）" % (
                    int(ckpt_ctx.get("seg") or 0) + 1, _chain, "已读" if _prev else "丢失降级"))
            agentckpt.begin(task, ckpt_ctx.get("extras") or {},
                            int(ckpt_ctx.get("seg") or 0), _chain)
        except Exception as e:
            print("[agent] 续跑包建档失败（静默降级，本段不续跑）: %s" % e)
    # G2：LLM 配置落线程本地，供 screen_act 等需要调模型的工具取用；A3：source 同行（行动留痕来源）
    _RUN_CFG_TLS.kwargs = dict(provider=provider, api_key=api_key, ollama_url=ollama_url,
                               ollama_model=ollama_model, openai_base_url=openai_base_url,
                               openai_model=openai_model, vision_model=vision_model,
                               timeout_sec=timeout_sec, source=source, headless=bool(headless),
                               auto_allow=str(auto_allow or ""), vision_provider=vision_provider)
    # S3 think 分流：推理族后端自带思维链，think 白烧一整轮——本轮任务从 tools 摘掉 think
    # schema（非推理族保留）；G4 压缩豁免 think 原文（_compress_context）；think nudge 同失效。
    _eff_model = _effective_model_name(provider, openai_model, ollama_model)
    _reasoning_backend = _is_reasoning_model(_eff_model)
    if _reasoning_backend:
        print("[agent] 推理族后端（%s）：think 从 tools 摘除（自带思维链），think nudge 失效" % _eff_model)

    messages = [{"role": "system", "content": SYSTEM_PROMPT}]
    # 人格卡注入：persona_prompt 非空时在 SYSTEM_PROMPT 前插人格块（交互通道专属——
    # dispatcher 经 extras 只给聊天/语音入口注入，无头任务不携带）。块内自带纪律声明：
    # 人格只影响语气与风格，工具使用纪律/输出协议优先级始终更高（SYSTEM_PROMPT 本体不动）。
    _persona_prompt = (persona_prompt or "").strip()
    if _persona_prompt:
        _persona_name = (persona_name or "").strip()
        _persona_head = ("你扮演的角色是 %s：%s" % (_persona_name, _persona_prompt)) \
            if _persona_name else ("你扮演的角色设定：%s" % _persona_prompt)
        messages.insert(0, {"role": "system", "content":
            _persona_head + "\n人格只影响语气与风格，工具使用纪律/输出协议优先级始终更高。"})
        print("[agent] 人格注入：%s" % (_persona_name or "未命名角色"))
    # G8 用户持久指令：<工作区根>/AGENT.md 存在则注入 system（截 2000 字符）——
    # 机主的长期偏好/硬约束，跨会话确定性生效（区别于 memory 的概率性召回）
    try:
        import os
        _agent_md = os.path.join(_ws_root(), "AGENT.md")
        if os.path.isfile(_agent_md):
            with open(_agent_md, encoding="utf-8", errors="replace") as f:
                _persist = f.read(2001).strip()
            if _persist:
                messages.append({"role": "system", "content":
                    "用户持久指令（AGENT.md，跨会话长期生效，优先遵守）：\n" + _persist[:2000]})
                print("[agent] 持久指令注入 %d 字符（AGENT.md）" % len(_persist[:2000]))
    except Exception as e:
        print("[agent] 持久指令读取失败（忽略）: %s" % e)
    # 心智上下文注入（MindContext：S1 环境 / S5 关系 / S2b 画像三块）——插入点在 AGENT.md 块之后、
    # 记忆召回之前。块首「不必复述」是关键：防模型把现场信息复读给用户（机械感来源）。
    # 三块 best-effort 各自独立容错：单块失败只跳过该块；situation_state.json 删了任务照常跑。
    try:
        from pyext import mindctx as _mc
        _mctx = _mc.build(task)
        print("[agent] 心智上下文注入：环境/关系/画像 = %s/%s/%s" % (
            "有" if _mctx.get("env") else "无", "有" if _mctx.get("relation") else "无",
            "有" if _mctx.get("profile") else "无"))
        for _key, _wrap in (
            ("env", lambda s: "（你知道以下现场情况，回答和行动时可自然利用，不必复述）\n" + s),
            ("relation", lambda s: "你们的关系：%s（语气自然带出来即可，别刻意提数字）" % s),
            ("profile", lambda s: "关于用户的长期画像（持续更新，供你了解 TA）：\n" + s),
        ):
            try:
                _txt = _mctx.get(_key)
                if _txt:
                    messages.append({"role": "system", "content": _wrap(_txt)})
            except Exception as e:
                print("[agent] 心智上下文 %s 块注入失败（忽略）: %s" % (_key, e))
    except Exception as e:
        print("[agent] 心智上下文注入失败（忽略）: %s" % e)
    if memory:
        messages.append({"role": "system", "content": "用户长期记忆（可参考）：\n" +
                         "\n".join("- " + str(m) for m in memory[:30])})
    # D4 向量记忆召回：从持久库检索与本任务相关的经验/知识注入（失败不阻塞）。
    # S2a 分级闸门在 _format_recall_injection（≥0.45 确定注入 ≤3 条 / 0.30–0.45 弱注入 ≤1 条带前缀 / 截 200 字符）。
    # assistant.py 已把召回条目（带 [kind] 前缀）并入 memory 时跳过，避免重复注入。
    if not memory or not any(str(m).startswith(("[experience]", "[knowledge]", "[preference]"))
                             for m in memory):
        try:
            # 飞轮 P1：跨空间融合召回（私有 memdb + 时光机 + 共享知识，去重融合）
            recalled = _recall_cross_space(task, top_k=5)
            injection = _format_recall_injection(recalled)
            if injection:
                messages.append({"role": "system", "content": injection})
                print("[agent] 跨空间记忆召回 %d 条（强相关注入）" % len(recalled))
        except Exception as e:
            print("[agent] 记忆召回失败（忽略）: %s" % e)
    # P1 ACE 操作手册注入（best-effort）：与本任务相关的「干活教训」按需注入（零相关零成本），
    # 注入即记命中；长期不命中的条目由 memdistill 定期淘汰（playbook.evict）。
    try:
        from pyext import playbook as _playbook
        _pb_injection = _playbook.format_injection(task)
        if _pb_injection:
            messages.append({"role": "system", "content": _pb_injection})
            print("[agent] 操作手册注入（任务相关条目）")
    except Exception as e:
        print("[agent] 操作手册注入失败（忽略）: %s" % e)
    # Skill 注入：可用清单进 system prompt；触发词命中时叠加该 skill 的指令模板+工具白名单。
    # 外部传入的 allowed_tools（dispatcher 技能快捷通道）优先于内部推导。
    skills = _load_skills()
    # 强制技能通道（extras 带 skill_name：语音/定时/反思/目标/MCP，assistant 主线程捕获后经
    # source 显式透传——extras 线程本地，run 的工作线程里 intent_extra 读不到）：任务文本=
    # 技能模板+用户指令，执行技能已由发起链路定死，跳过 _match_skill 自动匹配——否则任务
    # 文本里的「上次/之前」等词会命中内置「记忆检索」触发词，两条指令互相打架（静默劫持）。
    # delegate 子代理的 source 是「子代理(...)」执行标注，不在此列，照旧自动匹配。
    _forced_skill = ""
    try:
        from pyassist import intent_extra
        _forced_skill = (intent_extra() or {}).get("skill_name") or ""
    except Exception:
        _forced_skill = ""
    if not _forced_skill and source and not str(source).startswith("子代理"):
        _forced_skill = str(source)
    active_skill = None if _forced_skill else _match_skill(task, skills)
    if skills:
        lines = ["可用技能（含内置）（指令与技能描述/触发词高度相关时：先 read_skill 读其完整模板，再严格按模板执行该任务）："]
        for s in skills:
            tp = (s.get("triggerPhrase") or "").strip()
            lines.append("- 「%s」%s：%s" % (
                s.get("name"), ("（触发词「%s」）" % tp) if tp else "", s.get("description") or ""))
        messages.append({"role": "system", "content": "\n".join(lines)})
    if active_skill:
        # S4b 自主账本：技能触发计数（best-effort，绝不阻塞主流程）。
        # force_agent 快捷通道（extras 带 skill_name：语音/定时/反思/目标/MCP）由 Kotlin 侧各分发点
        # 埋点，这里跳过防双计（_forced_skill 上文已按 intent_extra/source 同源判定）；
        # 内置技能不在 skills 表，recordSkillUse 按名 UPDATE 0 行天然无害。
        try:
            if not _forced_skill:
                _agent_api().recordSkillUse(str(active_skill.get("name") or ""))
        except Exception:
            pass
        skill_msg = "本轮任务命中技能「%s」。按其指令模板执行：\n%s" % (
            active_skill.get("name"), active_skill.get("promptTemplate") or "（无模板）")
        tl = active_skill.get("allowedTools") or []
        # 内置技能（builtin=True）只注入指令模板，绝不施加工具白名单
        if tl and not active_skill.get("builtin") and allowed_tools is None:
            allowed_tools = set(tl)
        elif not tl and active_skill.get("name") not in _SKILL_GROUPS:
            # S1b：无白名单技能兜底 core-only（原全 18 组展开已修）——指引模型按需自行展开
            skill_msg += "\n（该技能未限定工具：默认核心工具可用，需要领域工具时调 enable_tools(groups=[组名]) 展开）"
        messages.append({"role": "system", "content": skill_msg})
    if allowed_tools is not None:
        # api_lookup/update_plan 无副作用：技能白名单场景也放行（查文档/维护计划随时可用）
        allowed_tools = set(allowed_tools) | {"api_lookup", "update_plan"}
    # G1 外部 MCP 工具并入：注册表启用服务的 tools/list 以 mcp__{服务}__{工具} 前缀采进 ext_tools，
    # 调用透传（mcpc.agent_call）。技能白名单场景不并入（白名单=能力边界收紧，外部工具不在白名单内）。
    # mcpc.agent_tools 并发采集（max_workers=min(8, 服务数)）+ 按服务缓存（正 5min / 负 60s /
    # 注册表配置指纹失效）——本调用直接吃缓存，重复任务启动不再逐服务重新握手；
    # 仅冷缓存首采吃满下方 12s 超时×重试（且在各自 worker 内，不串行拖整批）。
    # 被跳过服务（不可达/握手失败）名单经 skipped 收集后注入一条 system 消息告知模型——
    # 让模型知道工具缺席的原因，别幻觉「未知工具」（诊断：冷服务静默跳过）。
    # G2（2026-09-29 评估报告⑤修正）：MCP 外部工具不再全量追加进 schema——与内置分级加载同规则，
    # 默认不进工具表，模型 enable_tools(groups=["mcp"] / ["mcp:服务名"]) 按需展开（mcp_test/install
    # 验证通过会就地展开该服务）；治「装几个 MCP 服务 schema 就膨胀回去」。
    ext_dispatch = None
    ext_tools = []
    if allowed_tools is None:
        skipped = []
        try:
            ext_tools, ext_dispatch = mcpc.agent_tools(timeout=_MCP_LIST_TIMEOUT, skipped=skipped)
            if ext_tools:
                print("[agent] 外部 MCP 工具并入 %d 个（来自 %d 个服务）" % (
                    len(ext_tools), len({s.get("url") for s in mcpc.servers(enabled_only=True)})))
        except Exception as e:
            print("[agent] 外部 MCP 工具加载失败（忽略）: %s" % e)
        if skipped:
            brief = "；".join("服务「%s」（%s）" % (s.get("name"), str(s.get("error") or "")[:60])
                              for s in skipped[:5])
            messages.append({"role": "system", "content":
                "提示：以下外部 MCP 服务当前不可用，其工具未并入工具表：%s。"
                "需要这些能力或用户问起时如实说明服务不可用，不要当「未知工具」报错。" % brief})
            print("[agent] 已注入 MCP 服务不可用提示（%d 个）" % len(skipped))
    # mcp_test 热刷新锚点：ext_tools/ext_dispatch 可变引用落 TLS——验证通过后就地重采，
    # 本任务后续轮 tools_req/_exec_tool 按引用读即带新工具（白名单场景 ext_dispatch=None 不挂）
    _EXT_TLS.ctx = {"tools": ext_tools, "dispatch": ext_dispatch} if ext_dispatch is not None else None
    # G2 工具分级加载：核心常驻 ~20 个每轮都发；领域组默认不发——模型调 enable_tools 按需展开，
    # 技能命中自动展开映射组（无白名单）或白名单覆盖组（保持技能既有可用面不回归）
    if allowed_tools is not None:
        _ENABLED_GROUPS_TLS.groups = _groups_covering(allowed_tools)
    elif active_skill is not None:
        # S1b 根修：无映射的技能兜底从全组展开改为 core-only——核心 26 已是高能力面，
        # 模型需要更多组时自行 enable_tools（原 list(_TOOL_GROUPS) 全 18 组展开让
        # 每日定时技能每轮烧全量 schema；用户技能 allowedTools 恒空见 AgentApi.createSkill）
        _ENABLED_GROUPS_TLS.groups = set(_SKILL_GROUPS.get(active_skill.get("name"), ()))
    else:
        _ENABLED_GROUPS_TLS.groups = set()
    _ENABLED_MCP_TLS.svcs = set()   # mcp 组展开状态同样不跨任务（热展开只对本任务生效）
    messages.append({"role": "system", "content":
        "工具分级加载：默认只有核心工具可用；需要某领域能力时先调 enable_tools(groups=[组名]) 展开对应工具组，"
        "再调用组内工具（组名支持中文别名，如「记忆」「通知」；已展开的组可用 disable 关闭）。"
        "领域工具组索引：\n" + capability.groups_index_text() +
        "\n能力检索指引：拿不准有什么能力（工具/外部服务/脚本/应用）时调 capability_search(关键词) 检索统一能力表，"
        "它会告诉你怎么启用/调用。"})
    # E3：内置 API 契约索引注入（本地小模型用精简版控 token；失败不阻塞主流程）
    try:
        idx = apiinfo.index_brief() if provider == "ollama" else apiinfo.index_text()
        messages.append({"role": "system", "content":
            "内置 API 权威索引（写脚本只能用这里列出的接口；拿不准就调 api_lookup 查详情）：\n" + idx})
        print("[agent] API 索引注入 %d 字符" % len(idx))
    except Exception as e:
        print("[agent] API 索引注入失败（忽略）: %s" % e)
    for turn in (history or [])[-5:]:
        u = (turn.get("user") or "").strip()
        a = (turn.get("assistant") or "").strip()
        if u:
            messages.append({"role": "user", "content": u})
        if a:
            messages.append({"role": "assistant", "content": a})
    # 断点续跑注入：续跑段的「原计划/进度/别重做」系统消息（静态段，随其余 system 前缀一起，
    # 不进每轮刷新的计划槽位）；插在用户任务前，让模型带着断点上下文读任务
    if _ckpt_resume_msg:
        messages.append({"role": "system", "content": _ckpt_resume_msg})
    messages.append({"role": "user", "content": task})

    tools_used = []   # D5 经验沉淀用：[{tool, ok}]
    fail_streak = 0   # D3 连续「整轮全失败」计数（熔断提示用）
    recent_pairs = []   # Gate 2 结果感知熔断窗口：近 6 次调用的 (语义指纹, 结果签名) 对（_finish_call 记窗）
    stall_streak = 0    # P1 think nudge v2：连续「无写入类调用且整轮结果签名与上轮重复」的停滞轮数
    prev_round_sig = None   # 上一工具轮的整轮结果签名（停滞比对基准；think 轮后重新起算）
    think_nudged = False    # P1 本 streak 只提醒一次（进展/think 后复位）
    round_i = 0
    tool_seq = 0   # P4 思维链工具条目配对 id（tool/tool_done 事件同 id 归并）
    plan_wrap_nudges = 0   # G5 计划收尾核验：未完成计划拦收尾次数（拦满 2 次才放行收尾）
    wrap_ultimatum = False   # G5 拦满后已注「最后通牒」标记（每任务最多一次，注完下轮放行）
    compress_notified = False   # G4 压缩实际发生后已告知模型标记（每任务最多一次，不每轮轰炸）
    trunc_streak = 0   # 连续 max_tokens 截断纠偏次数：第 3 次如实收尾（防纠偏死循环），正常轮清零
    # Ollama→OpenAI 回落状态（配置面 #4）：本任务至多回落一次；回落后整任务锁定 OpenAI 通道
    # （防乒乓：不再回头试本地），最终回复统一前缀 FALLBACK_NOTICE 如实告知
    _ollama_fb = False

    def _final_notice(text):
        """回落发生过时给最终回复前缀如实告知；未回落原样返回（voice_config 契约不变，只动文本）。"""
        if _ollama_fb and text:
            return ollama_llm.FALLBACK_NOTICE + text
        return text
    artifacts = []   # G6 未验证产物：[{kind,id,name,brief}]——产物工具成功登记，验证工具成功核销
    verified_script_ids = set()   # G6 本任务已试跑通过的脚本 id（create_trigger 登记豁免依据）
    verified_any = False   # G6 任一验证工具成功过（create_skill 沉淀豁免依据：流程已验证）
    artifact_nudges = 0   # G6 产物验证闸纠偏次数（拦满 2 次后放行，防死循环）
    # 副驾驶开关：仅交互通道（headless=False）顶层 agent——无头任务读了也没人听（steer 是聊天页
    # 产物），delegate 子代理不读（纠偏归主代理吸收，子任务语义不被半路改写）
    _steer_enabled = not headless and not getattr(_DELEGATE_TLS, "depth", 0)
    # 轮次/token 软预算兜底（默认全 None/0=不限，行为与旧版一致）：token 侧每轮调 LLM 前按
    # _estimate_tokens 记账估算累计，超预算不再调 LLM——软预算只拦总量止损，不硬砍单轮输出。
    _budget = _token_budget(token_budget)
    _token_spent = 0
    while True:
        taskctx.check_cancel()
        # 显式 max_rounds 硬上限（None/0=不限；失控由 30 分钟执行超时兜底）+ token 软预算：
        # 命中即不再调 LLM，走既有「做到这里」式如实收尾（复用本拦截点的沉淀结构，不新造一套）
        if max_rounds and round_i >= max_rounds:
            final = "处理步骤有点多，我先做到这里——可以追问「继续」让我接着来"
            _capture_experience(task, final, False, tools_used, round_i)
            return _final_notice(final)
        if _budget > 0 and _token_spent >= _budget:
            final = ("已达到 token 预算（估算累计 %d / 预算 %d），我先做到这里——"
                     "可以追问「继续」让我接着来" % (_token_spent, _budget))
            print("[agent] token 软预算命中（%d/%d），如实收尾" % (_token_spent, _budget))
            _capture_experience(task, final, False, tools_used, round_i)
            return _final_notice(final)
        # 副驾驶纠偏拾取（每轮一次，位置=拿到上轮工具结果、下次 LLM 调用前）：文件非空 →
        # 读完即删 → 作 user 消息注入（最高优先级，原计划让路）；缺失/失败零开销静默
        if _steer_enabled:
            _steer = _steer_take()
            if _steer:
                messages.append({"role": "user", "content":
                    "【用户中途纠偏】%s\n（这是用户在任务执行中插的话：按它调整当前做法，优先级高于原计划；"
                    "不需要停下来重新开始，完成后照常收尾）" % _steer})
                print("[agent] 副驾驶纠偏注入 %d 字" % len(_steer))
        if on_stage:
            on_stage("思考中" if round_i == 0 else "继续处理（第 %d 步）" % (round_i + 1))
        # P0 计划注入（保前缀缓存）：update_plan 写的步骤计划每轮刷新同一条 system 消息，
        # 槽位移到消息列表尾部（最新 user/工具结果之后、下次 LLM 调用前原位更新）——
        # AGENT.md/记忆/技能/API 索引等静态前缀保持不动，update_plan 不再摧毁其后全部内容的
        # 前缀缓存（旧实现钉在 messages 位置 1，每次刷新缓存全毁）。
        steps = _plan()
        if steps:
            content = _PLAN_MARKER + "\n" + _format_plan(steps) + "\n（严格按计划推进；完成/变更步骤立即调 update_plan）"
            idx = next((i for i, m in enumerate(messages)
                        if m.get("role") == "system" and str(m.get("content", "")).startswith(_PLAN_MARKER)), None)
            if idx is None:
                messages.append({"role": "system", "content": content})
            else:
                messages[idx]["content"] = content
                if idx != len(messages) - 1:
                    messages.append(messages.pop(idx))   # 同一槽挪到尾部（原位更新语义不变）
        # G4 预算化上下文压缩：估算总量（消息字符×0.8≈token）超预算才压，取代旧的 40 条硬截。
        # 两档（旧 tool 结果→一行摘要、旧 assistant 正文→首 100 字符），system/plan 永不压；
        # 关键结论应由模型随手落进 update_plan/memory——压缩只丢过程数据不丢状态
        if _estimate_tokens(messages) > _context_budget(context_budget_chars):
            # 压缩实际改动条目才告知（每任务一次）：早期证据已蒸发成摘要，对着摘要编汇总是
            # 幻觉温床——明示回读通道，让模型知道关键细节要去工作区取而不是凭印象写
            if _compress_context(messages) and not compress_notified:
                compress_notified = True
                messages.append({"role": "system", "content":
                    "提示：早期工具结果已压缩为摘要，原文细节已不在上下文。"
                    "作答/汇总别凭印象编造——关键细节可用 ws_read(ws_search) 回读工作区确认。"})
                print("[agent] 上下文已压缩，已注入压缩告知提示（本任务仅一次）")
        # G2 分级加载：每轮重建请求 schema（enable_tools/disable 可能上轮刚改展开集）；
        # MCP 外部工具按已展开 mcp 服务集过滤（默认不进 schema，mcp_test/install 验证通过就地展开）
        tools_req = _request_tool_schemas(_enabled_groups(), allowed_tools) + _mcp_enabled_tools(ext_tools)
        if _reasoning_backend:
            # S3：推理族后端不发 think schema（自带思维链，白烧轮次）；模型误调 think 时
            # _DISPATCH 仍在，执行无害（no-op 记录），不因缺 schema 报错
            tools_req = [t for t in tools_req if t["function"]["name"] != "think"]
        # token 软预算记账（估算：消息字符×0.8≈token，与 G4 压缩同一口径）——记的是本轮
        # 即将发给 LLM 的估算量，累计值下轮循环顶拦截（软预算命中走「做到这里」收尾）
        _token_spent += _estimate_tokens(messages)
        try:
            def _do_chat():
                nonlocal _ollama_fb
                # Ollama 通道回落（配置面 #4）：连接类错误（服务没起/超时/模型未 pull，判定见
                # ollama_llm.is_conn_error，与意图解析共用一份）→ 本任务一次性回落 OpenAI 通道
                # 并锁定，此后每轮直走云端不再回头试本地（防乒乓，也不吃 G1 重试名额）；
                # 推理类错误（HTTP 非 404 / 空输出等）如实上抛，不回落、不做二级回落。
                if provider == "ollama" and not _ollama_fb:
                    try:
                        return _chat_ollama(messages, ollama_url, ollama_model, on_delta,
                                            timeout_sec=timeout_sec, tools=tools_req)
                    except Exception as e:
                        if not ollama_llm.is_conn_error(e):
                            raise
                        _ollama_fb = True
                        print("[agent] Ollama 连接失败（%s: %s），本任务回落 OpenAI 通道"
                              % (type(e).__name__, e))
                        if on_stage:
                            on_stage("本地 Ollama 连不上，切回云端…")
                # openai_base_url 非空 = 自定义平台；缺省内置 MiMo 端点
                return _chat_openai(messages, api_key, on_delta,
                                    base_url=openai_base_url, model=openai_model,
                                    timeout_sec=timeout_sec, tools=tools_req,
                                    max_tokens=max_tokens)
            # G1：429/5xx/网络抖动退避重试（2s→8s→20s），不再一次抖动整任务报废
            content, calls, err = _chat_with_retry(_do_chat, on_stage=on_stage)
        except urllib.error.HTTPError as e:
            detail = openai_llm.http_err_detail(e)
            _capture_experience(task, detail, False, tools_used, round_i + 1)
            return _final_notice(detail)
        except Exception as e:
            _capture_experience(task, "大模型请求失败：%s" % e, False, tools_used, round_i + 1)
            return _final_notice("大模型请求失败：%s" % e)
        if err and err.startswith(TRUNC_ERR_PREFIX):
            # max_tokens 截断纠偏：tool_call args 是半截 JSON——一律不执行（更不是报「参数不合法」），
            # 把截断事实与拆写指令作为 tool 结果回填，让模型自我纠偏：拆成多次工具调用续写。
            # 上限：连续 2 次纠偏未恢复，第 3 次如实收尾（防纠偏死循环烧预算）；正常轮清零。
            mt = err.split(":", 1)[1]
            trunc_streak += 1
            if trunc_streak >= 3:
                final = ("输出反复超长被 max_tokens 截断（已连续 %d 次纠偏未恢复）。"
                         "已产出的部分仍然有效；建议手动拆分任务（分段写入/缩短单次输出）后重试"
                         % trunc_streak)
                print("[agent] 连续 %d 次截断纠偏未恢复，如实收尾" % trunc_streak)
                _capture_experience(task, final, False, tools_used, round_i + 1)
                return final
            if calls:
                messages.append({"role": "assistant", "content": "",
                                 "tool_calls": [{"id": c["id"], "type": "function",
                                                 "function": {"name": c["name"], "arguments": c["args_str"]}}
                                                for c in calls]})
                for c in calls:
                    messages.append({"role": "tool", "tool_call_id": c["id"], "content": json.dumps({
                        "ok": False,
                        "error": "输出被 max_tokens（当前 %s）截断，工具参数不完整、未执行。"
                                 "请把写入拆成多次工具调用：先落一个语法完整的最小骨架（占位实现/pass），再逐段填充——"
                                 "脚本：create_script/update_script 落骨架后用 patch_script 锚点补丁逐段填充；"
                                 "工作区文件：ws_write 落骨架后用 ws_edit 分段填充；"
                                 "WebApp 文件：write_webapp_file 落骨架后用 patch_webapp_file 分段填充。" % mt,
                    }, ensure_ascii=False)})
                print("[agent] max_tokens=%s 截断：%d 个工具调用未执行，已回填拆写纠偏指令（连续第 %d 次）" % (
                    mt, len(calls), trunc_streak))
            else:
                # length 但零输出（推理烧光预算/代理故障）：无半截调用可回填，
                # 注系统提示要求压缩思考、简洁作答或拆小步工具调用
                messages.append({"role": "system", "content":
                    "提示：上一轮输出被 max_tokens（当前 %s）截断，且没有产生任何可见内容"
                    "（可能在内部推理上烧光了预算）。压缩思考、直接给出简洁回答，"
                    "或把任务拆成小步工具调用分段推进。" % mt})
                print("[agent] max_tokens=%s 截断且零输出，已注入压缩输出提示（连续第 %d 次）" % (
                    mt, trunc_streak))
            round_i += 1
            continue
        if err:
            _capture_experience(task, err, False, tools_used, round_i + 1)
            return _final_notice(err)
        trunc_streak = 0   # 一轮正常完成（文本回合或工具回合）：连续截断计数清零

        if not calls:
            # G5 计划收尾核验：有计划且仍有未完成步骤时不直接收尾——注入提示让模型继续执行
            # 或说明收尾理由；拦满 2 次后第 3 次改注「最后通牒」（必须如实声明未完成项）再让
            # 模型答一轮，此后放行。拦/通牒轮同样消耗 LLM 调用——round_i 对齐实际调用数。
            # S3 证据制：标 done 但没留 evidence 的步骤收尾时视同 pending（堵「标假 done」脱困路径），
            # 注入文案给「补证据或如实说明」出口（纯查询类步骤无产物是合理的，不硬拦死）——
            # 证据不足注入计入拦截次数，拦满 2 次+通牒路径不变。
            # 证据机检（v2）：evidence 不再是文本自报就算数——路径形态查沙箱内存在性、logId 形态
            # 查桥 readLogs（_verify_evidence）；机检失败视同无 evidence（注入「产物证据核验失败」），
            # 纯文本说明放行（未机检标注）。优先级：未完成 > 缺证据 > 证据核验失败（一桶一文案）。
            steps = _plan()
            pending = [(i + 1, s) for i, s in enumerate(steps) if s.get("status") != "done"] if steps else []
            no_evidence = []      # 标 done 未留证据
            bad_evidence = []     # 留了证据但机检失败（产物不存在/不可达——编假证据视同没留）
            if steps:
                for i, s in enumerate(steps):
                    if s.get("status") != "done":
                        continue
                    ev = str(s.get("evidence") or "").strip()
                    if not ev:
                        no_evidence.append((i + 1, s))
                    elif not _verify_evidence(ev):
                        bad_evidence.append((i + 1, s))
            unclosed = pending if pending else (no_evidence if no_evidence else bad_evidence)
            # S3 子代理豁免：子代理轮次上限宝贵（{1:8,2:5}），拦截可能吃掉 3 轮——depth>0
            # 跳过拦截与最后通牒直接收尾（结论完整性由父代理评价）；证据制同样生效但只记录。
            in_delegate = bool(getattr(_DELEGATE_TLS, "depth", 0))
            if unclosed and in_delegate:
                print("[agent] 计划收尾核验：子代理（第 %d 层）豁免拦截，%d 步未闭环直接收尾" % (
                    int(getattr(_DELEGATE_TLS, "depth", 0) or 0), len(unclosed)))
            if unclosed and not in_delegate:
                pi, ps = unclosed[0]
                if plan_wrap_nudges < 2:
                    plan_wrap_nudges += 1
                    if pending:
                        hint = ("提示：计划第 %d 步「%s」未完成（共 %d 步未完成）。继续执行剩余步骤；"
                                "若确需收尾（步骤已不需要/被阻塞），先向用户说明原因再结束。"
                                % (pi, str(ps.get("text") or ""), len(pending)))
                        print("[agent] 计划收尾核验：%d 步未完成，拦下收尾（第 %d/2 次）" % (
                            len(pending), plan_wrap_nudges))
                    elif no_evidence:
                        hint = ("提示：计划第 %d 步「%s」标记完成但未留产物证据（共 %d 步缺证据）。"
                                "调 update_plan 给这些步骤补 evidence（文件路径/logId/输出摘要）；"
                                "确属无产物的纯查询步骤，收尾时如实说明做了什么、结论依据即可。"
                                % (pi, str(ps.get("text") or ""), len(no_evidence)))
                        print("[agent] 计划收尾核验：%d 步标完成缺证据，拦下收尾（第 %d/2 次）" % (
                            len(no_evidence), plan_wrap_nudges))
                    else:
                        hint = ("提示：计划第 %d 步「%s」的产物证据核验失败（证据指向的文件/logId 不存在或不可达，"
                                "共 %d 步证据核验失败）。产物要真实产出后再标 done 并留正确证据（工作区相对路径/logId）；"
                                "确属无产物的纯查询步骤，收尾时如实说明做了什么、结论依据即可。"
                                % (pi, str(ps.get("text") or ""), len(bad_evidence)))
                        print("[agent] 计划收尾核验：%d 步产物证据核验失败，拦下收尾（第 %d/2 次）" % (
                            len(bad_evidence), plan_wrap_nudges))
                    messages.append({"role": "system", "content": hint})
                    round_i += 1
                    continue
                if not wrap_ultimatum:
                    wrap_ultimatum = True
                    if pending:
                        ultimatum = ("最后通牒：计划仍有未完成步骤（首个：第 %d 步「%s」，共 %d 步未完成），"
                                     % (pi, str(ps.get("text") or ""), len(pending)))
                    elif no_evidence:
                        ultimatum = ("最后通牒：计划仍有标完成但缺产物证据的步骤（首个：第 %d 步「%s」，"
                                     "共 %d 步缺证据），" % (pi, str(ps.get("text") or ""), len(no_evidence)))
                    else:
                        ultimatum = ("最后通牒：计划仍有产物证据核验失败的步骤（首个：第 %d 步「%s」，"
                                     "共 %d 步核验失败），" % (pi, str(ps.get("text") or ""), len(bad_evidence)))
                    messages.append({"role": "system", "content":
                        ultimatum + "系统不再阻拦收尾。你的最终回答必须如实声明哪些步骤没有做完、进展停在哪"
                        "——禁止把未完成说成已完成。"})
                    print("[agent] 计划收尾核验：拦满 2 次仍 %d 步未闭环，注最后通牒后下轮放行" % len(unclosed))
                    round_i += 1
                    continue
            # G6 产物验证闸（自我验收硬化，与 G5 串联：先计划拦回、再产物拦回，互不打断）：
            # 本任务登记的产物还没被验证工具核销时不放行收尾——注入纠偏（照 G5 形态），
            # 纠偏上限 2 次后放行并打印警告（防死循环/防白名单场景没有验证工具可调用死锁）；
            # 子代理同 G5 豁免（轮次宝贵，产物核验归主代理）；零产物任务（纯问答/闲聊）零行为变化。
            if artifacts and not in_delegate:
                if artifact_nudges < 2:
                    artifact_nudges += 1
                    names = "、".join(e["brief"] for e in artifacts[:5])
                    messages.append({"role": "system", "content":
                        "提示：你创建/修改了 %s，但还没有试跑/验收——脚本用 run_script 试跑、"
                        "WebApp 用 verify_webapp 截图验收（容器内脚本可 run_webapp_script 试跑）、"
                        "MCP 服务用 mcp_test 验证；验收不过就修好再验。"
                        "若确实不需要验证，向用户说明原因。" % names})
                    print("[agent] 产物验证闸：%d 个产物未验证（%s），拦下收尾（第 %d/2 次）" % (
                        len(artifacts), names, artifact_nudges))
                    round_i += 1
                    continue
                print("[agent] 产物验证闸：纠偏满 2 次仍 %d 个产物未验证，放行"
                      "（最终回答须如实声明未验证项）" % len(artifacts))
            # 最终回答回合：对照目标收尾 + 经验沉淀
            final = (content or "").strip()
            # 拦满放行（此刻仍有未闭环步骤）的收尾：不管模型怎么谎报，经验沉淀强制未完成——
            # 假成功不进记忆，防跨会话污染（最终回答是否诚实由最后通牒兜底，记忆侧不再当真）
            completed = bool(final) and not unclosed
            if not final:
                # 空文本收尾 = 异常形态（空 completion 已在请求层抛错重试；走到这只剩自定义
                # 后端返回空文本）：如实说明状态不明，禁止「完成了」式幻觉成功
                final = "（模型结束了回合但未给出任何文字回复——任务状态不明，建议追问确认）"
            _capture_experience(task, final, completed, tools_used, round_i + 1)
            # Lab L2：任务完成率信号（召回阈值实验的 outcome；无实验时 running_for 空转零成本）
            try:
                from pyext import lab as _lab_sig
                for _lp in ("recall_strong", "recall_min"):
                    _le = _lab_sig.running_for(_lp)
                    if _le:
                        _lab_sig.record_signal(_le["id"], _lab_sig.arm_for(_le), bool(completed))
            except Exception as _lab_sig_e:
                print("[agent] Lab 完成信号记录失败（忽略）: %s" % _lab_sig_e)
            # 技能自生长（质变候选⑧）：成功任务 → 候选池（纯落盘零 LLM；编译在夜循环
            # SkillGrowScheduler→internal:skillgrow）。只收「自由任务真用了工具且全部成功」：
            # 技能模板/内部通道运行（_forced_skill/active_skill）已是系统化流程不重复收；
            # 子代理由顶层收尾统一不单收；best-effort 全兜底不炸主流程。
            if completed and tools_used and all(t["ok"] for t in tools_used) \
                    and not _forced_skill and not active_skill \
                    and not getattr(_DELEGATE_TLS, "active", False):
                try:
                    from pyext import skillgrow
                    skillgrow.harvest(task, final, tools_used, round_i + 1, source=source or "")
                except Exception as _sg_e:
                    print("[agent] 技能候选采集失败（忽略）: %s" % _sg_e)
            # P1 ACE：失败任务 → 操作手册反思（1 次 LLM 调用，best-effort；
            # delegate 子代理不反思——子任务失败由顶层收尾统一复盘，防按深度叠加成本）。
            # _PLAYBOOK_REFLECT：剧本驱动测试可 patch 关停（reflector 的额外 chat 调用会吃剧本）。
            if _PLAYBOOK_REFLECT and (not completed or any(not t["ok"] for t in tools_used)) \
                    and not getattr(_DELEGATE_TLS, "active", False):
                def _reflect_chat(msgs):
                    # tools=[]=显式无工具面（自由文本 JSON 输出）；max_tokens 4096——
                    # 推理族后端的 600 会被思维链烧光致反思系统性零产出（2026-09 普查 #4/#5）
                    # 回落已发生过则跟随 openai 通道（本地已证连不上，不再白试）
                    if provider == "ollama" and not _ollama_fb:
                        return _chat_ollama(msgs, ollama_url, ollama_model, lambda _d: None,
                                            timeout_sec=timeout_sec, tools=[])
                    return _chat_openai(msgs, api_key, lambda _d: None,
                                        base_url=openai_base_url, model=openai_model,
                                        timeout_sec=timeout_sec, tools=[], max_tokens=4096)
                _playbook_reflect(task, final, completed, tools_used, _reflect_chat)
            return _final_notice(final)

        # 工具回合的正文不是最终回答：搬进思维链（思考条目），并清空回复区流式残留
        if content and content.strip():
            _emit_ui("step", kind="thought", text=content.strip()[:500])
        _emit_ui("stream", content="")

        # 工具回合：assistant 消息带 tool_calls 回填，逐个执行后 tool 消息回填。
        # 项9 同轮 delegate 真并发：本轮 delegate ≥2 时丢 worker 线程并发跑（全局
        # _DELEGATE_MAX_CONCURRENT 闸在 _ti_delegate 内复用），非 delegate 工具保持串行语义；
        # 全部 join 后按调用序收尾回填，再进下一轮。worker 线程必须透传任务上下文——
        # _RUN_CFG_TLS（LLM 配置）/taskctx（日志归属）/_DELEGATE_TLS（委派层级）都是线程本地，
        # _ti_delegate 在 worker 里读它们（与 _ti_delegate 透传子代理线程同套路）。
        messages.append({"role": "assistant", "content": content or "",
                         "tool_calls": [{"id": c["id"], "type": "function",
                                         "function": {"name": c["name"], "arguments": c["args_str"]}}
                                        for c in calls]})
        _concurrent_delegate = sum(1 for c in calls if c["name"] == "delegate") > 1
        _async_boxes = []   # [(call_index, thread, box, seq)]——并发 delegate 的待收尾清单
        _round_results = [None] * len(calls)   # 各调用回填文本暂存（协议序=调用序，末尾统一落 messages）
        _round_sigs = [None] * len(calls)   # 各调用结果签名暂存（熔断记窗 + think nudge 停滞比对用）
        _deferred_recall = []   # 工具失败补救提示先暂存，待 tool 消息全部回填后再并入 messages
        _loop_cfg = getattr(_RUN_CFG_TLS, "kwargs", None)
        _loop_log = taskctx.get()
        _loop_dlg_active = bool(getattr(_DELEGATE_TLS, "active", False))
        _loop_dlg_depth = int(getattr(_DELEGATE_TLS, "depth", 0) or 0)

        def _async_delegate(i, c, seq):
            box = {}

            def _job():
                if _loop_cfg is not None:
                    _RUN_CFG_TLS.kwargs = _loop_cfg
                if _loop_dlg_active:
                    _DELEGATE_TLS.active = True
                if _loop_dlg_depth:
                    _DELEGATE_TLS.depth = _loop_dlg_depth
                if _loop_log:
                    taskctx.bind_thread(_loop_log)
                try:
                    box["result"] = _exec_tool(c["name"], c["args_str"], allowed_tools, ext_dispatch)
                except Exception as e:  # _exec_tool 契约不抛；兜底防 worker 静默死
                    box["result"] = _with_recoverable({"ok": False, "error": "%s: %s" % (c["name"], e)})
                finally:
                    if _loop_log:
                        taskctx.unbind_thread()

            th = threading.Thread(target=_job, daemon=True,
                                  name="agent-tool-delegate-%d" % i)
            _async_boxes.append((i, th, box, seq))
            th.start()

        def _finish_call(i, c, result, seq):
            """工具调用收尾（熔断记窗/计划/思考特殊处理、留痕、摘要上屏、回填文本暂存）——
            串行工具在执行后立即收尾；并发 delegate 在 join 后按调用序收尾。
            tool 消息本身不在此落 messages——协议序=调用序，统一在本轮末尾按序回填。"""
            nonlocal think_nudged, verified_any
            if c["name"] == "update_plan":
                try:
                    _ps = json.loads(c["args_str"] or "{}").get("steps", [])
                    # P4 计划条目：结构化上屏（思维链内原位更新，不追加新条目）
                    _emit_ui("step", kind="plan", steps=[
                        {"text": str(s.get("text") or ""), "status": str(s.get("status") or "pending")}
                        for s in _ps][:20])
                except Exception:
                    pass
            # Gate 2 结果感知熔断：拿到结果后才记 （指纹,签名) 对入窗——结果证明无进展才熔
            # （同错重试/轮询无进展第 3 次）；成功的写类调用（补丁逐段填充等）永不熔。
            # 被熔时调用已执行（结果才知道是否无进展），回填结果替换为熔断错误强制换路。
            sig = _result_signature(result, c["name"])
            _round_sigs[i] = sig
            brk = _gate_breaker(c["name"], c["args_str"], sig, bool(result.get("ok")), recent_pairs)
            if brk is not None:
                # 熔断不走 _exec_tool 包装层，此处手动过 G7 契约（recoverable=False，重试无意义）
                result = _with_recoverable(brk)
            # 飞轮 P1：工具失败/熔断换路 → 二次检索（强相关才注入，防 token 爆炸）
            if not bool(result.get("ok")) or brk is not None:
                try:
                    _secondary_recall(messages, c["name"], bool(result.get("ok")),
                                      deferred=_deferred_recall)
                except Exception:
                    pass
            if c["name"] == "think":
                think_nudged = False
                try:
                    _th = json.loads(c["args_str"] or "{}").get("thought", "")
                    if _th:
                        _emit_ui("step", kind="thought", text=str(_th)[:500])
                        # P5：思考落盘（独立 thoughts 空间，可检索回放；此前工具自称「已记录」
                        # 实则哪里都不存，内容只活在 arguments 里）。best-effort 不阻塞主路径。
                        try:
                            from pyext import dspace as _dspace
                            _dspace.append("thoughts", {
                                "text": str(_th)[:500], "task": (task or "")[:120],
                                "delegate": bool(getattr(_DELEGATE_TLS, "active", False)),
                            })
                        except Exception:
                            pass
                except Exception:
                    pass
                # nudge 已被采纳：从上下文移除过时提醒
                messages[:] = [m for m in messages if not str(m.get("content", "")).startswith("提示：连续多轮没有实质进展")]
            tools_used.append({"tool": c["name"], "ok": bool(result.get("ok"))})
            # G6 产物追踪（自我验收硬化）：产物工具成功 → 登记未验证产物；验证工具成功 → 核销。
            # 被 Gate 2 熔断替换的错误结果 ok=False 天然不登记/不核销；追踪异常不炸主流程。
            try:
                if bool(result.get("ok")) and (
                        c["name"] in _ARTIFACT_REG_TOOLS or c["name"] in _ARTIFACT_VERIFY_TOOLS):
                    _ad = json.loads(c["args_str"] or "{}")
                    if not isinstance(_ad, dict):
                        _ad = {}
                    if c["name"] in _ARTIFACT_VERIFY_TOOLS:
                        verified_any = True
                        _cleared = _artifact_verify(c["name"], _ad, result, artifacts, verified_script_ids)
                        if _cleared:
                            print("[agent] 产物验收：%s 核销 %s" % (
                                c["name"], "、".join(e["brief"] for e in _cleared)))
                    else:
                        _entry = _artifact_register(c["name"], _ad, result,
                                                    verified_script_ids, verified_any)
                        if _entry:
                            artifacts.append(_entry)
                            print("[agent] 产物登记：%s（待验证，共 %d 个）" % (_entry["brief"], len(artifacts)))
            except Exception as e:
                print("[agent] 产物追踪异常（忽略）: %s" % e)
            # P4：工具结果摘要上屏（思维链工具条目收尾；on_stage 同步喂悬浮卡片状态行）
            _brief = _brief_result(result, c["name"])
            if on_stage:
                on_stage(_brief)
            _emit_ui("step", kind="tool_done", id=seq, name=c["name"], ok=bool(result.get("ok")), brief=_brief)
            _round_results[i] = _gate_shape_result(result, c["name"])   # Gate 5 结果塑形统一出口

        for i, c in enumerate(calls):
            if on_stage:
                on_stage("正在执行：%s" % _tool_label(c["name"]))
            tool_seq += 1
            _emit_ui("step", kind="tool", id=tool_seq, name=c["name"], label=_tool_label(c["name"]))
            print("[agent] 工具调用 %s %s" % (c["name"], (c["args_str"] or "")[:120]))
            # Gate 2 结果感知熔断已挪到 _finish_call（拿到结果后记窗判定）——执行前不再拦：
            # 结果证明无进展才熔，成功的写类调用（同脚本逐段补丁/轮询结果各异）不再被误熔。
            if _concurrent_delegate and c["name"] == "delegate":
                _async_delegate(i, c, tool_seq)   # 并发通道：启动后先走，收尾在全部 join 后统一做
            else:
                _finish_call(i, c, _exec_tool(c["name"], c["args_str"], allowed_tools, ext_dispatch), tool_seq)
        # 并发 delegate 全部 join（阻塞语义与单 delegate 时一致），按调用序收尾
        for i, th, box, seq in _async_boxes:
            th.join()
            _finish_call(i, calls[i], box.get("result") or _with_recoverable(
                {"ok": False, "error": "delegate 并发执行异常：结果丢失"}), seq)
        # tool 消息严格按调用序回填（协议序=调用序；并发完成序不影响消息序）
        for i, c in enumerate(calls):
            messages.append({"role": "tool", "tool_call_id": c["id"],
                             "content": _round_results[i] or "{\"ok\": false, \"error\": \"工具结果缺失\"}"})
        # 补救提示必须在全部 tool 回填之后追加：assistant(tool_calls)→tool… 必须连续配对。
        messages.extend(_deferred_recall)

        # D3 熔断提示：连续两轮工具全失败 → 注入系统提示，防止在死路上重复重试
        if calls and all(not t["ok"] for t in tools_used[-len(calls):]):
            fail_streak += 1
            if fail_streak >= 2:
                # P5：注入前移除上一条同类提示——反复失败时同文 system 消息不再无限堆积
                messages[:] = [m for m in messages
                               if not str(m.get("content", "")).startswith("提示：工具已连续多轮失败")]
                messages.append({"role": "system", "content":
                    "提示：工具已连续多轮失败。停止用相同参数重试，调 think 重新评估方案，"
                    "或直接向用户如实说明障碍与已尝试的路径。"})
                fail_streak = 0
        else:
            fail_streak = 0
        # P1 think nudge v2（停滞检测替代轮次计数）：连续 2 轮「无写入类工具调用（写面一个没动）
        # 且整轮结果签名与上轮重复」才提醒——量的是卡壳不是时间，顺畅推进（有写面动作/结果在变）
        # 不打扰。每 streak 只提示一次（进展打断或 think 后复位才允许再提示）；
        # S3：推理族后端 think 已摘除，nudge 自然失效（不提醒调一个不在 tools 里的工具）。
        if calls:
            if any(c["name"] == "think" for c in calls):
                stall_streak = 0
                prev_round_sig = None   # think=主动梳理：停滞重新起算（不与 think 前的签名比较）
            else:
                sig_tuple = tuple(_round_sigs)
                if any(_is_write_tool(c["name"]) for c in calls) or sig_tuple != prev_round_sig:
                    if stall_streak:
                        stall_streak = 0
                        think_nudged = False   # 停滞被进展打断=新 streak：允许再次提示
                else:
                    stall_streak += 1
                    if stall_streak >= 2 and not think_nudged and not _reasoning_backend:
                        # 先删旧条再注入（同 D3 纪律——「卡壳→进展→再卡壳」循环下同文 system 消息无限堆积，
                        # 且 system 消息压缩豁免会一直吃预算；2026-09 普查低危 #L3）
                        messages[:] = [m for m in messages if not str(m.get("content", "")).startswith(
                            "提示：连续多轮没有实质进展")]
                        messages.append({"role": "system", "content":
                            "提示：连续多轮没有实质进展（查询结果与之前重复、没有任何写入动作），疑似卡壳。"
                            "调 think 梳理「进展/卡点/下一步」换一种做法，"
                            "并用 update_plan 刷新计划状态——长任务靠计划锚定不靠记忆。"})
                        think_nudged = True
                prev_round_sig = sig_tuple
        round_i += 1




# ─── P4 富事件 + 工具结果摘要（追加） ───

# 压缩后的 arguments 占位（合法 JSON 字符串；tool_call id/name 保留可配对）
_ARGS_COMPRESSED = "{\"_compressed\":true}"

# （_BREAKER_EXEMPT 已收进上方 _tool_gateway 区段 Gate 2，与熔断闸同处维护）

def _emit_ui(type_, **data):
    """P4 富事件：工具结果/思考/计划实时上屏。走 __PA__ JSON 通道（Phase 3 已建）。
    G3：delegate 子代理线程的事件带 delegate=true 来源标记（与主 agent 事件流区分）。
    A1：任务上下文中附 log 归属字段（并发 internal: 分流；Kotlin 消费端按 log 过滤，
    无上下文的旧形状不变）。"""
    data["type"] = type_
    if getattr(_DELEGATE_TLS, "active", False):
        data["delegate"] = True
    lid = taskctx.get()
    if lid:
        data["log"] = lid
    print("__PA__" + json.dumps(data, ensure_ascii=False), flush=True)


def _brief_result(result, tool_name):
    """工具结果摘要（一行，上屏+上下文压缩用）：✓/✗ + 中文标签 + 关键数据。
    list 类结果（实体列表键命中，对照各 list_* 工具真实返回结构）→「名称:id」紧凑表：
    实体 id/pk 不丢，压缩后模型仍能跟进 get/run/toggle，不再是一句话丢全部定位信息。
    读取类结果（ws_read 等 path+content 键）：路径必保 + 内容留头 100 字符——压缩后
    仍能定位回读，不再是「✓ 读工作区文件」路径内容全丢。"""
    label = _TOOL_LABELS.get(tool_name, tool_name)
    if result.get("error"):
        return "✗ %s: %s" % (label, str(result["error"])[:80])
    for key in _ENTITY_KEYS:
        v = result.get(key)
        if isinstance(v, list) and v:
            brief = _entity_brief(v)
            if brief:
                return "✓ %s: %s" % (label, brief)
    pv, cv = result.get("path"), result.get("content")
    if pv is not None or cv is not None:
        brief = str(pv) if pv else ""
        if cv is not None and str(cv).strip():
            cv = str(cv)
            brief += ("\n" if brief else "") + cv[:100] + ("…" if len(cv) > 100 else "")
        return "✓ %s: %s" % (label, brief) if brief else "✓ %s" % label
    for key in ("count", "total", "output", "message", "data", "time"):
        v = result.get(key)
        if v is not None and str(v).strip():
            return "✓ %s: %s" % (label, str(v)[:80])
    return "✓ %s" % label


# 高频实体列表键（扫各工具返回结构挑真实存在的键）：scripts=list_scripts、devices=list_devices、
# workflows/triggers/nodes/panels/sessions=AgentApi 同名桥、apps=list_webapps、services=svc_list、
# goals=goal_list、items=memory_search/vdb_search/vdb_scan/device_capabilities、skills 预留、
# logs=read_logs 列表模式（轮询盯日志的结果签名靠它感知变化）
_ENTITY_KEYS = ("scripts", "devices", "workflows", "triggers", "nodes", "panels",
                "apps", "services", "goals", "sessions", "skills", "items", "logs")
# 条目显示名/标识字段候选（按序取首个非空）：triggers 无 name 退 type；webapps 以 appId 为标识
_ENTITY_NAME_KEYS = ("name", "title", "appId", "type", "exposeName", "key", "content", "text")
_ENTITY_ID_KEYS = ("id", "pk", "appId", "path")


def _entity_brief(items, total_limit=600):
    """list 类结果 →「名称:id」紧凑表：每项 ≤80 字符、总长 ≤600（超出「…等N项」收尾）。"""
    parts = []
    used = 0
    for it in items:
        if not isinstance(it, dict):
            continue
        name = next((str(it[k]) for k in _ENTITY_NAME_KEYS if it.get(k) not in (None, "")), "")
        ident = next((str(it[k]) for k in _ENTITY_ID_KEYS if it.get(k) not in (None, "")), "")
        name = " ".join(name.split())
        # 每项 ≤80 字符：超长只裁名称段，标识（id/pk/appId）必须完整保住
        entry = ("%s:%s" % (name[:max(0, 80 - len(ident) - 1)], ident)) if ident else name[:80]
        if not entry:
            continue
        if used + len(entry) + 2 > total_limit:
            parts.append("…等%d项" % len(items))
            break
        parts.append(entry)
        used += len(entry) + 2
    return "、".join(parts)


# ─── G4 token 预算化上下文压缩 ───

_CONTEXT_BUDGET_CHARS = 60000  # 默认预算（单位=估算 token：消息字符数×0.8，中英混排粗算）


def _context_budget(override=None):
    """预算解析链：显式参数（>0）> pyext.store 键 agent_context_budget > 内置 60000。
    ⚠️ 与 resolve_max_tokens 同思路：设置页暂无 UI 通道，调参经 store.set 或 run() 显式传。"""
    try:
        v = int(override or 0)
        if v > 0:
            return v
    except (TypeError, ValueError):
        pass
    try:
        from . import store
        v = int(store.get("agent_context_budget") or 0)
        if v > 0:
            return v
    except Exception:
        pass
    return _CONTEXT_BUDGET_CHARS


_TOKEN_BUDGET_DEFAULT = 0   # 止损软预算内置默认 0=不限（防回归：默认行为与旧版「只压不砍」一致）


def _token_budget(override=None):
    """止损软预算解析链：显式参数（>0）> pyext.store 键 agent_token_budget > 内置 0（不限）。
    与 _context_budget 同思路（设置页暂无 UI 通道，调参经 store.set 或 run() 显式传）；
    语义不同：_context_budget 管「上下文多大会被压缩」（单点尺寸），本预算管「整任务估算
    累计token 的止损线」（run() 主循环每轮记账，超了不再调 LLM，走「做到这里」式收尾）。"""
    try:
        v = int(override or 0)
        if v > 0:
            return v
    except (TypeError, ValueError):
        pass
    try:
        from . import store
        v = int(store.get("agent_token_budget") or 0)
        if v > 0:
            return v
    except Exception:
        pass
    return _TOKEN_BUDGET_DEFAULT


def _estimate_tokens(messages):
    """G4 粗估：消息正文字符合计 ×0.8（中英混排≈1 token/字，打八折当 token 数）。
    P5 修正：tool_calls 的 arguments（create_script 代码块、think 思考原文等）同样占真实
    上下文——此前不计账，长任务真实 token 无限膨胀而估算不动，晚期直接撞模型上限 400。"""
    total = 0
    for m in messages:
        c = m.get("content")
        if isinstance(c, str):
            total += len(c)
        for tc in m.get("tool_calls") or []:
            fn = tc.get("function") or {}
            total += len(fn.get("arguments") or "")
    return int(total * 0.8)


def _compress_context(messages, keep_last=12):
    """G4 两档压缩（原位改 messages；仅在估算总量超预算时由 run() 触发）：
    ① 保留区外的旧 tool 结果 → _brief_result 一行摘要（✓/✗+关键数据，比截 200 字符更保信息）；
    ② 保留区外的旧 assistant 正文 → 首 100 字符+「…（早期内容已压缩）」；
    ③ 保留区外的旧 tool_calls arguments → 占位符（调用已执行完毕，参数原文无需回放；
       id/name 保留，tool_call_id 配对不破坏，不会引发 API 400）。
       S3 豁免：think 的思考原文不占位——它是最不该压的锚点（压缩时恰是最需要锚定之时）。
    system/plan 消息永不压（原位注入语义不破坏）。幂等：带标记的条目不重压。
    返回改动条数（0=什么都没压）——run() 据此决定是否向模型注入压缩告知提示。"""
    if len(messages) <= keep_last:
        return 0
    # tool_call_id → 工具名（摘要要中文标签；从 assistant 的 tool_calls 回填里建映射）
    id2name = {}
    for m in messages:
        for tc in m.get("tool_calls") or []:
            fn = tc.get("function") or {}
            if tc.get("id") and fn.get("name"):
                id2name[tc["id"]] = fn["name"]
    cutoff = len(messages) - keep_last
    changed = 0
    for i in range(cutoff):
        m = messages[i]
        role = m.get("role")
        c = m.get("content") or ""
        if role == "tool" and len(c) > 240 and not c.endswith("（早期结果已压缩）"):
            brief = None
            try:
                brief = _brief_result(json.loads(c), id2name.get(m.get("tool_call_id"), "tool"))
            except Exception:
                brief = None
            # 实体紧凑表可能比短原文更长（小列表）——压缩只缩不胀，否则退回截 200
            if brief and len(brief) >= len(c):
                brief = None
            m["content"] = (brief or c[:200]) + "（早期结果已压缩）"
            changed += 1
        elif role == "assistant" and len(c) > 160 and not c.endswith("（早期内容已压缩）"):
            m["content"] = c[:100] + "…（早期内容已压缩）"
            changed += 1
        if role == "assistant":
            for tc in m.get("tool_calls") or []:
                fn = tc.get("function") or {}
                # S3 豁免：think 思考原文保留——最需要锚定时它不该蒸发
                if fn.get("name") != "think" and len(fn.get("arguments") or "") > 400:
                    fn["arguments"] = _ARGS_COMPRESSED
                    changed += 1
    return changed


def _has_preference_signal(task, answer):
    """偏好/新知识信号检测（飞轮 P2）：成功任务里含这些线索才值得沉淀（非流水账）。

    信号：
    - 用户纠正/偏好词：以后/下次/记得/别用/不要再/以后都/习惯/偏好/以后要/以后别
    - 回答里带结论性知识：原因是/原理是/规则是/注意/关键/结论
    返回 True=有信号（值得沉淀）/ False=纯流水（跳过）。
    """
    combined = ((task or "") + " " + (answer or "")).lower()
    pref_words = ["以后", "下次", "记得", "别用", "不要再", "以后都", "习惯",
                  "偏好", "以后要", "以后别", "从今", "今后"]
    know_words = ["原因是", "原理是", "规则是", "注意", "关键", "结论", "本质是", "本质上"]
    return any(w in combined for w in pref_words + know_words)


def _playbook_capture_success(task, tools_used):
    """成功任务轻量手册沉淀（飞轮 P2，无 LLM）：从 tools_used 抽一条 strategy。
    只在成功任务走（失败走 _playbook_reflect 的 LLM 版），≤1 条防膨胀。"""
    try:
        from pyext import playbook
        # 用过的工具链 → 一句话打法
        tool_names = [t.get("tool") for t in (tools_used or []) if t.get("tool")]
        if not tool_names or len(tool_names) < 2:
            return  # 单工具不算「打法」
        # 取前 3 个工具拼打法
        chain = "→".join(dict.fromkeys(tool_names[:3]))
        text = "打法：%s" % chain
        playbook.merge_ops([{"action": "add", "cat": "strategy", "text": text}],
                           src="success")
    except Exception:
        pass


def _capture_experience(task, answer, completed, tools_used, rounds):
    """D5 任务经验自动沉淀（飞轮 P2 扩：失败全记，成功选择性记）——
    - 失败（completed=false 或有失败工具）→ 全记（S1b，kind=experience）
    - 成功但含偏好/新知识信号 → 记（kind=knowledge，防刷流水账）
    - 成功无信号 → 跳过（S1b 证明流水账稀释召回）
    失败记录结构化：任务 / 失败工具 / 未完成步骤 / 原因摘要；content 截 _EXP_CONTENT_CHARS。
    best-effort 不影响主流程。"""
    fail_tools = [t["tool"] for t in tools_used if not t["ok"]]
    is_fail = (not completed) or bool(fail_tools)
    # 飞轮 P2：成功且无偏好信号 → 跳过；成功有信号 → 记 knowledge
    if completed and not fail_tools:
        # S5 补缺：成功且真用了工具 → 记共同经历（rapport shared_task；去重/每日上限在 rapport 层）——best-effort
        try:
            from pyext import rapport as _rapport
            _shared_text = (task or "").strip()[:40]
            if tools_used and _shared_text:
                _rapport.add_shared(_shared_text, kind="task")
        except Exception as e:
            print("[agent] 共同经历记录失败（忽略）: %s" % e)
        if not _has_preference_signal(task, answer):
            print("[agent] 任务成功且无偏好信号，经验沉淀跳过")
            return
        # 成功 + 信号 → 记 knowledge（偏好/新知识）
        try:
            body = ((answer or "").strip() or (task or "").strip())[:120]
            if body:
                memdb.db().remember(
                    "knowledge",
                    "要点：%s" % body,
                    {"completed": True, "rounds": rounds,
                     "tools": [t["tool"] for t in tools_used], "src": "success_signal"}
                )
                print("[agent] 成功偏好/知识已沉淀（信号命中）")
        except Exception as e:
            print("[agent] 成功沉淀失败（忽略）: %s" % e)
        # 成功也走轻量手册（无 LLM：从 tools_used 抽 strategy）
        try:
            _playbook_capture_success(task, tools_used)
        except Exception:
            pass
        return
    try:
        plan = _plan()
        undone = [str(s.get("text")) for s in (plan or [])
                  if s.get("status") != "done" and s.get("text")]
        # 任务段先截 60：总长 150 的帽子留给结构化字段（失败工具/未完成步骤/原因摘要），长任务名不挤占
        parts = ["任务：%s" % (task or "").strip()[:60]]
        if fail_tools:
            parts.append("失败工具：%s" % "、".join(fail_tools))
        if undone:
            parts.append("未完成步骤：%s" % "；".join(undone[:3]))
        parts.append("原因摘要：%s" % ((answer or "").strip() or "（无回答）"))
        content = "｜".join(parts)[:_EXP_CONTENT_CHARS]
        meta = {"completed": completed, "rounds": rounds,
                "tools": [t["tool"] for t in tools_used],
                "fail_tools": fail_tools}
        if plan:
            meta["plan_total"] = len(plan)
            meta["plan_done"] = sum(1 for s in plan if s.get("status") == "done")
        memdb.db().remember("experience", content, meta)
        print("[agent] 失败经验已沉淀（completed=%s, fail_tools=%d, rounds=%d）" % (
            completed, len(fail_tools), rounds))
    except Exception as e:
        print("[agent] 经验沉淀失败（忽略）: %s" % e)


def _extract_json_obj(text):
    """从 LLM 回复里挖首个括号配平的 JSON 对象（容忍前言/尾巴；配平失败/解析失败 → None）。
    简化配平不处理字符串内花括号（reflector 输出契约不含字面 {}，够用且宁缺毋滥）。"""
    start = str(text or "").find("{")
    if start < 0:
        return None
    depth = 0
    for i in range(start, len(text)):
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                try:
                    return json.loads(text[start:i + 1])
                except Exception:
                    return None
    return None


def _playbook_reflect(task, answer, completed, tools_used, chat):
    """P1 ACE Reflector（失败任务 1 次 LLM 调用，best-effort 不影响主流程）：
    从失败轨迹提炼 ≤2 条「怎么干活」的教训进操作手册（playbook.merge_ops 增量合并去重）。
    - 门槛与 _capture_experience 同规：completed=false（烂尾）或存在失败工具才反思；
    - chat：主循环注入的同配置 LLM 调用（messages → (content, calls, err)），无工具面；
    - 输出契约：{"lessons":[{"cat":"pitfall|strategy|tool_trait|user_pref","text":"≤60字"}]}，
      提炼不出就 {"lessons":[]}（诚实零产出，不硬编）；
    - 与 _capture_experience 的分工：记忆库记「这次发生了什么」（流水），手册记「下次怎么避坑」（打法）。"""
    fail_tools = [t["tool"] for t in tools_used if not t["ok"]]
    if completed and not fail_tools:
        return
    try:
        from pyext import playbook
        # 给 reflector 看既有相关条目：能重申/更新就别制造重复（merge_ops 还有一道归一化去重兜底）
        existing = playbook.select(task, topn=4)
        existing_lines = "\n".join("- [%s] %s" % (playbook.CATS[e["cat"]], e["text"]) for e in existing)
        prompt = (
            "你是 agent 的复盘员。下面是一次失败的自动化任务，请提炼「下次怎么避免失败」的教训，"
            "写进操作手册。规则：\n"
            "1. 最多 2 条，每条 ≤60 字，必须可操作（指明哪个工具/哪个步骤/什么形态），禁止「以后要仔细」式废话；\n"
            "2. cat 四选一：pitfall=踩坑（某工具/操作失败模式）、strategy=有效打法、tool_trait=工具或端点习性、user_pref=用户偏好；\n"
            "3. 与既有手册条目语义重复的不要重复造（可在既有基础上措辞，系统会自动去重）；\n"
            "4. 提炼不出有价值的教训就返回空 lessons（诚实零产出）。\n"
            "只返回 JSON：{\"lessons\":[{\"cat\":\"...\",\"text\":\"...\"}]}\n\n"
            "任务：%s\n失败工具：%s\n收尾回答（尾）：%s\n既有手册相关条目：\n%s"
            % (str(task or "")[:200],
               "、".join(fail_tools[:5]) if fail_tools else "（无直接失败工具——任务未完成收尾）",
               str(answer or "")[-400:], existing_lines or "（无）"))
        content, _calls, err = chat([{"role": "user", "content": prompt}])
        if err or not content:
            print("[playbook] reflector 调用失败（%s），跳过" % (err or "空回复"))
            return
        data = _extract_json_obj(content) or {}
        lessons = data.get("lessons") or []
        ops = [{"action": "add", "cat": l.get("cat"), "text": l.get("text")}
               for l in lessons if isinstance(l, dict)]
        if not ops:
            print("[playbook] reflector 零产出（无值得记的教训）")
            return
        stats = playbook.merge_ops(ops)
        print("[playbook] 反思入库：%s" % stats)
    except Exception as e:
        print("[playbook] reflector 异常（忽略）: %s" % e)


def _tool_label(name):
    """工具名 → 阶段行中文标签（悬浮卡片/聊天页步骤展示用；标签统一来自注册表，一处维护）。"""
    return _TOOL_LABELS.get(name) or name


# ─── 自我实验（Lab）参数覆盖重放：进程启动应用 store 持久覆盖（lab.adopt 写入）。
# 无覆盖时逐字节等于默认值（apply 空转）；可实验面 = lab.PARAMS 白名单（确认分级/
# 工具白名单/五道闸不在其中——结构性不可实验，见 tools/tests/test_lab.py）。 ───
try:
    from pyext import lab as _lab_overrides
    _lab_overrides.apply_overrides()
except Exception as _lab_e:
    print("[agent] Lab 参数覆盖加载失败（忽略）: %s" % _lab_e)
