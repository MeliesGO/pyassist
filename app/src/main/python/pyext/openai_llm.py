# openai_llm.py —— OpenAI 兼容 LLM 意图解析：把语音识别出的指令文本解析为结构化意图 JSON。
# 调用方向：Python → OpenAI 兼容 API（HTTPS）。缺省端点为 MiMo 云端（复用 pyext.mimo_tts 的内置 Key，
# 零配置可用）；设置页配置自定义平台（DeepSeek/通义/OpenAI 等）后走自定义 base_url/model/key。
#
# 用法：
#   from pyext import openai_llm
#   r = openai_llm.parse_intent("运行签到脚本", [{"id":3,"name":"签到","description":"每日签到"}])
#   # r = {"intent":"run_script","script_id":3,"script_name":"签到","parameters":{},"response_text":"好的，正在运行签到脚本"}
import json
import re
import urllib.request
import urllib.error

from . import mimo_tts

DEFAULT_MODEL = "mimo-v2.5"
_TIMEOUT = 40  # mimo-v2.5 是推理模型（带 reasoning_content），首响比常规模型慢，留足余量
_DEFAULT_MAX_TOKENS = 16384  # agent/codegen 长代码输出下限：不显式给时服务端按默认上限截断，长 JSON 被拦腰切断


def resolve_max_tokens(override=None):
    """max_tokens 解析链：显式 override（>0）> pyext.store 键 agent_max_tokens > 内置 16384。
    ⚠️ 文档外决策：设置页/voice_config 暂无该键的 Kotlin 侧通道（timeout_sec 走 voice_config，
    本任务不动 Kotlin），调大只能经脚本 store.set("agent_max_tokens", N) 或改库文件。"""
    try:
        v = int(override or 0)
        if v > 0:
            return v
    except (TypeError, ValueError):
        pass
    try:
        from . import store
        v = int(store.get("agent_max_tokens") or 0)
        if v > 0:
            return v
    except Exception:
        pass
    return _DEFAULT_MAX_TOKENS


def chat_url(base_url=None):
    """解析 chat completions 端点：base_url 非空时取其 /chat/completions，缺省 MiMo 云端。"""
    b = (base_url or "").strip().rstrip("/")
    return (b + "/chat/completions") if b else mimo_tts.MIMO_API_URL


def resolve_api_key(api_key=None, base_url=None):
    """Key 解析：显式 Key 优先；缺省端点（MiMo 云端）回落桥接内置 Key；
    自定义端点空 Key 返回 ""（不发送鉴权头，兼容无鉴权的本地服务如 LM Studio）。"""
    if api_key:
        return api_key
    if not (base_url or "").strip():
        return mimo_tts._get_api_key(None)
    return ""


def auth_headers(api_key=None, base_url=None):
    """构造请求头：有 Key 时同时发 Authorization: Bearer（OpenAI 标准）与 api-key（MiMo/Azure 风格），
    服务端忽略不认识的头，两种鉴权风格一次覆盖；无 Key 只发 Content-Type。"""
    key = resolve_api_key(api_key, base_url)
    h = {"Content-Type": "application/json"}
    if key:
        h["Authorization"] = "Bearer " + key
        h["api-key"] = key
    return h


def _read_err_body(e):
    """读 HTTPError 响应体（只读得到一次，挂到 e.body_text 上供上层复用）。"""
    body = ""
    try:
        body = e.read().decode("utf-8", errors="ignore")
    except Exception:
        pass
    e.body_text = body
    return body


# 已知不支持 temperature 参数的端点（Kimi K 系列等），进程内记忆：命中后请求直接略去该字段
_NO_TEMP_ENDPOINTS = set()


