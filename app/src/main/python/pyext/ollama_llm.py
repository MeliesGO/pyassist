# ollama_llm.py —— 本地 Ollama LLM 意图解析：与 openai_llm 同一套 prompt/结果契约，后端换成本机 Ollama。
# 调用方向：Python → Ollama API（本机 HTTP，默认 127.0.0.1:11434，如 Termux 里跑的 Ollama）。
#
# 用法：
#   from pyext import ollama_llm
#   r = ollama_llm.parse_intent("运行签到脚本", [{"id":3,"name":"签到","description":"每日签到"}])
#   # 返回结构同 openai_llm.parse_intent
import json
import socket
import urllib.request
import urllib.error

from .openai_llm import build_messages, build_result, _extract_json, _fallback

DEFAULT_URL = "http://127.0.0.1:11434"
DEFAULT_MODEL = "qwen2.5-coder:3b"
_TIMEOUT = 120  # 手机端本地推理（3B 级模型）首 token 可能十几秒，留足余量

# ─── Ollama→OpenAI 回落（2026-09-29 评估报告配置面 #4） ───
# 回落不对称修复：OpenAI 侧有三级回落，Ollama 侧原零回落——本地服务没起/模型没拉时
# 意图解析/agent 直接报错全挂。现约定：Ollama 通道遇「连接类错误」自动回落一次到
# OpenAI 通道（复用现有 openai 配置/内置缺省），最终回复前缀如实告知；推理类错误
# （模型在但生成失败）不回落，如实报错。回落每任务至多一次，防乒乓。
FALLBACK_NOTICE = "（本地 Ollama 连不上，已切回云端）"


def is_conn_error(e):
    """连接类错误判定（回落准入条件，agent.py 主循环与意图解析共用此判定，别复制两份）：
    - urllib.error.URLError（非 HTTPError 子类）：服务没起/拒绝连接/DNS/连接重置；
    - 超时（TimeoutError/socket.timeout，urllib 以 URLError(reason=...) 或裸抛形式冒出）；
    - HTTPError 404：Ollama 固定路径 /api/chat 的 404 只会是模型没 pull。
    其余（HTTP 4xx/5xx 推理类错误、JSON 解析失败等）不算——如实报错不回落。
    注意 HTTPError 是 URLError 子类，必须先判。"""
    if isinstance(e, urllib.error.HTTPError):
        return e.code == 404
    if isinstance(e, urllib.error.URLError):
        return True
    return isinstance(e, (TimeoutError, ConnectionError, socket.timeout))


def _openai_fallback(command, scripts, running, workflows, history, on_delta, screen, memory,
                     timeout_sec, api_key=None, openai_base_url=None, openai_model=None):
    """连接类错误 → 一次性回落 OpenAI 通道：复用显式传入的 openai 配置，缺省读
    pyext.store 的 openai_base_url/openai_model/openai_api_key 键，再缺省走 openai_llm
    内置 MiMo 端点。结果 response_text 前缀 FALLBACK_NOTICE 如实告知（契约键不变）。"""
    from . import openai_llm, store
    if api_key is None or openai_base_url is None or openai_model is None:
        try:
            api_key = store.get("openai_api_key") if api_key is None else api_key
            openai_base_url = store.get("openai_base_url") if openai_base_url is None else openai_base_url
            openai_model = store.get("openai_model") if openai_model is None else openai_model
        except Exception:
            pass
    print("[ollama_llm] 连接类错误，回落 OpenAI 通道（base_url=%s model=%s）"
          % (openai_base_url or "内置缺省", openai_model or "内置缺省"))
    result = openai_llm.parse_intent(command, scripts, api_key=api_key or None, running=running,
                                     workflows=workflows, history=history, on_delta=on_delta,
                                     screen=screen, memory=memory, base_url=openai_base_url or None,
                                     model=openai_model or None, timeout_sec=timeout_sec)
    rt = (result.get("response_text") or "").strip()
    if rt:
        result["response_text"] = FALLBACK_NOTICE + rt
    return result


