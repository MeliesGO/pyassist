# pyext/mind.py —— 持续心智 P0 规则版 + M2 LLM 消化批（docs/心智进化三件套施工方案.md §一）。
# 调用方向：NightOps 主批（internal:nightops stages=mind）→ daily_batch()；mindctx.S1 → now_line()。
# 世界模型三层（方案 §1.2）：① state.db state_kv[mind_now] 当前情境（≤800 字，mindctx 直读；
#   旧 $HOME/mind_now.json 仅首次迁移只读读取）② 摘要链 $HOME/mind_digests.jsonl（每批一条，cap 200）
#   ③ 语义蒸馏层（后续挂 memdistill，本文件不含）。
# M2 LLM 消化（M0 门禁 PASS：4B 热批 ~21s，见方案 §1.5）：
#   - 端点策略：搭便车优先（11435 已运行即用）→ 充电时经服务管家临时拉起（测完即拆，门禁验证过的动作）
#     → 都不可用 / 解析失败 → fail-open 回落规则压缩（本文件 P0 路径，永不因 LLM 失败丢批）
#   - Qwen3 思考模型实测（门禁 §1.5）：max_tokens ≥512 且剥 <think>；JSON 校验容错思考残留
# 敏感剔除与 memhook 单一来源（_OTP_WORDS）。
import json
import os
import re
import time
import urllib.request

from pyext import statestore

NOW_FILE = "mind_now.json"
DIGEST_FILE = "mind_digests.jsonl"
STATE_FILE = "mind_state.json"
_DOMAINS = {NOW_FILE: "mind_now", STATE_FILE: "mind_state"}
DIGEST_CAP = 200                 # 摘要链上限（约 7 天批频）
FRESH_SEC = 2 * 3600             # mind_ctx 注入的新鲜阈值（超龄回落 situation snapshot）
_ATTENTION_CAP = 3
_SPACES = ("screen", "notify", "runs", "actions", "triggers")

# ─── M2 常量 ───
LLM_PORT = 11435                 # 与 LlamaCppCore.SERVER_PORT 同源（Kotlin 托管的服务端口）
LLM_LOAD_BUDGET_SEC = 170        # 临时服务模型加载预算（2.3GB 实测 ~2-3 分钟内）
DIGEST_MAX_TOKENS = 512          # 门禁实测：思考段会耗尽小 max_tokens
LLM_RETRIES = 2                  # 解析失败重试（含首发共 3 次；仍败 fail-open）
_THINK_RE = re.compile(r"<think>[\s\S]*?</think>|<think>[\s\S]*$", re.M)
_BAD_RATE_WARN = 0.3             # 近 10 批坏批率告警线（方案 §1.4）

_DIGEST_SYS = ('你是持续心智消化器。把事件增量压缩为严格 JSON：'
               '{"now":"一句话当前情境，不超过60字","attention":["值得注意的事，最多3条，每条不超过40字"],'
               '"facts":["事实要素（数字/时间/金额/单号），最多3条"]}。只输出 JSON，无其他文字。/no_think')


def _path(name):
    return os.path.join(os.environ.get("HOME") or ".", name)