def post_chat(url, payload, headers, timeout):
    """POST /chat/completions 兼容请求（调用方向：Python → OpenAI 兼容端点），返回响应对象。
    端点 400 且报错指向 temperature（如 Kimi K 系列只允许 temperature=1）时自动去掉该字段重试一次，
    并记住该端点——同进程后续请求直接略去 temperature，省一次注定失败的往返。
    抛出的 HTTPError 上挂 body_text 属性（服务端错误原文），供上层拼诊断文案。"""
    if url in _NO_TEMP_ENDPOINTS and "temperature" in payload:
        payload = {k: v for k, v in payload.items() if k != "temperature"}
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        body = _read_err_body(e)
        if e.code == 400 and "temperature" in body and "temperature" in payload:
            print("[openai_llm] 端点拒绝 temperature 参数，去掉后重试：%s" % body[:120])
            _NO_TEMP_ENDPOINTS.add(url)
            payload = {k: v for k, v in payload.items() if k != "temperature"}
            data = json.dumps(payload).encode("utf-8")
            req = urllib.request.Request(url, data=data, method="POST", headers=headers)
            try:
                return urllib.request.urlopen(req, timeout=timeout)
            except urllib.error.HTTPError as e2:
                _read_err_body(e2)
                raise
        raise


def http_err_detail(e, prefix="大模型接口错误"):
    """HTTPError → 用户可读诊断：HTTP 码 + 服务端错误原文截断（400 类参数错误靠它定位）。"""
    body = (getattr(e, "body_text", "") or "").replace("\n", " ").strip()
    msg = body
    try:
        msg = json.loads(body).get("error", {}).get("message") or body
    except Exception:
        pass
    tail = ("：" + msg[:150]) if msg else ""
    return "%s HTTP %s%s" % (prefix, e.code, tail)


def parse_intent(command, scripts, api_key=None, running="", workflows=None, history=None, on_delta=None,
                 screen=None, memory=None, base_url=None, model=None, timeout_sec=None):
    """解析语音指令为结构化意图。

    Args:
        command: 语音识别出的指令文本
        scripts: 可选脚本列表 [{"id": int, "name": str, "description": str}]
        api_key: API Key；缺省端点下 None/空串用内置 Key，自定义端点空串则不发送鉴权头
        running: 当前正在运行的脚本名（"" 表示无），供 query_status 作答
        workflows: 可选工作流列表 [{"id": int, "name": str, "description": str}]
        history: 最近对话 [{"user": "...", "assistant": "..."}]，多轮上下文（"再来一遍"类指代）
        on_delta: 流式回调（Step 22）：每收到一段生成内容调用一次，参数为 response_text
            的当前已生成前缀（悬浮卡片实时上屏用）；None 走一次性请求
        screen: 当前屏幕内容摘要（可选，P1 屏幕感知）；None/空串=未读取
        memory: 长期记忆条目 list[str]（可选，P1）；注入 system 供作答参考
        base_url/model: OpenAI 兼容自定义端点；缺省 MiMo 云端
        timeout_sec: 请求超时秒数（设置页「请求超时」），None/<=0 用内置默认 40s

    Returns:
        dict: {"intent": "run_script|stop|query_status|multi|remember|forget|unknown",
               "kind": "script|workflow", "script_id": int 或 None, "workflow_id": int 或 None,
               "script_name": str, "parameters": dict, "response_text": str}
        网络/解析失败兜底为 {"intent": "unknown", "response_text": "<错误说明>", ...}
    """
    command = (command or "").strip()
    if not command:
        return _fallback("没听清，请再说一次", error=True)

    # 意图缓存：相同指令 + 相同脚本清单签名 + 无上下文变化时，10s 窗口内直接命中（省 LLM 调用）。
    # 有历史/记忆/屏幕内容时不缓存（上下文影响判定）。
    sig = _cache_sig(command, scripts, workflows, running)
    if sig is not None:
        cached = _INTENT_CACHE.get(sig)
        if cached is not None and _time.time() - cached[1] < _CACHE_TTL_S:
            print("[openai_llm] 意图缓存命中")
            if on_delta is not None:
                # 缓存命中也要把回复文本上流式上屏（直接一次性发，UI 一致）
                rt = cached[0].get("response_text") or ""
                if rt:
                    on_delta(rt)
            return cached[0]

    messages = build_messages(command, scripts, running=running, workflows=workflows, history=history,
                              screen=screen, memory=memory)

    url = chat_url(base_url)
    use_model = model or DEFAULT_MODEL

    if on_delta is not None:
        try:
            result = _parse_stream(messages, api_key, on_delta, url, use_model, base_url, timeout_sec)
            _cache_put(sig, result)  # 意图缓存写入（命中窗口内同指令不再调 LLM）
            return result
        except Exception as e:
            # 流式失败退回一次性请求（网络抖动/代理不支持 SSE 等）
            print("[openai_llm] 流式请求失败，退回一次性：%s" % e)

    try:
        with post_chat(url, {
            "model": use_model,
            "messages": messages,
            "temperature": 0.3,
        }, auth_headers(api_key, base_url), timeout_sec or _TIMEOUT) as resp:
            result = json.loads(resp.read().decode("utf-8"))
        _record_usage(result.get("usage"), use_model)
        content = result["choices"][0]["message"]["content"]
    except urllib.error.HTTPError as e:
        return _fallback(http_err_detail(e), error=True)
    except Exception as e:
        return _fallback("大模型请求失败：%s" % e, error=True)

    result = build_result(_extract_json(content), content)
    _cache_put(sig, result)  # 意图缓存写入
    return result


