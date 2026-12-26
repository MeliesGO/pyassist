# pyext/forge.py —— 夜间微模型工厂（心智进化三件套 §三）：能力上限由它自己的数据长出来。
# 调用方向：NightOps 训练批（internal:nightops action=forge，WorkManager 充电约束）→
#   train_nightly()；memhook/mind 等消费方 → score()。
#
# 设计（方案 §三，刻意朴素）：
#   - 模型 = 纯 Python SGD 线性头（几 KB 权重、训练秒级、零新增依赖——不引 numpy/torch）
#   - 特征 = memdb._embed 哈希嵌入 256 维（纯函数：宿主/设备逐字节一致，零维度漂移；
#     bge 语义升级留待模型卡按后端绑定，v1 如实定位"规则蒸馏"）
#   - 首发模型 notify_importance：银标签蒸馏 memhook 规则 → 金标签回流（P3）逐月对齐真人偏好
#   - **永不回退门**：challenger holdout F1 ≥ incumbent 才 promote，旧版权重保留可回滚
#   - score 缺模型/维度不符 → None（调用方回落规则，行为可解释）
import json
import math
import os
import random
import time

ROOT_DIR = "pymodels"
REGISTRY = "registry.json"
SAMPLES_CAP = 5000
MIN_TRAIN = 50                 # 最低训练样本数（少于则不训练）
HOLDOUT_MOD = 5                # 每 5 条取 1 条进 holdout（确定性切分）
EPOCHS = 12
LR = 0.15
SEED = 20260101                # 固定种子：同样本同权重（可复现）
FEATURE_DIM = 256              # memdb._embed 维度（模型卡记录；score 时校验）
SCORE_THRESHOLD = 0.65         # 消费方（memhook）的采纳线
LOOKBACK = "-14d"


def _dir():
    return os.path.join(os.environ.get("HOME") or ".", ROOT_DIR)


def _registry_path():
    return os.path.join(_dir(), REGISTRY)


def _weights_path(name, version):
    return os.path.join(_dir(), "%s_v%d.json" % (name, version))


def _samples_path(name):
    return os.path.join(_dir(), "samples", "%s.jsonl" % name)


