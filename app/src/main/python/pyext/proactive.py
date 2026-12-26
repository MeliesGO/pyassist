# pyext/proactive.py —— 主动开口闸（主动智能 P0+S0/S1）：决定「什么时候像朋友一样说话」。
# 调用方向：Kotlin 调度（ProactiveScheduler）/事件链（internal:proactive）→ main() →
#   should_speak() 眼色闸 → persona_voice.render() → chat_post 上屏。
# 状态：$HOME/state.db 的 state_kv[domain=proactive_state]（旧 proactive_state.json 首次读取导入一次）。
#
# 设计（方案§二原则）：时机>频率、眼色>表达、宁缺毋滥。
#   should_speak(scene, situation) -> Speak | None
#   Speak = {"scene", "body", "style", "silent"}（silent=只入库不弹通知）
# 闸门顺序：①免打扰→静默 ②配额→拒绝 ③已拒同场景→拒绝 ④眼色条件→拒绝/静默 ⑤放行
import json
import os
import time

from pyext import statestore

_STATE_FILE = "proactive_state.json"

# 每日主动开口配额（宁缺毋滥；silent 不占配额——日报类不烦人）
DAILY_QUOTA = 5
# 免打扰时段（与 ChatApi.chat_quiet_from/to 对齐，默认 22:00-07:00）
QUIET_FROM_HOUR = 22
QUIET_TO_HOUR = 7
# 深夜提醒：23:30-05:00 屏幕还亮才提，每天最多 1 次
NIGHT_FROM_MIN = 23 * 60 + 30
NIGHT_TO_MIN = 5 * 60


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def _load():
    try:
        d = statestore.get_json("proactive_state", _state_path(), {})
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def _save(d):
    try:
        statestore.put_json("proactive_state", d)
    except Exception as e:
        print("[proactive] 状态写入失败（忽略）: %s" % e)


def _today(now=None):
    return time.strftime("%Y%m%d", time.localtime(now if now is not None else time.time()))


def _day_reset(now=None):
    """跨天清空今日计数。返回今日状态块。"""
    st = _load()
    t = _today(now)
    if st.get("day") != t:
        st = {"day": t, "spoken": [], "rejected": [], "night_said": False}
        _save(st)
    return st


def _is_quiet(now=None):
    """免打扰时段判定（22:00-07:00；from==to 不启用）。"""
    lt = time.localtime(now if now is not None else time.time())
    h = lt.tm_hour
    if QUIET_FROM_HOUR == QUIET_TO_HOUR:
        return False
    if QUIET_FROM_HOUR > QUIET_TO_HOUR:
        return h >= QUIET_FROM_HOUR or h < QUIET_TO_HOUR
    return QUIET_FROM_HOUR <= h < QUIET_TO_HOUR


def is_night_window(now=None):
    """深夜窗口（23:30-05:00）。"""
    lt = time.localtime(now if now is not None else time.time())
    mins = lt.tm_hour * 60 + lt.tm_min
    return mins >= NIGHT_FROM_MIN or mins < NIGHT_TO_MIN


def quota_left(now=None):
    """今日剩余开口配额。"""
    st = _day_reset(now)
    quota = DAILY_QUOTA
    # Lab L3：配额实验 running → 日轮换臂值（proactive.py 不依赖 agent，独立解析）
    try:
        from pyext import lab as _lab
        _e = _lab.running_for("proactive_quota")
        if _e:
            quota = _e["arms"][_lab.arm_for(_e, now=now)]
    except Exception:
        pass
    return max(0, quota - len(st.get("spoken") or []))


def mark_spoken(scene, now=None):
    """记一次开口（占配额）。"""
    # Lab L3：开口计数信号（配额实验的 v1 信号=计数；阅读/赞踩归因属 L4）
    try:
        from pyext import lab as _lab
        _e = _lab.running_for("proactive_quota")
        if _e:
            _lab.record_signal(_e["id"], _lab.arm_for(_e, now=now), True)
    except Exception:
        pass
    st = _day_reset(now)
    spoken = st.get("spoken") or []
    spoken.append({"scene": scene, "ts": now if now is not None else time.time()})
    st["spoken"] = spoken[-20:]  # 只留最近 20 条防膨胀
    _save(st)


