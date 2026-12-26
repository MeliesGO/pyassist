# pyext/persona_voice.py —— 人格语气渲染（主动智能 P0）：把「说什么」渲染成「像朋友说的话」。
# 调用方向：proactive.py 生成场景内容 → render() 包成人格语气 → chat_post 上屏。
# 依赖：perception.user_name() 取称呼；拿不到就用默认「温暖管家」语气。
#
# 设计原则（方案§二）：温度来自「记得你的事」，不是硬编昵称/过度寒暄。
# 三档风格：warm（温暖，默认）/ brief（简洁）/ playful（俏皮），随人格卡/设置走。
# 口吻纪律（2026-10 人性化）：少汇报腔、少括号注释、尾句随场景——早上不劝休息、
# 提醒不套「注意安全」、进度说人话不说「今日推进：x/y」。同一天内措辞随日轮换，避免天天一个模子。
import re
import time

# 三档语气修饰（前缀/后缀/连接词）。场景模板给「事实」，这里给「温度」。
_STYLES = {
    "warm": {
        "greet": "早安～",
        "evening": "晚上好～",
        "night": "不早了",
        "care": "注意休息呀",
        "soft": "嗯嗯",
        "done": "搞定啦",
        "ask": "要我帮你",
        "tail": "呀",
        "mood_ok": "今天心情不错呀",
    },
    "brief": {
        "greet": "早。",
        "evening": "晚上好。",
        "night": "很晚了",
        "care": "早点休息",
        "soft": "嗯",
        "done": "好了",
        "ask": "需要我",
        "tail": "",
        "mood_ok": "",
    },
    "playful": {
        "greet": "早安～今天也是元气满满的一天！",
        "evening": "晚上好呀～",
        "night": "喂喂，都几点啦",
        "care": "快去睡！",
        "soft": "嘿嘿",
        "done": "搞定！",
        "ask": "要不我",
        "tail": "嘛",
        "mood_ok": "今天状态不错嘛",
    },
}

# 姿态（主动形态研究 §二维度2）：按身份切换整句语气骨架，不只是语气词。
# scene → 默认姿态；render(stance=...) 可显式覆盖。
_STANCES = {
    "butler": {  # 管家：服务、汇报、不越界
        "open": "嗯嗯",
        "close": "有啥想调的随时说",
        "formality": 1,
    },
    "friend": {  # 朋友：亲近、记挂、不客套
        "open": "",
        "close": "",
        "formality": 0,
    },
    "guardian": {  # 卫士：把事说清，不装腔
        "open": "",
        "close": "",
        "formality": 1,
    },
    "assistant": {  # 助手：任务、清单、高效
        "open": "",
        "close": "需要我帮你落实哪件？",
        "formality": 1,
    },
    "student": {  # 观察员：发现、请教、不武断
        "open": "我发现",
        "close": "你觉得呢？",
        "formality": 0,
    },
}

# 场景 → 默认姿态映射
_SCENE_STANCE = {
    "morning": "friend",
    "evening": "butler",
    "night": "friend",
    "report": "butler",
    "remind": "guardian",
    "revisit": "friend",
    "got_package": "assistant",
    "discover": "student",
    "chat": "friend",
}

# 同场景日轮换措辞（按天取模，一天内稳定、隔天不重样）——去掉「天天一个模板」的机械感。
_MORNING_TAILS = {
    "warm": ("今天也顺顺利利", "有事随时喊我", "出门顺利"),
    "playful": ("今天也要顺顺利利！", "冲鸭！", "好心情带走！"),
}
_MEMORY_LEADS = ("对了，", "顺带想起，", "还记得")
_EVENING_GREETINGS = {
    "warm": ("晚上好～", "忙了一天啦～", "晚上好呀～"),
    "playful": ("晚上好呀～", "忙完啦？", "嗨，晚上好～"),
}


def _style(name):
    return _STYLES.get(name or "warm", _STYLES["warm"])


def _stance_for(scene, stance=None):
    """姿态解析：显式 stance 优先，否则按场景默认，兜底 friend。"""
    if stance and stance in _STANCES:
        return _STANCES[stance]
    return _STANCES.get(_SCENE_STANCE.get(scene or "chat", "friend"), _STANCES["friend"])


def _nickname():
    """用户称呼（perception 配置；未设为空）。"""
    try:
        from pyext import perception
        return perception.user_name() or ""
    except Exception:
        return ""


