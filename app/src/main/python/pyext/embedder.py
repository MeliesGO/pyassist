# pyext/embedder.py —— 文本嵌入统一路由（P4）：云端 OpenAI 兼容 /embeddings + 本地 bge（upy worker）+ 本地哈希回退。
# 调用方向：Python 内部模块（pyassist.vdb / 容器脚本调用），不跨进程。
#
# 配置：$HOME/state.db 的 state_kv[embedding_config]（设置页「语义向量」写入；旧 embedding_config.json
# 首次读取时幂等导入一次）：
#   {"enabled": true, "url": "https://api.example.com/v1", "key": "sk-...", "model": "text-embedding-v4", "dims": 1024}
# 后端路由键：pyext.store "embedding_backend" = cloud|local|auto（默认 auto=本地可用就本地、失败按路由回落云端）。
# 本地后端 = Ubuntu upy worker 的 embed(texts)（bge-small-zh-v1.5 ONNX，512 维；模型文件级就绪判定
# 免起进程，onnxruntime 装机状态由实调验证——失败自然回落）。
#
# 空间路由（与 VectorDbApi 双 collection 一致的契约）：
#   webapp:* / shared:* 且语义后端可用 → 语义向量（语义库，维度=后端产出：本地 512 / 云端 dims）
#   agent / script:* / 其余 → 永远本地哈希 256 维（主库 zvec_vdb，离线保底）
# 语义后端失败（断网/worker 异常）回退本地哈希——写入方 VectorDbApi 检测 256 维向量会自动改落主库
# （数据不丢，下次「重建语义索引」时重新嵌入搬到语义库）。
#
# 空间→后端绑定（P5）：云端与本地 bge 的语义空间维度/分布完全不同，切换全局默认不可能免重建兼容。
# 因此每个语义空间在「首次语义写入」时记下当时实际生效的后端（backend+model+dims+库目录），
# 之后的查询/写入一律用绑定后端嵌入（绑定后端不可用→清晰报错，不静默用错后端）；
# auto/cloud/local 全局路由只对新建/无绑定空间生效，切换默认只影响新空间，老空间永远免重建。
# 存储：$HOME/state.db 的 state_kv[vdb_space_bind]（与 Kotlin VectorDbApi 双进程共享；旧
# vdb_space_bind.json 首次读取时幂等导入一次）：
#   {"version":1, "libs":{"zvec_vdb_sem":1024},          # 老语义库目录维度钉住（推断/复用依据）
#    "spaces":{"shared:x":{"backend":"cloud","model":"m","dims":1024,"lib":"zvec_vdb_sem"}}}
# 库目录约定：老库恒 zvec_vdb_sem；新绑定按维度分库 zvec_vdb_sem_d<dims>（目录名自描述维度），
# 维度与老库钉住值相同则复用老库（不切后端时保持单库旧行为）。哈希回退（256）不产生绑定。
import json
import os
import urllib.error
import urllib.request

from pyext.memdb import _embed as _hash_embed  # 哈希嵌入唯一实现（跨引擎向量可比）
from pyext import statestore

LOCAL_DIMS = 512          # bge-small-zh hidden=512（与 Kotlin UpyWorkerCore.LOCAL_EMBED_DIMS 一致）
_LOCAL_MODEL = os.path.join("ubuntu", "rootfs", "root", "models", "bge-small-zh-v1.5", "model.onnx")
_LOCAL_MODEL_NAME = "bge-small-zh-v1.5"
_LOCAL_BATCH = 32         # 本地后端单次调用批量（worker 上限 64，留余量）

_CFG_FILE = "embedding_config.json"
_CFG_DOMAIN = "embedding_config"
_BIND_FILE = "vdb_space_bind.json"
_BIND_DOMAIN = "vdb_space_bind"
SEM_LEGACY_DIR = "zvec_vdb_sem"        # 老语义库目录（P5 前唯一语义库；维度以 libs 钉住值为准）
REBUILD_SENTINEL = "shared:__rebuild__"  # vdbrebuild 路由哨兵空间（只触发路由，不产生绑定）


def backend():
    """embedding 后端路由键（pyext.store）：cloud|local|auto；非法/缺失 → auto。"""
    try:
        from pyext import store
        b = store.get("embedding_backend", "auto")
    except Exception:
        return "auto"
    return b if b in ("cloud", "local", "auto") else "auto"


