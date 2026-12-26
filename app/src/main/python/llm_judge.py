# llm_judge.py —— AI 触发条件判定（Kotlin→Python：ConditionChecker 经 ExecutionBus/MSG_LLM_JUDGE 同步调用）。
# 判定契约：判定问题 + 触发上下文 → LLM 只许答「是/否」；解析宽松（是/yes/true/对…），
# 歧义或调用失败一律 False（fail-closed：AI 过滤的意义是降噪，判不了就放行等于没过滤）。
# 复用 openai_llm/ollama_llm 的端点解析与 quirks（temperature-400 自动去参重试），配置键与 voice_config 同款。
import json
import urllib.request

from pyext import openai_llm, ollama_llm

_DEFAULT_TIMEOUT = 60   # 判定是短问答，不设上限太长；调用方可经 llm_timeout_sec 覆盖

_SYSTEM = "你是触发器条件判定器。根据触发上下文回答判定问题，只允许回答一个字「是」或「否」，不要解释。"

_YES = ("是", "yes", "true", "y", "对", "是的", "正确")
_NO = ("否", "no", "false", "n", "不是", "不对")


def judge(question, context_text, config):
    """AI 条件判定：True=放行 fire。config 为 dict 或 JSON 字符串（llm_provider/openai_*/ollama_* 键）。
    永不抛异常——任何失败（网络/配置/解析）都返回 False 并 print 原因（进宿主日志）。"""
    try:
        cfg = config if isinstance(config, dict) else json.loads(config or "{}")
    except Exception:
        cfg = {}
    question = (question or "").strip()
    if not question:
        print("[llm_judge] 空判定问题，不放行")
        return False
    # 算力路由（R0）：llm_judge 默认 local_small——本地小档就绪则端点改写（零 token 判定）；
    # 引擎不可用 → None 沿用原 cfg（未配置端点的既有拦截逻辑照常生效）
    try:
        from pyext import routing as _routing, tinyllm as _tiny
        _tier = _routing.resolve("llm_judge")["tier"]
        if _tier in ("local_small", "local_big"):
            _o = _tiny.cfg_override(cfg, _tier)
            if _o:
                cfg = {**cfg, **_o}
    except Exception as _re:
        print("[llm_judge] 路由裁决失败（沿用原配置）: %s" % _re)
    provider = (cfg.get("llm_provider") or "openai").strip()
    # openai 分支 key/端点皆空 = 未配置——若放行会打到内置默认端点（真实外呼），前置拦掉
    if provider != "ollama" and not (cfg.get("openai_api_key") or "").strip() \
            and not (cfg.get("openai_base_url") or "").strip():
        print("[llm_judge] 未配置 LLM（key/端点皆空），不放行")
        return False
    messages = [
        {"role": "system", "content": _SYSTEM},
        {"role": "user", "content": "触发上下文：\n%s\n\n判定问题：%s" % ((context_text or "").strip()[:1500], question)},
    ]
    timeout = cfg.get("llm_timeout_sec") or _DEFAULT_TIMEOUT
    try:
        timeout = max(5, int(timeout))
    except Exception:
        timeout = _DEFAULT_TIMEOUT
    try:
        if provider == "ollama":
            reply = _chat_ollama(messages, cfg, timeout)
        else:
            reply = _chat_openai(messages, cfg, timeout)
    except Exception as e:
        print("[llm_judge] 调用失败（不放行）: %s" % e)
        return False
    return _parse(reply)


def _chat_openai(messages, cfg, timeout):
    """OpenAI 兼容非流式问答。不带 temperature 字段（K 系列端点只允许 1，干脆不发）。"""
    url = openai_llm.chat_url(cfg.get("openai_base_url") or None)
    payload = {"model": cfg.get("openai_model") or openai_llm.DEFAULT_MODEL,
               "messages": messages, "stream": False}
    headers = openai_llm.auth_headers(cfg.get("openai_api_key") or None, cfg.get("openai_base_url") or None)
    with openai_llm.post_chat(url, payload, headers, timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return ((data.get("choices") or [{}])[0].get("message") or {}).get("content") or ""


def _chat_ollama(messages, cfg, timeout):
    """Ollama /api/chat 非流式问答（与 agent._chat_ollama 同构造，无 tools）。"""
    url = (cfg.get("ollama_url") or ollama_llm.DEFAULT_URL).rstrip("/") + "/api/chat"
    payload = json.dumps({"model": cfg.get("ollama_model") or ollama_llm.DEFAULT_MODEL,
                          "messages": messages, "stream": False}).encode("utf-8")
    req = urllib.request.Request(url, data=payload, method="POST",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return (data.get("message") or {}).get("content") or ""


def _parse(reply):
    """判定回复解析：严格匹配优先，退化首字启发；歧义一律 False（fail-closed）。"""
    t = (reply or "").strip().lower().strip("。.!！,，")
    if t in _YES:
        return True
    if t in _NO:
        return False
    if t.startswith("不是") or t.startswith("否") or t.startswith("no"):
        return False
    if t.startswith("是") or t.startswith("yes"):
        return True
    print("[llm_judge] 回复无法判定（不放行）: %s" % (reply or "")[:60])
    return False