def _parse_stream(messages, api_key, on_delta, url=None, model=None, base_url=None, timeout_sec=None):
    """SSE 流式请求：边收边从累计内容里抠 response_text 前缀回调出去，最后按完整内容解析。"""
    acc = []
    usage = None
    with post_chat(url or chat_url(base_url), {
        "model": model or DEFAULT_MODEL,
        "messages": messages,
        "temperature": 0.3,
        "stream": True,
        "stream_options": {"include_usage": True},  # 末帧带 token 用量（P3 用量统计）
    }, auth_headers(api_key, base_url), timeout_sec or _TIMEOUT) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8", errors="ignore").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                chunk = json.loads(data)
                if chunk.get("usage"):
                    usage = chunk["usage"]
                frag = chunk["choices"][0]["delta"].get("content") or ""
            except Exception:
                continue
            if frag:
                acc.append(frag)
                partial = extract_partial_response_text("".join(acc))
                if partial:
                    on_delta(partial)
    _record_usage(usage, model or DEFAULT_MODEL)
    content = "".join(acc)
    return build_result(_extract_json(content), content)


# ─── 意图缓存（A3：相同指令+脚本签名，10s 窗口） ───

import time as _time

_INTENT_CACHE = {}
_CACHE_TTL_S = 10
_CACHE_MAX = 20


def _cache_sig(command, scripts, workflows, running):
    """缓存签名：指令 + 脚本/工作流清单 + 运行中状态。
    意图路由由指令本身决定（与对话历史无关），故 history/memory/screen 不进签名——
    否则多轮对话里 history 几乎总非空，缓存永不生效。"""
    import hashlib
    sig_src = command + "|" + ",".join(
        "%s:%s" % (s.get("id"), s.get("name")) for s in (scripts or [])
    ) + "|" + ",".join(str(w.get("id")) for w in (workflows or [])) + "|" + (running or "")
    return hashlib.md5(sig_src.encode("utf-8")).hexdigest()


def _cache_put(sig, result):
    if sig is None:
        return
    _INTENT_CACHE[sig] = (result, _time.time())
    while len(_INTENT_CACHE) > _CACHE_MAX:
        _INTENT_CACHE.pop(next(iter(_INTENT_CACHE)))


def _record_usage(usage, model):
    """把 token 用量追加到 filesDir/ai_usage.jsonl（P3 用量统计；设置页汇总展示）。失败静默。"""
    if not isinstance(usage, dict):
        return
    try:
        import os
        import time
        path = os.path.join(os.environ.get("HOME", "."), "ai_usage.jsonl")
        with open(path, "a", encoding="utf-8") as f:
            f.write(json.dumps({
                "ts": int(time.time()), "model": model,
                "prompt": usage.get("prompt_tokens") or 0,
                "completion": usage.get("completion_tokens") or 0,
            }, ensure_ascii=False) + "\n")
    except Exception:
        pass