def local_ready():
    """本地后端文件级就绪（模型已下载；每次直读文件系统，几微秒，安装后即时生效）。"""
    return os.path.isfile(os.path.join(os.environ.get("HOME", "."), _LOCAL_MODEL))

def _cfg_path():
    return os.path.join(os.environ.get("HOME", "."), _CFG_FILE)


def _cfg():
    """读配置。每次直读 state.db（不缓存——:py 进程长驻，缓存会导致设置页改完不生效）。"""
    try:
        d = statestore.get_json(_CFG_DOMAIN, _cfg_path(), {})
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def set_dims(actual):
    """把云端配置 dims 纠正为实测 [actual]（写 state.db；vdbrebuild 探针纠偏用）。"""
    def _apply(cur):
        if not isinstance(cur, dict):
            cur = {}
        cur["dims"] = int(actual)
        return cur
    statestore.mutate_json(_CFG_DOMAIN, _apply, _cfg_path(), {})


def reload():
    """清配置缓存（设置页改配置后新执行生效——脚本进程每任务重建线程上下文，不强制调用）。"""
    global _CFG
    _CFG = None


def _cloud_configured():
    """云端端点配置完整（与旧 enabled() 同口径）。"""
    c = _cfg()
    return bool(c.get("enabled")) and bool(c.get("url")) and bool(c.get("model"))


def enabled():
    """语义嵌入后端可用（vdbrebuild 方向判定/设置页共用）：
    local=模型就绪；cloud=云端配置完整；auto=云端配置完整或本地模型就绪。"""
    b = backend()
    if b == "local":
        return local_ready()
    if b == "cloud":
        return _cloud_configured()
    return _cloud_configured() or local_ready()


def dims():
    """语义库向量维度（与后端产出一致；create_collection 用）。
    local/auto+本地就绪 → 512（bge）；其余 → 云端配置 dims。vdbrebuild 探针会按真实产出再纠正。"""
    b = backend()
    if b == "local" or (b == "auto" and local_ready()):
        return LOCAL_DIMS
    try:
        return int(_cfg().get("dims") or 1024)
    except Exception:
        return 1024


def is_sem_space(space):
    """云端语义向量服务的目标空间族（webapp/shared）。agent/script 永远本地哈希。"""
    return isinstance(space, str) and space.startswith(("webapp:", "shared:"))


# ─── 空间→后端绑定（存储格式见文件头注释；Kotlin VectorDbApi 同构读写） ───

def _bind_path():
    return os.path.join(os.environ.get("HOME", "."), _BIND_FILE)


def _normalize_bind(d):
    if not isinstance(d, dict):
        d = {}
    d.setdefault("version", 1)
    d.setdefault("spaces", {})
    d.setdefault("libs", {})
    return d


def _load_bind():
    """读绑定（每次直读 state.db，双进程共享不缓存；损坏/缺失 → 空结构）。"""
    try:
        return _normalize_bind(statestore.get_json(_BIND_DOMAIN, _bind_path(), {}))
    except Exception:
        return {"version": 1, "libs": {}, "spaces": {}}


def lib_for_dims(libs, dims):
    """语义库目录选择（纯函数，与 Kotlin 侧同规则）：维度与老库钉住值相同 → 复用老库目录；
    否则按维度分库 zvec_vdb_sem_d<dims>（目录名自描述维度，枚举时无需注册表）。"""
    if libs.get(SEM_LEGACY_DIR) == dims:
        return SEM_LEGACY_DIR
    return "%s_d%d" % (SEM_LEGACY_DIR, dims)


def space_binding(space):
    """空间的绑定记录（{"backend","model","dims","lib"}；无绑定/非语义空间 → None）。"""
    if not is_sem_space(space):
        return None
    b = _load_bind()["spaces"].get(space)
    return dict(b) if isinstance(b, dict) and b.get("backend") and b.get("dims") else None


_PROBE_MISS = set()  # 进程级负缓存：探过「老库无该空间条目」的不再重复问桥（扫描有成本）


def _probe_binding(space):
    """无绑定记录的老空间：问 Kotlin 桥做存量推断（老语义库里有条目 → 按钉住维度持久化绑定）。
    无桥（桌面测试/降级）或探不到 → None；探到空结果进负缓存（本进程不再重复扫描）。
    老库条目只可能由「带绑定的语义写入」之外的历史版本产生，负缓存不会漏掉新条目。"""
    if space in _PROBE_MISS:
        return None
    try:
        from pyassist import vdb
        raw = vdb._v().spaceBinding(space)
    except Exception:
        return None
    if not raw:
        _PROBE_MISS.add(space)
        return None
    return space_binding(space)  # Kotlin 侧已持久化，重读库拿规范结构


