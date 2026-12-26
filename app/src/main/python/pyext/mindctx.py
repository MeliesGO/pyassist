# pyext/mindctx.py —— 心智上下文组装层（S1 环境 / S2b 画像 / S5 关系）：任务启动时给 agent 的三块注入。
# 调用方向：agent.py run() → mindctx.build(task) 统一产出三块；各源（situation/rapport/profile）
#   均为本进程 Python 直读小 JSON/文本（微秒级，每任务一次，无缓存需求），无 Kotlin 方向调用。
# 设计：三块独立容错——单块失败只跳过该块（print 日志），不阻塞任务执行（总原则：best-effort）。
import time

_ENV_BUDGET = 150   # 环境块字符预算（时段+情境标签+瞬时信号）


def time_block(now=None):
    """时段（凌晨/上午/中午/下午/晚上/深夜）+ 星期 + 工作日/休息日。
    深夜窗口 23:30–05:00 与 situation.py 的 late_night 对齐。"""
    now = now if now is not None else time.time()
    lt = time.localtime(now)
    mins = lt.tm_hour * 60 + lt.tm_min
    if mins >= 23 * 60 + 30 or mins < 5 * 60:
        seg = "深夜"
    elif mins < 6 * 60:
        seg = "凌晨"
    elif mins < 11 * 60:
        seg = "上午"
    elif mins < 13 * 60:
        seg = "中午"
    elif mins < 18 * 60:
        seg = "下午"
    else:
        seg = "晚上"
    week = "周%s" % "一二三四五六日"[lt.tm_wday]
    daytype = "工作日" if lt.tm_wday < 5 else "休息日"
    return "%s；%s；%s" % (week, seg, daytype)


def situation_block(now=None):
    """环境感知块（S1）：「环境感知（此刻）：周三；晚上；在家；近况：14:02 取件码 735021｜菜鸟驿站」。
    持续型标签按 situation.py 同款优先级取 ≤3 项；瞬时信号带时间与 signal 原文。
    持续心智（M3）：mind_now 新鲜（≤2h）→ 注入「近况」；睡眠巩固（Dream）→ 注入「记忆提示」
    ——两者皆可独立成立；全空 → 空串。"""
    now = now if now is not None else time.time()
    # 持续心智注入行先行计算（不依赖 situation 快照是否为空）
    mind_line = ""
    try:
        from pyext import mind
        mind_line = mind.now_line(now=now)
    except Exception as _e:
        print("[mindctx] 持续心智注入失败（忽略）: %s" % _e)
    dream_line = ""
    try:
        from pyext import dream
        dream_line = dream.cue_line(now=now)
    except Exception as _e:
        print("[mindctx] 梦境提示注入失败（忽略）: %s" % _e)
    try:
        from pyext import situation
        snap = situation.snapshot(now)
    except Exception as e:
        print("[mindctx] 情境快照读取失败（忽略）: %s" % e)
        snap = {}
    if not snap and not mind_line and not dream_line:
        return ""
    desc = {k: v[0] for k, v in situation.LABELS.items()}
    # 优先级与 situation.context_line 同款：在家/外出 > 充电/电量 > 深夜/耳机 > 瞬时信号
    prio = ["at_home", "away", "commuting", "charging", "battery_low",
            "late_night", "headset_in", "silent_mode", "dnd_on",
            "got_package", "got_sms", "got_call", "screen_on"]
    parts = [time_block(now)]
    if mind_line:
        parts.append(mind_line)
    if dream_line:
        parts.append(dream_line)
    n_label = 0
    for lab in prio:
        if lab not in snap or lab in ("got_package", "got_sms"):
            continue
        parts.append(desc.get(lab, lab))
        n_label += 1
        if n_label >= 3:
            break
    # 瞬时信号（最近一次）：带发生时间与 signal 原文
    for lab in ("got_package", "got_sms"):
        if lab not in snap:
            continue
        sig = snap[lab].get("signal")
        since = snap[lab].get("since") or 0
        tm = time.strftime("%H:%M", time.localtime(since)) if since else ""
        base = desc.get(lab, lab)
        if sig:
            parts.append("%s %s（%s）" % (tm, base, sig) if tm else "%s（%s）" % (base, sig))
        else:
            parts.append("%s %s" % (tm, base) if tm else base)
    return ("环境感知（此刻）：" + "；".join(parts))[:_ENV_BUDGET]


def relationship_block(now=None):
    """关系块（S5）：rapport 关系状态一行；陌生阶段 rapport 层返回空串（不注入）。"""
    try:
        from pyext import rapport
        return rapport.relationship_summary(now)
    except Exception as e:
        print("[mindctx] 关系块组装失败（忽略）: %s" % e)
        return ""


def build(task="", now=None):
    """汇总三块 → {"env": str, "relation": str, "profile": str}（空串=该块不注入）。
    task 目前不参与拼装（预留任务相关裁剪）；每块独立容错。"""
    now = now if now is not None else time.time()
    out = {"env": "", "relation": "", "profile": ""}
    try:
        out["env"] = situation_block(now)
    except Exception as e:
        print("[mindctx] 环境块组装失败（忽略）: %s" % e)
    try:
        out["relation"] = relationship_block(now)
    except Exception as e:
        print("[mindctx] 关系块组装失败（忽略）: %s" % e)
    try:
        from pyext import profile as _profile
        out["profile"] = _profile.read()
    except Exception as e:
        print("[mindctx] 画像块读取失败（忽略）: %s" % e)
    return out