def _registry():
    try:
        with open(_registry_path(), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _save_registry(reg):
    os.makedirs(_dir(), exist_ok=True)
    tmp = _registry_path() + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(reg, f, ensure_ascii=False, indent=1)
    os.replace(tmp, _registry_path())


def _features(text):
    """特征（memdb._embed 单一来源）：256 维哈希嵌入，确定性。"""
    from pyext import memdb
    return [float(x) for x in memdb._embed(text)]


# ─── 训练器（纯 Python SGD，确定性） ───

def _sigmoid(z):
    z = max(-30.0, min(30.0, z))
    return 1.0 / (1.0 + math.exp(-z))


def train_head(samples, epochs=EPOCHS, lr=LR, seed=SEED, dim=FEATURE_DIM):
    """SGD 线性头（纯函数，确定性）：samples=[(vec,label)] → (w, b)。同 seed 同权重。"""
    w = [0.0] * dim
    b = 0.0
    idx = list(range(len(samples)))
    rng = random.Random(seed)
    for _ in range(epochs):
        rng.shuffle(idx)
        for i in idx:
            vec, y = samples[i]
            z = b
            for j in range(dim):
                if vec[j]:
                    z += w[j] * vec[j]
            g = _sigmoid(z) - y
            for j in range(dim):
                if vec[j]:
                    w[j] -= lr * g * vec[j]
            b -= lr * g
    return w, b


def evaluate(samples, w, b):
    """holdout 指标：accuracy/precision/recall/f1（p≥0.5 判正）。"""
    tp = fp = tn = fn = 0
    for vec, y in samples:
        z = b
        for j in range(len(w)):
            if vec[j]:
                z += w[j] * vec[j]
        pred = 1 if _sigmoid(z) >= 0.5 else 0
        if pred and y:
            tp += 1
        elif pred:
            fp += 1
        elif y:
            fn += 1
        else:
            tn += 1
    prec = tp / (tp + fp) if (tp + fp) else 0.0
    rec = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = 2 * prec * rec / (prec + rec) if (prec + rec) else 0.0
    acc = (tp + tn) / len(samples) if samples else 0.0
    return {"accuracy": round(acc, 3), "precision": round(prec, 3),
            "recall": round(rec, 3), "f1": round(f1, 3), "n": len(samples)}


def _split(samples):
    """确定性切分：每 HOLDOUT_MOD 条取 1 条进 holdout。"""
    hold = [s for i, s in enumerate(samples) if i % HOLDOUT_MOD == 0]
    train = [s for i, s in enumerate(samples) if i % HOLDOUT_MOD != 0]
    return train, hold


def promote(name, labeled, min_train=MIN_TRAIN):
    """训练 + 评估 + 永不回退门：labeled=[(text,label)] → 特征 → holdout 评估 →
    challenger F1 ≥ incumbent 才写权重与注册表。返回 {"ok","version"/"error","metrics"}。"""
    if len(labeled) < min_train:
        return {"ok": False, "error": "样本不足（%d < %d）" % (len(labeled), min_train)}
    pos = sum(1 for _, y in labeled if y)
    if pos == 0 or pos == len(labeled):
        return {"ok": False, "error": "样本单类，无法训练"}
    samples = [(_features(t), y) for t, y in labeled]
    train, hold = _split(samples)
    w, b = train_head(train)
    metrics = evaluate(hold, w, b)
    reg = _registry()
    inc = reg.get(name)
    if inc and metrics["f1"] < float((inc.get("metrics") or {}).get("f1", 0.0)):
        return {"ok": False,
                "error": "holdout F1 %.3f 不及现任 %.3f（永不回退门）"
                         % (metrics["f1"], float((inc.get("metrics") or {}).get("f1", 0.0))),
                "metrics": metrics}
    version = int((inc or {}).get("version") or 0) + 1
    os.makedirs(_dir(), exist_ok=True)
    with open(_weights_path(name, version), "w", encoding="utf-8") as f:
        json.dump({"w": w, "b": b, "dims": FEATURE_DIM}, f)
    reg[name] = {"version": version, "trained_at": int(time.time()),
                 "n_samples": len(labeled), "dims": FEATURE_DIM,
                 "metrics": metrics, "weights": _weights_path(name, version),
                 "status": "promoted"}
    _save_registry(reg)
    print("[forge] %s v%d 上岗：%s" % (name, version, json.dumps(metrics)))
    return {"ok": True, "version": version, "metrics": metrics}


def score(name, text):
    """推理面：{"score","version"}；缺模型/维度不符 → None（调用方回落规则）。"""
    reg = _registry().get(name)
    if not reg:
        return None
    if int(reg.get("dims") or 0) != FEATURE_DIM:
        return None   # 模型卡维度不符（如跨特征后端）→ 回落规则
    try:
        with open(reg.get("weights") or _weights_path(name, int(reg.get("version") or 1)),
                  encoding="utf-8") as f:
            wt = json.load(f)
        if int(wt.get("dims") or 0) != FEATURE_DIM:
            return None
        vec = _features(text)
        if len(vec) != FEATURE_DIM:
            return None
        w, b = wt["w"], float(wt["b"])
        z = b
        for j in range(FEATURE_DIM):
            if vec[j]:
                z += w[j] * vec[j]
        return {"score": round(_sigmoid(z), 3), "version": reg.get("version")}
    except Exception:
        return None


# ─── 样本库（cap + 去重）与首发模型的银标签 ───

def add_samples(name, labeled):
    """样本入库（text 去重、cap 最旧挤出）：labeled=[(text,label)]。返回库内总数。"""
    path = _samples_path(name)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    merged = {}
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                try:
                    s = json.loads(line)
                    merged[s["text"]] = s["label"]
                except Exception:
                    continue
    except Exception:
        pass
    for t, y in labeled:
        merged[str(t)[:200]] = 1 if y else 0
    items = list(merged.items())[-SAMPLES_CAP:]
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        for t, y in items:
            f.write(json.dumps({"text": t, "label": y}, ensure_ascii=False) + "\n")
    os.replace(tmp, path)
    return len(items)


def load_samples(name):
    try:
        out = []
        with open(_samples_path(name), encoding="utf-8") as f:
            for line in f:
                try:
                    s = json.loads(line)
                    out.append((s["text"], 1 if s["label"] else 0))
                except Exception:
                    continue
        return out
    except Exception:
        return []


def collect_notify_samples(now=None):
    """银标签采集：dspace notify 流（14 天）→ memhook 规则打标（单一来源）。"""
    labeled = []
    try:
        from pyext import dspace, memhook
        for r in dspace.query("notify", since=LOOKBACK, limit=3000, order="asc"):
            title = str(r.get("title") or "")
            text = str(r.get("text") or "")
            combined = (title + " " + text).strip()
            if len(combined) < 4:
                continue
            labeled.append((combined[:160], 1 if memhook.memworthy(title, text) else 0))
    except Exception as e:
        print("[forge] 银标签采集失败（忽略）: %s" % e)
    return labeled


def train_nightly(now=None):
    """NightOps forge 阶段入口：采集 → 入库 → 训练升级门。零数据/不足 → 如实报告不炸。"""
    labeled = collect_notify_samples(now)
    total = add_samples("notify_importance", labeled) if labeled else 0
    merged = load_samples("notify_importance")
    r = promote("notify_importance", merged)
    out = {"collected": len(labeled), "pool": total, "promote": r}
    try:
        from pyext import dspace
        dspace.append("forge", {"event": "train", "model": "notify_importance",
                                "pool": total,
                                "f1": (r.get("metrics") or {}).get("f1"),
                                "ok": bool(r.get("ok"))})
    except Exception:
        pass
    print("[forge] 夜训完成：%s" % json.dumps(out, ensure_ascii=False)[:200])
    return out