def _record_binding(space, info):
    """首次语义写入落绑定（best-effort：写失败仅告警，Kotlin 侧自愈路由兜底维持旧行为）。"""
    try:
        def _apply(data):
            data = _normalize_bind(data)
            if space in data["spaces"]:
                return data
            lib = lib_for_dims(data["libs"], info["dims"])
            data["spaces"][space] = {"backend": info["backend"], "model": info.get("model") or "",
                                     "dims": info["dims"], "lib": lib}
            if lib == SEM_LEGACY_DIR:
                data["libs"][SEM_LEGACY_DIR] = info["dims"]
            return data
        statestore.mutate_json(_BIND_DOMAIN, _apply, _bind_path(), {})
    except Exception as e:
        print("[embedder] 绑定记录失败（本次按路由继续）: %s" % e, flush=True)


def rebind(space, backend, model, dims):
    """覆盖/建立空间绑定（vdbrebuild 重建后登记新后端）。返回实际写入的绑定记录。"""
    if backend == "cloud" and not model:
        model = _cfg().get("model") or ""
    result = {}

    def _apply(data):
        data = _normalize_bind(data)
        lib = lib_for_dims(data["libs"], dims)
        b = {"backend": backend, "model": model or "", "dims": int(dims), "lib": lib}
        data["spaces"][space] = b
        if lib == SEM_LEGACY_DIR:
            data["libs"][SEM_LEGACY_DIR] = int(dims)
        result.update(b)
        return data
    statestore.mutate_json(_BIND_DOMAIN, _apply, _bind_path(), {})
    return dict(result)


def unbind(space):
    """摘除空间绑定（重建回退到哈希/主库时调用；下次语义写入重新绑定）。"""
    def _apply(data):
        data = _normalize_bind(data)
        data["spaces"].pop(space, None)
        return data
    statestore.mutate_json(_BIND_DOMAIN, _apply, _bind_path(), {})


def _backend_label(b):
    return {"cloud": "云端", "local": "本地 bge", "hash": "本地哈希"}.get(b, b or "?")


def _local_batch(texts):
    """批量嵌入（本地 upy worker embed，32 条/次）。失败抛异常（调用方按路由回落）。
    timeout 120s：首次调用懒载 onnxruntime+模型（秒级），30s 默认预算对冷载偏紧。"""
    from pyext import upy
    texts = list(texts)
    out = []
    for i in range(0, len(texts), _LOCAL_BATCH):
        chunk = texts[i:i + _LOCAL_BATCH]
        r = upy.call_func("embed", timeout=120, texts=chunk)
        if not r or not r.get("ok"):
            raise RuntimeError("本地嵌入失败: %s" % ((r or {}).get("error") or "worker 无响应"))
        vecs = r.get("result")
        if not isinstance(vecs, list) or len(vecs) != len(chunk):
            raise RuntimeError("本地嵌入响应条数/格式不符")
        out.extend(vecs)
    return out


def _cloud_batch(texts):
    """批量嵌入（OpenAI 兼容 /embeddings，input 数组）。失败抛异常（调用方回退）。
    分批 10 条/次（端点批量上限参差：百炼 25、阿里 MaaS qwen 系 20——真机踩过 25 被拒，
    10 对已知端点都安全；成本只是多几次 HTTP 调用，自用规模无感）。"""
    texts = list(texts)
    out = []
    for i in range(0, len(texts), 10):
        out.extend(_cloud_chunk(texts[i:i + 10]))
    return out


def _cloud_chunk(texts):
    c = _cfg()
    url = c["url"].rstrip("/")
    if not url.endswith("/embeddings"):
        url += "/embeddings"  # 兼容填了完整端点（…/embeddings）与 base（…/v1）两种写法
    headers = {"Content-Type": "application/json"}
    if c.get("key"):
        headers["Authorization"] = "Bearer " + c["key"]
    payload = {"model": c["model"], "input": list(texts)}
    req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                 method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        # 端点拒绝时响应体里有真实原因（批量超限/模型名错/鉴权）——读出来带上，否则只能盲猜
        detail = ""
        try:
            detail = e.read().decode("utf-8", errors="ignore")[:200]
        except Exception:
            pass
        raise RuntimeError("HTTP %s %s" % (e.code, detail))
    data = body.get("data") or []
    data.sort(key=lambda d: d.get("index", 0))  # 按 index 对齐输入顺序
    out = [d.get("embedding") for d in data]
    if len(out) != len(texts) or any(not isinstance(v, list) or not v for v in out):
        raise RuntimeError("embedding 响应条数/格式不符")
    return [[float(x) for x in v] for v in out]


