# pyext/critic.py —— 主动开口审稿员（心智层 S3，docs/心智层接线施工方案.md §五）。
# 调用方向：pyext.proactive.compose()（pursuit 机会开口也经此单出口）→ review() →
#   LLM（直接 HTTP，同 llm_judge.py 模式，不经 agent 通道、无头不涉 assistantConfigJson）。
# 职责：模板渲染后的「值不值得说、怎么说」小模型审稿（值不值得发/会不会烦/口吻像不像朋友）。
# 契约：fail-open——超时/异常/输出不可解析一律 {"speak": True, "text": body}
#   （回落模板原文，开口行为同现状）；审掉由调用方记 mark_rejected（同场景今日不再提）。
import json
import urllib.request

from .openai_llm import _extract_json
from . import openai_llm, ollama_llm

_TIMEOUT = 8  # 方案钉死：8s 上限，防开口延迟失控（§九风险表）

_SYSTEM = (
    "你是主动开口审稿员。一个伙伴型助手想主动给用户发一条消息。"
    "判断这条消息现在值不值得发（会不会烦/重复/不合时宜），口吻像不像朋友（不像就改写）。"
    "只输出 JSON：{\"speak\": true或false, \"text\": \"最终发出去的文案\"}。"
    "speak=false 表示不该发；speak=true 时 text 必须是完整可发送的一句话，"
    "保持原意、口语化、≤80 字、不要 Markdown、不要解释。"
)


def review(scene, body, situation_line="", spoken_today=None, rapport_stage="", timeout=_TIMEOUT):
    """审一条候选主动消息。返回 {"speak": bool, "text": str}（text=审后文案，可改写）。

    scene：场景标签；body：模板渲染后的候选文案；situation_line：此刻情境一行；
    spoken_today：今天已说过的场景列表；rapport_stage：关系阶段（陌生/认识/…，可空）。
    任何失败（超时/异常/输出不可解析）都 fail-open 为 {"speak": True, "text": body}。
    """
    body = (body or "").strip()
    fallback = {"speak": True, "text": body}
    if not body:
        return fallback
    try:
        cfg = _load_config()
        # 算力路由（R0）：critic 默认 local_small——本地小档就绪则端点改写（零 token 审稿），
        # 引擎不可用 → None 沿用云端配置（fail-open 语义不变）
        try:
            from pyext import routing as _routing, tinyllm as _tiny
            _tier = _routing.resolve("critic")["tier"]
            if _tier in ("local_small", "local_big"):
                _o = _tiny.cfg_override(cfg, _tier)
                if _o:
                    cfg = {**cfg, **_o}
        except Exception as _re:
            print("[critic] 路由裁决失败（沿用原配置）: %s" % _re)
        messages = _build_messages(scene, body, situation_line, spoken_today, rapport_stage)
    except Exception as e:
        print("[critic] prompt 组装失败，fail-open：%s" % e)
        return fallback
    try:
        reply = _chat(messages, cfg, timeout)
    except Exception as e:
        print("[critic] LLM 调用失败，fail-open：%s" % e)
        return fallback
    parsed = _extract_json(reply or "")
    if not isinstance(parsed, dict) or "speak" not in parsed:
        print("[critic] 输出不可解析，fail-open：%s" % ((reply or "")[:80]).replace("\n", " "))
        return fallback
    speak = bool(parsed.get("speak"))
    if not speak:
        return {"speak": False, "text": ""}
    text = (parsed.get("text") or "").strip()
    if not text:
        text = body
    return {"speak": True, "text": text[:160]}  # 160 字护栏：审后文案不许比模板膨胀太多


def _build_messages(scene, body, situation_line, spoken_today, rapport_stage):
    """≤10 行小 prompt（方案 §五）：场景/候选文案/此刻情境/今天已说场景/关系阶段 → 只许输出 JSON。"""
    spoken = [s for s in (spoken_today or []) if s]
    lines = [
        "场景：%s" % (scene or "unknown"),
        "候选文案：%s" % body[:200],
        "此刻情境：%s" % ((situation_line or "").strip() or "未知"),
        "今天已说过的场景：%s" % ("、".join(spoken[:10]) if spoken else "无"),
        "关系阶段：%s" % (rapport_stage or "未知"),
    ]
    return [
        {"role": "system", "content": _SYSTEM},
        {"role": "user", "content": "\n".join(lines)},
    ]


def _load_config():
    """配置读取（best-effort）：pyext_store.json 的 llm_provider/openai_*/ollama_* 键
    （键名与 voice_config / llm_judge 契约同款，可经脚本 store.set 配置）。
    全缺省 → openai 内置 MiMo 端点（零配置可用，同 openai_llm 缺省行为）。"""
    cfg = {}
    try:
        from . import store
        for k in ("llm_provider", "openai_base_url", "openai_model", "openai_api_key",
                  "ollama_url", "ollama_model"):
            v = store.get(k)
            if v:
                cfg[k] = v
    except Exception:
        pass
    return cfg


def _chat(messages, cfg, timeout):
    """按 llm_provider 路由（同 llm_judge 契约：ollama=本地，其余=OpenAI 兼容）。"""
    provider = (cfg.get("llm_provider") or "openai").strip()
    if provider == "ollama":
        return _chat_ollama(messages, cfg, timeout)
    return _chat_openai(messages, cfg, timeout)


def _chat_openai(messages, cfg, timeout):
    """OpenAI 兼容非流式问答（构造同 llm_judge._chat_openai：不带 temperature，复用其端点/key 解析）。"""
    url = openai_llm.chat_url(cfg.get("openai_base_url") or None)
    payload = {"model": cfg.get("openai_model") or openai_llm.DEFAULT_MODEL,
               "messages": messages, "stream": False}
    headers = openai_llm.auth_headers(cfg.get("openai_api_key") or None,
                                      cfg.get("openai_base_url") or None)
    with openai_llm.post_chat(url, payload, headers, timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return ((data.get("choices") or [{}])[0].get("message") or {}).get("content") or ""


def _chat_ollama(messages, cfg, timeout):
    """Ollama /api/chat 非流式问答（构造同 llm_judge._chat_ollama）。"""
    url = (cfg.get("ollama_url") or ollama_llm.DEFAULT_URL).rstrip("/") + "/api/chat"
    payload = json.dumps({"model": cfg.get("ollama_model") or ollama_llm.DEFAULT_MODEL,
                          "messages": messages, "stream": False}).encode("utf-8")
    req = urllib.request.Request(url, data=payload, method="POST",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return (data.get("message") or {}).get("content") or ""