def extract_partial_response_text(raw):
    """从累计的部分 JSON 输出里抠 response_text 的已生成前缀（流式上屏用）。
    键还没出现返回 None；值未闭合时返回已收到的部分（处理常见转义）。"""
    i = raw.find('"response_text"')
    if i < 0:
        return None
    j = raw.find('"', i + len('"response_text"'))
    if j < 0:
        return None
    s = raw[j + 1:]
    out = []
    k = 0
    escapes = {"n": "\n", "t": "\t", "r": "\r", '"': '"', "\\": "\\", "/": "/"}
    while k < len(s):
        c = s[k]
        if c == "\\":
            if k + 1 >= len(s):
                break  # 末尾半个转义，等下一段
            out.append(escapes.get(s[k + 1], s[k + 1]))
            k += 2
            continue
        if c == '"':
            break  # 值闭合
        out.append(c)
        k += 1
    return "".join(out)


def build_messages(command, scripts, running="", workflows=None, history=None, screen=None, memory=None):
    """构建意图解析消息列表（system prompt + 多轮历史 + 当前指令），OpenAI/Ollama 两个后端共用。
    screen=当前屏幕内容摘要（屏幕感知）；memory=长期记忆条目 list。"""
    def _lines(items, label):
        out = []
        for s in items or []:
            line = "%s(%s)" % (s.get("name"), s.get("id"))
            # 带参脚本追加参数键名提示（紧凑：key*=必填），LLM 据此提取指令实体填 parameters
            params = s.get("params") or []
            if params:
                keys = ",".join(
                    ("%s*" % p.get("key")) if p.get("required") else str(p.get("key"))
                    for p in params if p.get("key")
                )
                if keys:
                    line += "[参数:%s]" % keys
            out.append(line)
        return "%s：%s" % (label, "、".join(out) if out else "无")

    import time as _time
    now = _time.strftime("%H:%M %A", _time.localtime())

    # 可选上下文联段：记忆与屏幕内容（没有就不占 prompt）
    extra = ""
    if memory:
        extra += "\n\n用户长期记忆（回答/执行时可参考）：\n" + "\n".join("- " + str(m) for m in memory[:30])
    if screen:
        extra += "\n\n当前屏幕内容摘要（用户可能在问屏幕上的东西）：\n" + screen[:400]

    system_prompt = """你是 PyAssist 语音助手。把用户指令解析为 JSON，只输出 JSON。

时间：%s | 运行中：%s | %s | %s%s

输出：{"intent":"...","kind":"script|workflow","script_id":null,"workflow_id":null,"script_name":"","parameters":{},"response_text":"..."}

意图规则：
- 运行/执行 XX → run_script（脚本列表匹配 script_id，工作流列表匹配 workflow_id+kind=workflow；
  脚本名后带 [参数:a,b*] 时（*=必填），把指令里的对应实体提取进 parameters（键值全字符串），缺的必填项不要编造、response_text 里向用户追问）
- 做/写 XX 网页应用/WebApp/应用/小组件页面（要带界面、可交互打开的页面）→ agent（parameters.task=需求原文），不要走 create_script/create_panel
- 写/做/编 XX 脚本（无界面的 Python 自动化脚本）→ create_script（parameters.requirement=需求原文）
- 安装 XX 包/库 → install_package（parameters.package=包名）
- 做/创建 XX 节点 → create_node（parameters.requirement=需求原文）
- 做/写/搭建 XX 面板/控制台/控制页 → create_panel（parameters.requirement=需求原文）
- 设置 XX 自动化/监控 → create_automation（parameters.requirement=需求原文）
- 记住/记一下 XX → remember（parameters.fact=要记的内容原文）
- 忘掉 XX / 删除记忆 → forget（parameters.fact=要忘的关键词；清空全部用 "all"）
- 一句话含多个任务（「然后/再/顺便/接着」连接）→ multi（parameters.actions=[子意图...]，子意图结构与单层相同，最多 4 个）
- 需要查看/操作 App 数据（改脚本/查日志/管触发器/装包/查设备）或现有意图覆盖不了的复杂多步任务 → agent（parameters.task=任务原文）
- 停止/闭嘴 → stop
- 几点/电量/状态 → query_status（response_text 直接回答）
- 其他 → unknown（response_text 自然回答，简短）

response_text 始终口语化、简短。response_text 支持 Markdown（粗体/列表/代码块），需要换行时必须写 \\n（JSON 转义），不要用空格代替换行——客户端会按 Markdown 渲染。""" % (
        now, running or "无",
        _lines(scripts, "脚本"),
        _lines(workflows, "工作流"),
        extra,
    )

    messages = [{"role": "system", "content": system_prompt}]
    for turn in (history or [])[-5:]:
        u = (turn.get("user") or "").strip()
        a = (turn.get("assistant") or "").strip()
        if u:
            messages.append({"role": "user", "content": u})
        if a:
            messages.append({"role": "assistant", "content": a})
    messages.append({"role": "user", "content": command})
    return messages


