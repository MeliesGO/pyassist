# pyext/tinyllm.py —— 本地小档引擎（0.6B 常驻 llama-server，端口 11436）：
# critic/llm_judge/mind_digest 等「local_small」档消费方的统一端点。
# 调用方向：消费方（:py 进程内）→ ensure()/chat()/cfg_override()；服务实体 = 服务管家托管的
#   llama-server（rootfs 内 /root/models/llm/<tiny_model>，模型经「本地模型」页下载）。
#
# 设计：
#   - 常驻语义：ensure() 拉起后**保持运行**（0.6B Q8 驻留 ~800MB，远小于 4B 的 ~3GB）——
#     高频轻判定才配得上常驻；stop 入口留给服务管家页/本模块 shutdown()。
#   - 模型可选：store 键 tinyllm_model（默认 Qwen3-0.6B-Q8_0.gguf；设置页/脚本可切）。
#   - cfg_override：把既有 OpenAI 兼容调用方（critic/llm_judge）的 cfg 改写成本端点——
#     它们零改动获得本地小档能力；模型缺失/未就绪 → 返回 None（调用方回落云端配置）。
#   - 全部 best-effort：宿主/未装环境 → healthy()=False、ensure()=False，不炸。
import json
import os
import re
import time
import urllib.request

PORT = 11436
MODEL_KEY = "tinyllm_model"
DEFAULT_MODEL = "Qwen3-0.6B-Q8_0.gguf"
CTX = 2048
THREADS = 4
LOAD_BUDGET_SEC = 90
HEALTH_TIMEOUT = 3
_SAFE_MODEL_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.gguf$")


def safe_model_name(name):
    """模型名白名单：仅字母数字开头、无路径分隔/空白/shell 元字符、.gguf 结尾；非法回退默认。"""
    n = (name or "").strip()
    if _SAFE_MODEL_RE.match(n) and ".." not in n:
        return n
    return DEFAULT_MODEL


def model_file():
    """当前小档模型文件名（store 可切；默认 Qwen3-0.6B-Q8_0；非法值回退默认，防命令注入）。"""
    try:
        from pyext import store
        raw = store.get(MODEL_KEY) or DEFAULT_MODEL
    except Exception:
        raw = DEFAULT_MODEL
    return safe_model_name(raw)


def _rootfs_model_rel():
    """模型在 rootfs 内的相对路径（:py HOME = filesDir）。"""
    return os.path.join("ubuntu", "rootfs", "root", "models", "llm", model_file())


def model_downloaded():
    return os.path.isfile(_rootfs_model_rel())


def _cmd():
    return ("/usr/local/llama/llama-server --host 127.0.0.1 --port %d "
            "-m /root/models/llm/%s -t %d -c %d -fa on -ctk q4_0 -ctv q4_0"
            % (PORT, model_file(), THREADS, CTX))


def _http(url, payload=None, timeout=300):
    req = urllib.request.Request(
        url, data=json.dumps(payload).encode() if payload is not None else None,
        headers={"Content-Type": "application/json"},
        method="POST" if payload is not None else "GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode())


def healthy():
    """/health 探活（加载中 503 → False）。"""
    try:
        _http("http://127.0.0.1:%d/health" % PORT, timeout=HEALTH_TIMEOUT)
        return True
    except Exception:
        return False


def ensure():
    """保证小档服务就绪：健康即真；否则经服务管家拉起并等加载（常驻，不自拆）。
    模型未下载 → False（引导去「本地模型」页）。"""
    if healthy():
        return True
    if not model_downloaded():
        print("[tinyllm] 小档模型未下载（%s），请到「本地模型」页获取" % model_file())
        return False
    try:
        from pyext import services
        if not services.available():
            return False
        r = services.save({"name": "tinyllm", "cmd": _cmd(), "workdir": "/root",
                           "restart": "no", "autostart": False})
        if not r.get("ok"):
            return False
        services.start("tinyllm")
        deadline = time.time() + LOAD_BUDGET_SEC
        while time.time() < deadline:
            if healthy():
                print("[tinyllm] 小档服务就绪（%s @ %d）" % (model_file(), PORT))
                return True
            time.sleep(2)
        return False
    except Exception as e:
        print("[tinyllm] 拉起失败（忽略）: %s" % e)
        return False


def shutdown():
    """停掉并移除小档服务（设置页/服务管家入口）。"""
    try:
        from pyext import services
        services.stop("tinyllm")
        services.remove("tinyllm")
        return {"ok": True}
    except Exception as e:
        return {"ok": False, "error": str(e)}


def chat(messages, max_tokens=256, temperature=0.2):
    """小档推理（OpenAI 兼容）：返回文本（剥 <think>）；异常上抛由调用方兜底。"""
    body = _http("http://127.0.0.1:%d/v1/chat/completions" % PORT,
                 {"model": model_file().removesuffix(".gguf"), "messages": messages,
                  "max_tokens": max_tokens, "temperature": temperature})
    txt = (body.get("choices") or [{}])[0].get("message", {}).get("content", "")
    import re
    return re.sub(r"<think>[\s\S]*?</think>|<think>[\s\S]*$", "", txt).strip()


def cfg_override(cfg, tier="local_small"):
    """路由裁决辅助：tier ∈ local 档 → 返回改写后的 OpenAI 兼容 cfg（本地端点）；
    引擎不可用/云端档 → None（调用方沿用原 cfg）。cfg 为 dict（voice_config 同形）。"""
    if tier == "rule" or tier == "micro":
        return None
    if tier == "local_small":
        if not ensure():
            return None
        return {"llm_provider": "openai",
                "openai_base_url": "http://127.0.0.1:%d/v1" % PORT,
                "openai_model": model_file().removesuffix(".gguf"),
                "openai_api_key": ""}
    if tier == "local_big":
        # 大档 = 11435 的 4B（Kotlin LlamaCppManager 托管；未运行 → None 由调用方回落）
        if not healthy_4b():
            return None
        return {"llm_provider": "openai",
                "openai_base_url": "http://127.0.0.1:11435/v1",
                "openai_model": big_model_name(),
                "openai_api_key": ""}
    return None


def healthy_4b():
    try:
        _http("http://127.0.0.1:11435/health", timeout=HEALTH_TIMEOUT)
        return True
    except Exception:
        return False


def big_model_name():
    try:
        d = _http("http://127.0.0.1:11435/v1/models", timeout=5)
        return ((d.get("data") or [{}])[0].get("id") or "local")
    except Exception:
        return "local"