def mark_rejected(scene, now=None):
    """记一次被拒/点踩（同类今日不再提）。"""
    st = _day_reset(now)
    rej = st.get("rejected") or []
    if scene not in rej:
        rej.append(scene)
    st["rejected"] = rej
    _save(st)


def was_rejected(scene, now=None):
    return scene in (_day_reset(now).get("rejected") or [])


def already_spoken(scene, now=None):
    """同场景今天是否已说过（防重复）。"""
    st = _day_reset(now)
    return any(s.get("scene") == scene for s in (st.get("spoken") or []))


def mark_night_said(now=None):
    st = _day_reset(now)
    st["night_said"] = True
    _save(st)


def night_already_said(now=None):
    return bool(_day_reset(now).get("night_said"))


# ─── 破窗（主动形态研究 §二维度1「重」）────────────────────
# 真紧急才破窗：悬浮系统通知（notifyHigh），不用打开 App 就看到。
# 破窗不占聊天配额（紧急事必须到），但每天仍限次数（防滥用）。
ALERT_DAILY_MAX = 3

def alert(title, text, now=None):
    """破窗：发悬浮系统通知（heads-up）。真紧急用，别滥用。

    title：短标题（「电量告急」「会议提醒」）
    text：正文一句话
    返回 {"ok", "silent"}。
    """
    now = now if now is not None else time.time()
    title = (title or "提醒").strip()[:20]
    text = (text or "").strip()[:120]
    if not text:
        return {"ok": False, "error": "空正文"}
    # 每日破窗上限（紧急≠无限）
    st = _day_reset(now)
    alerts = st.get("alerts") or []
    if len(alerts) >= ALERT_DAILY_MAX:
        print("[proactive] 破窗已达每日上限 %d，降级为静默" % ALERT_DAILY_MAX)
        return {"ok": True, "silent": True, "reason": "上限降级"}
    try:
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        # notifyHigh = channel_agent heads-up 悬浮通知
        bridge.notify.notifyHigh(title, text, 9000 + len(alerts))
        alerts.append({"ts": now, "title": title})
        st["alerts"] = alerts
        _save(st)
        print("[proactive] 破窗通知：%s | %s" % (title, text[:40]))
        return {"ok": True, "silent": False}
    except Exception as e:
        print("[proactive] 破窗失败（忽略）: %s" % e)
        return {"ok": False, "error": str(e)}


def is_alert_scene(scene):
    """该场景是否值得破窗（真紧急）。"""
    return scene in ("battery_alert", "meeting_soon", "security", "urgent_remind")


# ─── 眼色闸（核心）────────────────────────────────────────
def should_speak(scene, situation=None, now=None, force=False):
    """开口决策：返回 Speak dict 或 None（不开口）。

    scene：场景标签（morning/evening/night/report/remind/got_package/…）
    situation：situation.snapshot() 或 context dict（眼色条件），可空
    force=True 跳过配额/已拒（用户显式触发「立即反思」类）
    """
    now = now if now is not None else time.time()
    situation = situation or {}
    quiet = _is_quiet(now)

    # ① 配额 + 已拒 + 已说（force 跳过）
    if not force:
        if was_rejected(scene, now):
            return None
        if already_spoken(scene, now):
            return None
        # 深夜提醒单独限 1 次/天
        if scene == "night" and night_already_said(now):
            return None

    # ② 眼色条件（情境驱动的拒绝/静默）
    # 深夜提醒：必须真在深夜窗口且屏幕还亮
    if scene == "night":
        if not is_night_window(now):
            return None
        if "screen_on" not in situation and "late_night" not in situation:
            # 无情境信息时保守不提（宁缺毋滥）
            return None
    # 到家/提醒类：若在勿扰中 → 静默
    silent = False
    if quiet:
        silent = True
    if "dnd_on" in situation or "silent_mode" in situation:
        silent = True
    # 专注检测（screen_stared 连续盯屏）→ 非紧急场景静默
    if "screen_stared" in situation and scene not in ("night", "got_package"):
        silent = True

    # ③ 剩余配额（silent 不占配额，但日报/report 也不宜无限）
    if not force and not silent:
        if quota_left(now) <= 0:
            return None

    return {"scene": scene, "silent": silent, "ts": now}