def build_result(parsed, raw_content):
    """把模型输出归一化为意图结果 dict。parsed=None（没按格式输出）时把原文当闲聊回复直接播报。"""
    if parsed is None and raw_content:
        # E4：解析失败必须留痕（此前只回兜底文案，无法离线定位模型到底输出了什么）
        print("[llm] 意图输出非 JSON，原始头部: %s" % raw_content[:200].replace("\n", " "))
    if parsed is None:
        return _fallback((raw_content or "").strip()[:200] or "没听懂，请再说一次")
    result = {
        "intent": parsed.get("intent") if parsed.get("intent") in (
            "run_script", "stop", "query_status", "create_script", "install_package",
            "create_node", "create_panel", "create_automation", "multi", "remember", "forget",
            "agent", "unknown") else "unknown",
        "kind": parsed.get("kind") if parsed.get("kind") in ("script", "workflow") else "script",
        "script_id": parsed.get("script_id"),
        "workflow_id": parsed.get("workflow_id"),
        "script_name": parsed.get("script_name") or "",
        "parameters": parsed.get("parameters") if isinstance(parsed.get("parameters"), dict) else {},
        "response_text": (parsed.get("response_text") or "").strip() or "好的",
    }
    # multi：子意图逐个归一化（最多 4 个，不再嵌套 multi）
    if result["intent"] == "multi":
        subs = result["parameters"].get("actions")
        if isinstance(subs, list):
            norm = []
            for a in subs[:4]:
                if isinstance(a, dict) and a.get("intent") != "multi":
                    norm.append(build_result(a, ""))
            result["parameters"]["actions"] = norm
            if not norm:
                result["intent"] = "unknown"
        else:
            result["intent"] = "unknown"
    return result


def _fallback(response_text, error=False):
    """无动作兜底意图。error=True 表示这是接口/网络失败的回退（供 assistant 不再升级 agent）。"""
    return {"intent": "unknown", "kind": "script", "script_id": None, "workflow_id": None,
            "script_name": "", "parameters": {}, "response_text": response_text, "error": error}


def _repair_json(text):
    """坏 JSON 容错修复（E4 修复阶梯第二级）：字符串值内的裸换行/Tab/回车转义为合法转义序列
    （模型输出 code 字段时的头号失败模式），再清掉 }]/前尾逗号。逐字符扫描按引号配对，
    只动字符串内部，不改 JSON 结构空白。"""
    out = []
    in_str = False
    esc = False
    for ch in text:
        if esc:
            out.append(ch)
            esc = False
            continue
        if ch == "\\" and in_str:
            out.append(ch)
            esc = True
            continue
        if ch == '"':
            in_str = not in_str
            out.append(ch)
            continue
        if in_str:
            if ch == "\n":
                out.append("\\n")
            elif ch == "\t":
                out.append("\\t")
            elif ch == "\r":
                pass
            else:
                out.append(ch)
        else:
            out.append(ch)
    return re.sub(r",\s*([}\]])", r"\1", "".join(out))


def _extract_json(text):
    """从模型输出里提取第一个 JSON 对象（兼容 ```json 围栏与前后废话）；失败返回 None。
    修复阶梯：原文解析 → 控制字符/尾逗号修复后重试（E4）。"""
    if not text:
        return None
    start = text.find("{")
    end = text.rfind("}")
    if start < 0 or end <= start:
        return None
    raw = text[start:end + 1]
    for candidate in (raw, _repair_json(raw)):
        try:
            obj = json.loads(candidate)
        except Exception:
            continue
        return obj if isinstance(obj, dict) else None
    return None