def _day_seed(now=None):
    return int((now if now is not None else time.time()) // 86400)


def _pick(options, now=None):
    """按天轮换取一条措辞（当天稳定）。"""
    if not options:
        return ""
    return options[_day_seed(now) % len(options)]


def _usable_bit(b):
    """记忆点缀是否可进口语：过滤空串/过短/纯关系徽标（「（好感 0 · 陌生）」）。"""
    b = (b or "").strip()
    if len(b) <= 4:
        return False
    if re.fullmatch(r"[（(].{0,20}[)）]", b):
        return False
    return True


def _greet_with_name(greet, name, style):
    """开场带上称呼：「早安～」→「早安，小明～」。brief 保持短。"""
    if not name:
        return greet
    if style == "brief":
        return "早，" + name + "。" if greet.startswith("早") else greet
    core = greet.rstrip("～~！!。. ")
    # playful 早安句本身较长，只在句首插称呼
    if "，" in core and core.index("，") < 8:
        return core[:core.index("，") + 1] + name + core[core.index("，"):]
    return core + "，" + name + "～"


def render(body, scene="chat", style="warm", context_line="", memory_bits=None, stance=None, now=None):
    """把场景正文包成人格化主动消息。

    body：场景模板生成的事实内容（如「今天惦记着几件事：…」）
    scene：场景标签（morning/evening/night/report/remind/revisit/…）
    stance：姿态（butler/friend/guardian/assistant/student），空=按场景默认
    context_line：situation.context_line()（「在家；充电中」），可空
    memory_bits：记得的要点（目标/昨日事），list[str]，可空
    返回：可直接上屏的最终文本（≤300 字）。
    """
    st = _style(style)
    stn = _stance_for(scene, stance)
    name = _nickname()
    parts = []

    # 姿态开场（管家/卫士/观察员有专属起手）——有问候语的场景不再叠起手，免得「嗯嗯 晚上好」
    if stn.get("open") and scene not in ("morning", "evening", "night"):
        parts.append(stn["open"])

    # 开场：按场景给一句有温度的起手（带称呼、隔天不重样）
    if scene == "morning":
        parts.append(_greet_with_name(st["greet"], name, style))
    elif scene == "evening":
        base = _pick(_EVENING_GREETINGS.get(style) or (st["evening"],), now=now) or st["evening"]
        parts.append(_greet_with_name(base, name, style))
    elif scene == "night":
        parts.append(st["night"])
    elif scene == "report":
        parts.append(st["soft"])
    elif scene in ("revisit", "remind"):
        pass  # 直接说事，不套腔
    else:
        pass  # 一般对话不硬编起手

    # 记忆点缀（记得你的事）——最多 1 条，自然带出，不堆砌
    # 交情（rapport）：优先共同经历 > 情绪线索；关系徽标（好感 x · 陌生）不进口语
    if memory_bits:
        bits = [b for b in memory_bits if _usable_bit(b)][:1]
        for b in bits:
            b = b.strip().rstrip("。.！!呀嘛呢")
            if scene in ("morning", "evening", "report", "revisit"):
                parts.append(_pick(_MEMORY_LEADS, now=now) + b + "。")
    else:
        # 无显式 memory_bits 时自动从 rapport 取共同经历点缀
        try:
            from pyext import rapport
            bits = [b for b in rapport.rapport_bits(n=2) if _usable_bit(b)][:1]
            for b in bits:
                b = b.strip().rstrip("。.！!呀嘛呢")
                if b and scene in ("morning", "evening", "report", "revisit"):
                    parts.append(_pick(_MEMORY_LEADS, now=now) + b + "。")
        except Exception:
            pass

    # 情境点缀（它知道你现在状态）——说人话，不用「（你现在…）」机器注释
    # 交情：关系深时才提情绪（朋友才说「辛苦了」，陌生人不说）
    if context_line and scene in ("morning", "evening", "report", "night", "revisit"):
        cl = context_line.strip().rstrip("；;")
        if cl:
            parts.append("这会儿" + cl.replace("；", "，") + "。")
    # 关系深 + 情绪线索（朋友口吻）
    try:
        from pyext import rapport
        if rapport.depth_level() >= 2:
            mh = rapport.current_mood_hint()
            if mh and scene in ("morning", "evening", "revisit"):
                parts.append(mh + "。")
    except Exception:
        pass

    # 主体
    body = (body or "").strip()
    if body:
        parts.append(body)

    # 收尾：场景尾 + 姿态尾（早上不劝休息、提醒不套安全腔；尾句不与正文撞车）
    if scene == "morning":
        if style != "brief":
            tails = _MORNING_TAILS.get(style) or _MORNING_TAILS["warm"]
            tail = _pick(tails, now=now)
            # 正文已带「喊我/叫我」就不再补同义尾，避免连说两遍
            if tail and not re.search(r"喊我|叫我|找我", body or ""):
                parts.append(tail)
    elif scene == "night":
        care = st["care"]
        # care 已带语气词（「注意休息呀」）就不再叠 tail，防「呀呀」
        if st.get("tail") and not care.endswith(st["tail"]):
            care += st["tail"]
        parts.append(care)
    if stn.get("close") and scene not in ("morning", "night"):
        parts.append(stn["close"])

    text = " ".join(p for p in parts if p)
    text = re.sub(r"\s+", " ", text).strip()
    # 去掉重复标点
    text = re.sub(r"([。！？!?])\1+", r"\1", text)
    return text[:300]


def morning_body(tasks=None, yesterday=None, pending=None):
    """早安场景的事实正文（不带语气，render() 会包装）。说人话，不报清单。"""
    parts = []
    tasks = [str(t) for t in (tasks or []) if t]
    if tasks:
        listed = "、".join(t[:16] for t in tasks[:3])
        parts.append("今天惦记着几件事——%s，别忙忘了。" % listed)
    if yesterday:
        parts.append("昨天那件「%s」还挂着，我替你记着呢。" % str(yesterday)[:20])
    if pending:
        items = "、".join(str(p)[:16] for p in pending[:2])
        parts.append("另外 %s 还没跟完，不急的话顺手看看。" % items)
    if not parts:
        parts.append("今天没有特别要紧的事，想干嘛干嘛，有事喊我就行。")
    return "".join(parts)


def night_body(screen_long=False):
    """晚安/提醒休息正文。"""
    if screen_long:
        return "今天也辛苦了，屏幕看了挺久，早点歇着吧。"
    return "今天也辛苦了，早点休息。"


def report_body(what):
    """汇报正文（修好脚本/做成事）。"""
    what = (what or "").strip()
    return what if what else "今天顺手做了些整理。"


def remind_body(what):
    """提醒正文：把事说清即可，不套「提醒你」腔、不硬加安全尾。"""
    what = (what or "").strip()
    if not what:
        return "有点事想跟你说一声。"
    if not what.endswith(("吗？", "吧。", "。", "！", "？", "~", "～", "嘛", "呀")):
        what += "。"
    return what