# ─── 场景模板（给 persona_voice.render 的事实正文）──────────
def build_body(scene, payload=None):
    """场景正文（不带语气）。payload 为场景附加数据 dict。"""
    payload = payload or {}
    if scene == "morning":
        from pyext import persona_voice as pv
        # 调用方已写好正文（pursuit 晨间计划等）直接用；否则按 tasks 拼模板
        what = (payload.get("what") or "").strip()
        if what:
            return what
        pending = payload.get("pending") or []
        return pv.morning_body(tasks=payload.get("tasks"), yesterday=payload.get("yesterday"),
                               pending=pending)
    if scene == "evening":
        from pyext import persona_voice as pv
        return pv.report_body(payload.get("what") or "今天暂无要汇报的。")
    if scene == "night":
        from pyext import persona_voice as pv
        return pv.night_body(screen_long=bool(payload.get("screen_long")))
    if scene == "report":
        from pyext import persona_voice as pv
        return pv.report_body(payload.get("what") or "")
    if scene == "remind":
        from pyext import persona_voice as pv
        return pv.remind_body(payload.get("what") or "")
    if scene == "revisit":
        # 回访正文由 companion 生成，这里透传
        return (payload.get("what") or "").strip()
    if scene == "got_package":
        code = payload.get("code") or ""
        return "有个取件码 %s，要我帮你记下吗？" % code if code else "有个快递/取件码通知，要看看吗？"
    # 通用
    return (payload.get("what") or "").strip()


# ─── 生成一条完整主动消息（眼色闸 + 人格渲染）────────────────
def compose(scene, payload=None, situation=None, style="warm",
            memory_bits=None, now=None, force=False):
    """端到端：should_speak → build_body → persona_voice.render。
    返回 {"ok": True, "text", "silent", "scene"} 或 {"ok": False, "reason": "..."}。
    """
    now = now if now is not None else time.time()
    decision = should_speak(scene, situation, now=now, force=force)
    if not decision:
        return {"ok": False, "reason": "眼色闸拒绝"}
    body = build_body(scene, payload)
    from pyext import persona_voice as pv
    from pyext import situation as sit
    ctx_line = ""
    try:
        ctx_line = sit.context_line(now)
    except Exception:
        ctx_line = ""
    # 姿态（主动形态研究 §二维度2）：scene 自动映射，可显式覆盖
    stance = payload.get("stance") if isinstance(payload, dict) else None
    text = pv.render(body, scene=scene, style=style, stance=stance,
                     context_line=ctx_line, memory_bits=memory_bits)
    if not text.strip():
        return {"ok": False, "reason": "渲染空文本"}
    # S3 心智层审稿：模板渲染后、mark_spoken 之前过小模型审稿（fail-open，挂掉=原文放行）。
    # 配额/免打扰/已拒/眼色闸全部在 should_speak 之前已过；审掉 → mark_rejected 且不占配额。
    # force（用户显式触发）与破窗紧急场景跳过审稿——用户点名要发的/紧急事必须到。
    if not force and not is_alert_scene(scene):
        try:
            from pyext import critic
            st = _day_reset(now)
            spoken_scenes = [s.get("scene") for s in (st.get("spoken") or [])]
            rapport_stage = ""
            try:
                from pyext import rapport
                rapport_stage = rapport.stage_of(rapport.get_affection(now))
            except Exception:
                pass
            verdict = critic.review(scene, text, situation_line=ctx_line,
                                    spoken_today=spoken_scenes, rapport_stage=rapport_stage)
            if not verdict.get("speak"):
                mark_rejected(scene, now)
                print("[proactive] %s 被 critic 审掉（今日不再提）" % scene)
                return {"ok": False, "reason": "critic 审掉"}
            if (verdict.get("text") or "").strip():
                text = verdict["text"].strip()
        except Exception as e:
            print("[proactive] critic 审稿异常（忽略，原文放行）: %s" % e)
    # 记账（silent 不占配额已在 should_speak 处理；这里统一 mark）
    # ⚠️ 先记账后发货的风险：chat.post 失败也会记「已说过」——由 main() 的返回值检查兜底
    if not force:
        mark_spoken(scene, now)
        if scene == "night":
            mark_night_said(now)
    # 瞬时信号用完即清，避免重复提
    try:
        if scene in ("got_package", "got_sms", "got_call"):
            sit.clear(scene if scene != "got_package" else "got_package")
    except Exception:
        pass
    # 破窗：真紧急场景升格为悬浮通知（不只聊天消息）
    if is_alert_scene(scene):
        try:
            title = (payload or {}).get("alert_title") or "提醒"
            alert(title, text, now=now)
        except Exception:
            pass
    return {"ok": True, "text": text, "silent": decision["silent"], "scene": scene}