def _embed_bound(texts, space, bound):
    """有绑定空间的严格嵌入：只用绑定后端；不可用/维度不符 → 清晰报错（不静默用错后端，
    维度错了写进库就是语义污染——2026-09 整库重建教训）。"""
    be = bound.get("backend")
    model = bound.get("model") or ""
    dims = int(bound.get("dims") or 0)
    try:
        if be == "local":
            if not local_ready():
                raise RuntimeError("本地模型文件缺失（upy worker 的 %s 未安装）" % _LOCAL_MODEL_NAME)
            vecs = _local_batch(texts)
        elif be == "cloud":
            if not _cloud_configured():
                raise RuntimeError("云端 embedding 端点未配置完整")
            vecs = _cloud_batch(texts)
        else:
            raise RuntimeError("未知绑定后端 %r" % be)
    except Exception as e:
        raise RuntimeError(
            "空间 %s 绑定的 embedding 后端不可用（%s · %s · %d 维）：%s。"
            "请恢复该后端，或在「向量记忆库」页用当前默认后端重建此空间。"
            % (space, _backend_label(be), model, dims, e))
    if texts and dims and any(len(v) != dims for v in vecs):
        raise RuntimeError(
            "空间 %s 绑定维度 %d 与后端 %s 实际产出 %d 不符——请在「向量记忆库」页重建此空间"
            % (space, dims, _backend_label(be), len(vecs[0])))
    return vecs


def _embed_routed(texts):
    """无绑定空间的现行全局路由（auto=本地优先失败回落云端；cloud/local 强制）。
    返回 (vecs, info)，info = {"backend": cloud|local|hash, "model", "dims"}——哈希回退不产生绑定。"""
    b = backend()
    if b in ("local", "auto") and local_ready():
        try:
            vecs = _local_batch(texts)
            d = len(vecs[0]) if vecs else LOCAL_DIMS
            return vecs, {"backend": "local", "model": _LOCAL_MODEL_NAME, "dims": d}
        except Exception as e:
            print("[embedder] 本地嵌入失败（按路由回落）: %s" % e, flush=True)
    if _cloud_configured():
        try:
            vecs = _cloud_batch(texts)
            d = len(vecs[0]) if vecs else int(_cfg().get("dims") or 1024)
            return vecs, {"backend": "cloud", "model": _cfg().get("model") or "", "dims": d}
        except Exception as e:
            print("[embedder] 云端嵌入失败（回退本地哈希）: %s" % e, flush=True)
    return [list(_hash_embed(t or "")) for t in texts], {"backend": "hash", "model": "", "dims": 256}


def embed_batch2(texts, space=None, record_binding=True):
    """批量嵌入 + 路由报告（vdbrebuild 探针用）。语义空间：有绑定严格走绑定（auto 只路由
    新建/无绑定空间）；无绑定走全局路由，首次语义写入成功即持久化绑定。
    record_binding=False（查询/召回路径）时即使路由出语义向量也不钉绑定——
    空空间不能被一次召回提前钉死后端+维度，之后换默认后端反而报「请恢复该后端」（#L11）。
    返回 (list[list[float]], info)，与输入等长对齐。"""
    texts = list(texts)
    if is_sem_space(space):
        bound = space_binding(space) or _probe_binding(space)
        if bound:
            return _embed_bound(texts, space, bound), \
                {"backend": bound["backend"], "model": bound.get("model") or "", "dims": int(bound["dims"])}
        vecs, info = _embed_routed(texts)
        if record_binding and info["backend"] != "hash" and space != REBUILD_SENTINEL:
            _record_binding(space, info)
        return vecs, info
    return [list(_hash_embed(t or "")) for t in texts], {"backend": "hash", "model": "", "dims": 256}


def embed_batch(texts, space=None, record_binding=True):
    """批量嵌入（embed_batch2 的纯向量包装；路由语义见其 docstring）。"""
    return embed_batch2(texts, space, record_binding=record_binding)[0]


def embed(text, space=None, record_binding=True):
    """单条嵌入（embed_batch 的单条包装）。"""
    return embed_batch([text], space, record_binding=record_binding)[0]