def _load_json(name, default):
    domain = _DOMAINS.get(name)
    if domain:
        return statestore.get_json(domain, _path(name), default)
    try:
        with open(_path(name), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def _save_json(name, data):
    domain = _DOMAINS.get(name)
    if domain:
        statestore.put_json(domain, data)
        return
    tmp = "%s.%s.tmp" % (_path(name), uuid.uuid4().hex[:8])
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(tmp, _path(name))


def _load_jsonl(name):
    """JSONL 逐行解析（坏行跳过；文件缺失/损坏 → []）。
    ⚠️ 摘要链是 JSONL 不是单文档 JSON——用 json.load 读多行会 "Extra data" 异常，
    静默回落 [] 导致整链被下一批覆写（真机验证抓出的数据丢失 bug，测试钉死）。"""
    out = []
    try:
        with open(_path(name), encoding="utf-8") as f:
            for line in f:
                try:
                    out.append(json.loads(line))
                except Exception:
                    continue
    except Exception:
        pass
    return out


def _save_jsonl(name, items):
    """JSONL 写侧（与 _load_jsonl 配对——一对象一行；用 _save_json 写列表会让
    读取端解析出嵌套 list，distill/摘要链全乱——真机验证抓出的格式分裂 bug）。"""
    os.makedirs(os.path.dirname(_path(name)) or ".", exist_ok=True)
    tmp = _path(name) + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        for it in items:
            f.write(json.dumps(it, ensure_ascii=False) + "\n")
    os.replace(tmp, _path(name))


def load_now():
    """读当前世界模型（缺失/损坏返回 None——调用方回落 situation snapshot）。"""
    d = _load_json(NOW_FILE, None)
    return d if isinstance(d, dict) and d.get("updated_at") else None


def now_line(max_age_sec=FRESH_SEC, now=None, budget=60):
    """mindctx 注入行（M3）：mind_now 新鲜 → 「近况：…」（≤budget 字）；超龄/缺失 → 空串。"""
    now = now if now is not None else time.time()
    d = load_now()
    if not d or now - float(d.get("updated_at") or 0) > max_age_sec:
        return ""
    att = [a for a in (d.get("attention") or []) if a]
    if not att:
        return ""
    return ("近况：" + "；".join(att))[:budget]


def _collect(space, since_ms):
    """读一个空间的增量行（since 上界由游标控制；best-effort，空/损坏 → []）。"""
    try:
        from pyext import dspace
        return dspace.query(space, since=since_ms, limit=2000, order="asc")
    except Exception:
        return []


def compress(deltas, situation_line, now=None):
    """规则压缩（纯函数，可测）：增量行 → mind_now dict。

    deltas: {"notify": [...], "runs": [...], "actions": [...], "screen": [...], "triggers": [...]}
    敏感剔除与 memhook 单一来源；attention = 取件/账单/日程事实 + 失败任务焦点，≤3 条。"""
    now = now if now is not None else time.time()
    try:
        from pyext import memhook
        otp_words = memhook._OTP_WORDS
        memworthy = memhook.memworthy
    except Exception:
        otp_words, memworthy = ("验证码", "校验码"), (lambda t, x: None)

    # 通知：按标题折叠计数 + memhook 事实抽取（attention 候选）
    titles, facts, pkg_n = {}, [], {}
    for r in deltas.get("notify") or []:
        title = str(r.get("title") or "").strip()
        text = str(r.get("text") or "")
        if title:
            titles[title] = titles.get(title, 0) + 1
        pkg = str(r.get("package") or "?")
        pkg_n[pkg] = pkg_n.get(pkg, 0) + 1
        combined = (title + " " + text)
        if not any(w in combined for w in otp_words):
            f = memworthy(title, text)
            if f and f not in facts:
                tm = time.strftime("%H:%M", time.localtime(float(r.get("ts") or now * 1000) / 1000))
                facts.append("%s %s" % (tm, f))
    # 任务：成败计数 + 最新失败焦点
    runs_ok = runs_fail = 0
    last_fail = ""
    for r in deltas.get("runs") or []:
        st = str(r.get("status") or "").lower()
        if st in ("success", "ok", "done"):
            runs_ok += 1
        elif st and st not in ("running",):
            runs_fail += 1
            last_fail = str(r.get("name") or r.get("displayName") or last_fail) or last_fail
    # 动作：工具计数 top3
    tools = {}
    for r in deltas.get("actions") or []:
        t = str(r.get("tool") or "").strip()
        if t:
            tools[t] = tools.get(t, 0) + 1
    top_tools = sorted(tools.items(), key=lambda kv: -kv[1])[:3]
    # 屏幕：不同应用数 + 最新采样
    screen_pkgs = {str(r.get("pkg") or "?") for r in deltas.get("screen") or []}

    attention = facts[:_ATTENTION_CAP - 1]
    if runs_fail:
        attention.append("%d 个任务失败%s" % (runs_fail, ("（最新：%s）" % last_fail[:16]) if last_fail else ""))
    attention = attention[:_ATTENTION_CAP]

    # 开环：活跃目标进度
    open_loops = []
    try:
        from pyext import goals
        for g in goals.list_active()[:3]:
            plan = g.get("plan") or []
            done = sum(1 for s in plan if s.get("status") == "done")
            open_loops.append({"title": str(g.get("title") or "")[:14], "progress": "%d/%d" % (done, len(plan))})
    except Exception:
        open_loops = []

    # people：世界模型 Entity 层优先——真实来往会话（world.backfill 夜批维护）；
    # world 未就绪回落包名计数（旧口径，名不副实但聊胜于无）
    people = []
    try:
        from pyext import world as _world
        people = [{"name": t["name"], "n": t["msg_count"]}
                  for t in (_world.stats() or {}).get("top_conversations", [])[:5]]
    except Exception:
        people = []
    if not people:
        people = [{"pkg": p, "n": n} for p, n in sorted(pkg_n.items(), key=lambda kv: -kv[1])[:3]]
    return {
        "updated_at": int(now),
        "now": situation_line[:120],
        "attention": attention,
        "open_loops": open_loops,
        "people": people,
        "stats": {
            "notify_n": sum(titles.values()), "notify_titles": len(titles),
            "runs_ok": runs_ok, "runs_fail": runs_fail,
            "actions_n": sum(tools.values()),
            "top_tools": [t for t, _ in top_tools],
            "screen_pkgs": len(screen_pkgs), "triggers_n": len(deltas.get("triggers") or []),
        },
    }


def _digest_line(mn):
    st = mn.get("stats") or {}
    parts = ["通知 %d 条" % st.get("notify_n", 0),
             "任务 %d 成 %d 败" % (st.get("runs_ok", 0), st.get("runs_fail", 0)),
             "动作 %d 次" % st.get("actions_n", 0)]
    att = "；".join((mn.get("attention") or [])[:2])
    line = "，".join(parts)
    return (line + ("；关注：" + att) if att else line)[:200]


# ─── M2：LLM 消化（端点策略：搭便车 → 充电临时拉起 → fail-open 回落规则） ───

def _http(url, payload=None, timeout=300):
    req = urllib.request.Request(
        url, data=json.dumps(payload).encode() if payload is not None else None,
        headers={"Content-Type": "application/json"},
        method="POST" if payload is not None else "GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode())


def _server_healthy():
    """llama-server（11435）健康探活：健康才搭便车，绝不主动为白天批拉起。
    （llama-server 就绪=200；加载中=503 → urlopen 抛 HTTPError → False）"""
    try:
        _http("http://127.0.0.1:%d/health" % LLM_PORT, timeout=5)
        return True
    except Exception:
        return False


def _server_model():
    """/v1/models 取模型 id（llama-server 加载完才就绪，模型名由启动参数决定）。"""
    try:
        d = _http("http://127.0.0.1:%d/v1/models" % LLM_PORT, timeout=10)
        return ((d.get("data") or [{}])[0].get("id") or "local")
    except Exception:
        return "local"


def _charging():
    """充电判定（pyassist device 桥；DeviceApi.battery）。桥不可用 → False（宁省勿耗）。"""
    try:
        from pyassist import _bridge
        bm = _bridge.get_bridge().device.battery()
        return bool(bm is not None and bm.get("charging"))
    except Exception:
        return False


_TEMP_SVC = "mindllm"
_TEMP_CMD = ("/usr/local/llama/llama-server --host 127.0.0.1 --port %d "
             "-m /root/models/llm/%%s -t 6 -c 4096 -fa on -ctk q4_0 -ctv q4_0" % LLM_PORT)
_TEMP_MODEL_FILE = "Qwen3-4B-Q4_K_M.gguf"   # 与门禁实测同款；模型目录已有即复用


def _temp_server_up():
    """充电时经服务管家临时拉起（门禁验证过的动作序列）；返回是否就绪。"""
    try:
        from pyext import services
        if not services.available():
            return False
        r = services.save({"name": _TEMP_SVC, "cmd": _TEMP_CMD % _TEMP_MODEL_FILE,
                           "workdir": "/root", "restart": "no", "autostart": False})
        if not r.get("ok"):
            return False
        if not services.start(_TEMP_SVC).get("ok"):
            services.remove(_TEMP_SVC)
            return False
        deadline = time.time() + LLM_LOAD_BUDGET_SEC
        while time.time() < deadline:
            if _server_healthy():
                return True
            time.sleep(3)
        return False
    except Exception:
        return False


def _temp_server_down():
    try:
        from pyext import services
        services.stop(_TEMP_SVC)
        services.remove(_TEMP_SVC)
    except Exception:
        pass


def _strip_think(txt):
    return _THINK_RE.sub("", txt or "").strip()


def _parse_digest(txt):
    """从模型输出提取消化 JSON（容错思考残留/首尾杂text）：合法且字段齐 → 归一化 dict；否则 None。"""
    body = _strip_think(txt)
    i, j = body.find("{"), body.rfind("}")
    if i < 0 or j <= i:
        return None
    try:
        d = json.loads(body[i:j + 1])
    except Exception:
        return None
    if not isinstance(d, dict) or not str(d.get("now") or "").strip():
        return None
    att = [str(a).strip()[:40] for a in (d.get("attention") or []) if str(a).strip()]
    facts = [str(a).strip()[:60] for a in (d.get("facts") or []) if str(a).strip()]
    return {"now": str(d["now"]).strip()[:120],
            "attention": att[:_ATTENTION_CAP], "facts": facts[:_ATTENTION_CAP]}


def _llm_chat_digest(model, user_text, port=LLM_PORT):
    payload = {"model": model, "temperature": 0.2, "max_tokens": DIGEST_MAX_TOKENS,
               "messages": [{"role": "system", "content": _DIGEST_SYS},
                            {"role": "user", "content": user_text}]}
    body = _http("http://127.0.0.1:%d/v1/chat/completions" % port, payload)
    txt = (body.get("choices") or [{}])[0].get("message", {}).get("content", "")
    return _parse_digest(txt)


def _digest_user_text(deltas, situation_line):
    """事件增量 → 紧凑文本（≤20 行；标题折叠后取样，敏感剔除沿用 compress 同源规则）。"""
    try:
        from pyext import memhook
        otp_words, memworthy = memhook._OTP_WORDS, memhook.memworthy
    except Exception:
        otp_words, memworthy = ("验证码", "校验码"), (lambda t, x: None)
    lines = []
    if situation_line:
        lines.append("情境：" + situation_line[:60])
    for r in (deltas.get("notify") or [])[-14:]:
        title = str(r.get("title") or "")
        text = str(r.get("text") or "")[:40]
        combined = title + text
        if any(w in combined for w in otp_words):
            continue
        tm = time.strftime("%H:%M", time.localtime(float(r.get("ts") or 0) / 1000))
        lines.append("- %s 通知[%s] %s" % (tm, title[:12], text))
    for r in (deltas.get("runs") or [])[-4:]:
        if str(r.get("status") or "").lower() not in ("success", "ok", "done", ""):
            lines.append("- 运行[%s] %s" % (str(r.get("name") or "")[:16], r.get("status")))
    for r in (deltas.get("actions") or [])[-4:]:
        lines.append("- 动作[%s]" % str(r.get("tool") or "")[:16])
    return "\n".join(lines[:20]) or "（无显著事件）"


def _llm_digest(deltas, situation_line, tier="local_small"):
    """LLM 消化（含重试）：tier=local_small → 小档(11436)优先、4B 回落；
    tier=local_big → 仅 4B。成功 → {"now","attention","facts"}；重试仍败 → None（fail-open）。"""
    user_text = _digest_user_text(deltas, situation_line)
    ports = [11435]
    if tier == "local_small":
        try:
            from pyext import tinyllm
            if tinyllm.ensure():
                ports = [tinyllm.PORT, 11435]   # 小档优先，4B 兜底
            else:
                ports = [11435]
        except Exception:
            ports = [11435]
    model = _server_model()
    last = None
    for _ in range(LLM_RETRIES + 1):
        for port in ports:
            try:
                last = _llm_chat_digest(model, user_text, port=port)
                if last:
                    return last
            except Exception:
                continue
        user_text += "\n（提醒：只输出严格 JSON）"
    return last


def daily_batch(now=None):
    """夜循环 mind 阶段入口：增量游标 → 规则压缩（兜底基线）→ LLM 消化（可用则升格）
    → mind_now + 摘要链。零增量 → quiet 计数 +1、不重写。返回 {"ok","empty","via","stats"}。"""
    now = now if now is not None else time.time()
    state = _load_json(STATE_FILE, {"cursors": {}, "quiet_batches": 0})
    cursors = state.get("cursors") or {}
    deltas, max_ts = {}, {}
    for space in _SPACES:
        since = float(cursors.get(space) or 0)
        rows = _collect(space, since + 1)   # +1ms 防边界重读
        deltas[space] = rows
        if rows:
            max_ts[space] = max(float(r.get("ts") or 0) for r in rows)
    total = sum(len(v) for v in deltas.values())
    if total == 0:
        state["quiet_batches"] = int(state.get("quiet_batches") or 0) + 1
        _save_json(STATE_FILE, state)
        print("[mind] 批次空转（连续 %d 次无增量）" % state["quiet_batches"])
        return {"ok": True, "empty": True}
    try:
        from pyext import situation
        situation_line = situation.context_line(now)
    except Exception:
        situation_line = ""
    mn = compress(deltas, situation_line, now=now)
    mn["quiet_batches"] = 0
    mn["digest_via"] = "rule"

    # M4 节流：LLM 资格 = 增量足够大 或 规则 attention 有高优事实；连续空转 ≥3 批降频。
    # 增量太小不值得烧推理（规则版已足够），有事实要素则升级 LLM 提炼。
    facts_present = bool(mn.get("attention"))
    quiet = int(state.get("quiet_batches") or 0)
    llm_allowed = (total >= 5 or facts_present) and quiet < 3

    # 算力路由（R0）：mind_digest 档位裁决——rule 直接跳过 LLM，其余档按既有本地链路
    route_rule = False
    try:
        from pyext import routing
        _route = routing.resolve("mind_digest")
        if _route["tier"] == "rule":
            route_rule = True
            llm_allowed = False
    except Exception:
        pass

    # M2：LLM 消化（路由裁决 tier；local_small 小档优先；4B 搭便车/充电临时拉起；fail-open 不丢批）
    llm_out, temp_started, llm_attempted = None, False, False
    digest_tier = "local_big"
    try:
        from pyext import routing as _routing
        digest_tier = _routing.resolve("mind_digest")["tier"]
    except Exception:
        pass
    try:
        if llm_allowed and digest_tier == "local_big" and not _server_healthy() and _charging():
            temp_started = _temp_server_up()
        llm_attempted = llm_allowed and (_server_healthy() or digest_tier == "local_small")
        if llm_attempted:
            llm_out = _llm_digest(deltas, situation_line, tier=digest_tier)
        elif not llm_allowed:
            mn["digest_via"] = "rule" if route_rule else "rule_throttled"
    finally:
        if temp_started:
            _temp_server_down()
    if llm_out:
        mn["now"] = llm_out["now"]
        if llm_out["attention"]:
            mn["attention"] = llm_out["attention"]
        mn["facts"] = llm_out["facts"]
        mn["digest_via"] = "llm"
    if llm_attempted:
        _mark(state, bool(llm_out))
        try:
            from pyext import routing
            routing.record("mind_digest", mn.get("digest_via") or "rule",
                           ok=bool(llm_out))
        except Exception:
            pass

    _save_json(NOW_FILE, mn)
    # 摘要链（cap 200；带 via 供覆盖率统计）
    try:
        lines = _load_jsonl(DIGEST_FILE)
        if isinstance(lines, list):
            entry = {"ts": int(now), "via": mn.get("digest_via"), "summary": _digest_line(mn)}
            if mn.get("facts"):
                entry["facts"] = mn["facts"]
            lines.append(entry)
            _save_jsonl(DIGEST_FILE, lines[-DIGEST_CAP:])
    except Exception:
        pass
    cursors.update({k: int(v) for k, v in max_ts.items()})
    state["cursors"] = cursors
    state["quiet_batches"] = 0
    state["last_batch"] = int(now)
    _save_json(STATE_FILE, state)
    distill_old(now=now)
    print("[mind] 已更新（%s）：%s" % (mn.get("digest_via"), _digest_line(mn)[:80]))
    return {"ok": True, "empty": False, "via": mn.get("digest_via"), "stats": mn.get("stats") or {}}


DISTILL_AFTER_SEC = 7 * 86400      # 摘要超龄线（进语义层）
DISTILL_EVERY_SEC = 7 * 86400      # 蒸馏执行频率（7 天一次）
DISTILL_MIN_BATCH = 3              # 至少攒够 3 条超龄摘要才写 vdb


def distill_old(now=None):
    """M5 语义沉淀：摘要链中超龄（>7 天）未蒸馏的条目 → vdb agent 空间（kind="mind"）。
    vdb 不可用（宿主/未装 zvec）静默跳过；成功后打标记防重复。best-effort。"""
    now = now if now is not None else time.time()
    try:
        lines = _load_jsonl(DIGEST_FILE)
        if not isinstance(lines, list):
            return {"ok": False, "distilled": 0}
        cutoff = now - DISTILL_AFTER_SEC
        old = [l for l in lines if not l.get("distilled") and float(l.get("ts") or 0) < cutoff * 1000]
        if len(old) < DISTILL_MIN_BATCH:
            return {"ok": True, "distilled": 0}
        # 走 memdb 私有记忆（D4 召回通道；真机实证可用）。vdb agent 空间当前
        # upsert 全败（zvec INTERNAL_ERROR 8，待向量记忆页重建修复）——修复后可切回。
        from pyext import memdb
        written = 0
        for l in old:
            r = memdb.db().remember("mind", str(l.get("summary") or "")[:300],
                                    meta={"ts": l.get("ts"), "via": "mind_digest"})
            if isinstance(r, dict) and r.get("ok"):
                l["distilled"] = True
                written += 1
        if written:
            _save_jsonl(DIGEST_FILE, lines)
        state = _load_json(STATE_FILE, {})
        state["last_distill"] = int(now)
        _save_json(STATE_FILE, state)
        print("[mind] 语义沉淀 %d 条摘要 → agent 空间" % written)
        return {"ok": True, "distilled": written}
    except Exception as e:
        print("[mind] 语义沉淀失败（忽略）: %s" % e)
        return {"ok": False, "distilled": 0, "error": str(e)}


def _mark(state, ok):
    """消化健康记账（滚动 10 批，True=LLM 成功）：坏批率超线打告警（反思可查 mind_state）。"""
    h = state.setdefault("digest_health", {})
    recent = list(h.get("recent") or [])
    recent.append(1 if ok else 0)
    h["recent"] = recent[-10:]
    state["digest_health"] = h
    if len(recent) >= 4:
        bad_rate = 1.0 - sum(recent) / float(len(recent))
        if bad_rate > _BAD_RATE_WARN:
            print("[mind] ⚠️ LLM 消化坏批率 %.0f%%（近 %d 批），失败批已回落规则压缩"
                  % (bad_rate * 100, len(recent)))