# ─── main：internal:proactive 通道（Kotlin 调度/事件链调起）──
# extras 契约：{"scene": "morning|evening|night|report|remind|got_package|...",
#               "what": "...", "code": "...", "style": "warm|brief|playful",
#               "force": "1"}
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    scene = (extras.get("scene") or "").strip() or "report"
    style = (extras.get("style") or "warm").strip()
    force = (extras.get("force") or "").strip() in ("1", "true", "yes")
    payload = {
        "what": extras.get("what") or "",
        "code": extras.get("code") or "",
        "tasks": extras.get("tasks"),
        "yesterday": extras.get("yesterday"),
        "screen_long": (extras.get("screen_long") or "") in ("1", "true"),
        "alert_title": extras.get("alert_title") or "",
        "stance": extras.get("stance") or "",
    }
    # 破窗场景：battery_alert / meeting_soon 直接走 alert（chat_post 附带）
    if is_alert_scene(scene):
        # 情境眼色
        situation = {}
        try:
            from pyext import situation as sit
            situation = sit.snapshot()
        except Exception:
            pass
        r = compose(scene, payload=payload, situation=situation, style=style, force=force)
        # compose 内已走 alert()；这里无论 ok 与否都记一行
        if r.get("ok"):
            print("[proactive] %s 破窗开口：%s" % (scene, r.get("text", "")[:60]))
        else:
            print("[proactive] %s 破窗被眼色闸拒：%s" % (scene, r.get("reason")))
        return
    # 读情境（眼色用）
    situation = {}
    try:
        from pyext import situation as sit
        situation = sit.snapshot()
        # 深夜窗口下 screen_on 时补 late_night
        if is_night_window() and situation.get("screen_on"):
            sit.ensure_late_night()
            situation = sit.snapshot()
    except Exception:
        situation = {}
    r = compose(scene, payload=payload, situation=situation, style=style, force=force)
    if r.get("ok"):
        try:
            from pyassist import _bridge
            bridge = _bridge.get_bridge()
            src = "主动·%s" % scene
            silent = bool(r.get("silent"))
            result = bridge.chat.post(r["text"], src, silent)
            # 检查返回值（ChatApi.post 失败返回 {"ok":false}，不抛异常）
            import json as _json
            try:
                res = _json.loads(result) if isinstance(result, str) else {}
            except Exception:
                res = {}
            if res.get("ok"):
                print("[proactive] %s 开口成功（silent=%s）：%s" % (scene, silent, r["text"][:60]))
            else:
                print("[proactive] %s chat_post 返回失败：%s | 文本=%s" % (scene, res, r["text"][:40]))
        except Exception as e:
            import traceback
            print("[proactive] %s chat_post 异常：%s\n%s" % (scene, e, traceback.format_exc()))
    else:
        print("[proactive] %s 不开口：%s" % (scene, r.get("reason")))