def parse_intent(command, scripts, base_url=None, model=None, running="", workflows=None, history=None, on_delta=None,
                 screen=None, memory=None, timeout_sec=None,
                 api_key=None, openai_base_url=None, openai_model=None):
    """解析语音指令为结构化意图（本地 Ollama 后端，参数与返回契约同 openai_llm.parse_intent）。

    Args:
        command: 语音识别出的指令文本
        scripts: 可选脚本列表 [{"id": int, "name": str, "description": str}]
        base_url: Ollama 服务地址，None/空串 用默认 http://127.0.0.1:11434
        model: Ollama 模型名，None/空串 用默认 qwen2.5-coder:3b
        running: 当前正在运行的脚本名（"" 表示无），供 query_status 作答
        workflows: 可选工作流列表 [{"id": int, "name": str, "description": str}]
        history: 最近对话 [{"user": "...", "assistant": "..."}]，多轮上下文
        on_delta: 流式回调（Step 22），语义同 openai_llm.parse_intent；None 走一次性请求
        screen/memory: 同 openai_llm（屏幕感知摘要/长期记忆）
        timeout_sec: 请求超时秒数（设置页「请求超时」），None/<=0 用内置默认 120s
        api_key/openai_base_url/openai_model: 回落 OpenAI 通道时用的配置（None 读 store 键）

    Returns:
        dict: 结构同 openai_llm.parse_intent；连不上 Ollama 时兜底 unknown + 错误说明。
        连接类错误（服务没起/超时/模型未 pull）自动回落一次 OpenAI 通道并在
        response_text 前缀 FALLBACK_NOTICE 如实告知；推理类错误不回落，如实报错。
    """
    command = (command or "").strip()
    if not command:
        return _fallback("没听清，请再说一次")

    messages = build_messages(command, scripts, running=running, workflows=workflows, history=history,
                              screen=screen, memory=memory)
    url = (base_url or DEFAULT_URL).rstrip("/") + "/api/chat"

    if on_delta is not None:
        try:
            return _parse_stream(url, model, messages, on_delta, timeout_sec)
        except Exception as e:
            print("[ollama_llm] 流式请求失败，退回一次性：%s" % e)

    payload = json.dumps({
        "model": model or DEFAULT_MODEL,
        "messages": messages,
        "stream": False,
        # 强制 JSON 输出：本地小模型格式遵循能力弱，靠 Ollama 服务端约束兜底
        "format": "json",
        "options": {"temperature": 0.3},
    }).encode("utf-8")
    req = urllib.request.Request(
        url, data=payload, method="POST",
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec or _TIMEOUT) as resp:
            result = json.loads(resp.read().decode("utf-8"))
        content = result["message"]["content"]
    except urllib.error.HTTPError as e:
        if is_conn_error(e):
            # 404 = 模型没 pull：属连接类，回落一次 OpenAI 通道
            return _openai_fallback(command, scripts, running, workflows, history, on_delta,
                                    screen, memory, timeout_sec,
                                    api_key=api_key, openai_base_url=openai_base_url,
                                    openai_model=openai_model)
        return _fallback("本地大模型接口错误 HTTP %s（模型已 pull 吗）" % e.code)
    except urllib.error.URLError as e:
        # 拒绝连接/DNS/重置：服务没起，回落一次 OpenAI 通道
        return _openai_fallback(command, scripts, running, workflows, history, on_delta,
                                screen, memory, timeout_sec,
                                api_key=api_key, openai_base_url=openai_base_url,
                                openai_model=openai_model)
    except (TimeoutError, socket.timeout) as e:
        return _openai_fallback(command, scripts, running, workflows, history, on_delta,
                                screen, memory, timeout_sec,
                                api_key=api_key, openai_base_url=openai_base_url,
                                openai_model=openai_model)
    except Exception as e:
        return _fallback("本地大模型请求失败：%s" % e)

    return build_result(_extract_json(content), content)


def _parse_stream(url, model, messages, on_delta, timeout_sec=None):
    """NDJSON 流式请求：边收边抠 response_text 前缀回调，最后按完整内容解析。"""
    from .openai_llm import extract_partial_response_text
    payload = json.dumps({
        "model": model or DEFAULT_MODEL,
        "messages": messages,
        "stream": True,
        "format": "json",
        "options": {"temperature": 0.3},
    }).encode("utf-8")
    req = urllib.request.Request(
        url, data=payload, method="POST",
        headers={"Content-Type": "application/json"},
    )
    acc = []
    with urllib.request.urlopen(req, timeout=timeout_sec or _TIMEOUT) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8", errors="ignore").strip()
            if not line:
                continue
            try:
                chunk = json.loads(line)
            except Exception:
                continue
            frag = (chunk.get("message") or {}).get("content") or ""
            if frag:
                acc.append(frag)
                partial = extract_partial_response_text("".join(acc))
                if partial:
                    on_delta(partial)
            if chunk.get("done"):
                break
    content = "".join(acc)
    return build_result(_extract_json(content), content)


def list_models(base_url=None, timeout=5):
    """查询 Ollama 已安装的模型名列表（设置页展示用）；失败返回空列表。"""
    url = (base_url or DEFAULT_URL).rstrip("/") + "/api/tags"
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            result = json.loads(resp.read().decode("utf-8"))
        return [m.get("name") or "" for m in result.get("models") or [] if m.get("name")]
    except Exception:
        return []
