# pyext/situation.py —— 情境状态机（感官篇 S0）：系统事件 → 体的「我现在什么状态」。
# 调用方向：Kotlin 事件链（EventTriggerDispatcher/通知/电量等）经 internal:situation 通道
#   → runner.run_internal → on_event() 更新状态；主动智能/agent 经 snapshot()/context_line() 读。
# 状态落 $HOME/situation_state.json（原子写，同 playbook/memdistill 落盘惯例）。
#
# 设计：事件→情境标签（at_home/commuting/charging/screen_on/late_night/got_package…），
# 每个标签带 since 时间戳与最近信号；snapshot() 供 proactive.py 眼色闸判断，
# context_line() 供 persona_voice.py 注入「你现在…」的语气。
import json
import os
import time

_STATE_FILE = "situation_state.json"

# ─── 情境标签定义（感官篇）────────────────────────────────
# label → (描述, 持续型 True / 瞬时型 False)
# 瞬时型（got_package）只留最近一次，供主动开口引用；持续型（at_home）到反事件才清。
LABELS = {
    "at_home": ("在家", True),
    "away": ("外出", True),
    "commuting": ("在路上", True),
    "charging": ("充电中", True),
    "battery_low": ("电量告急", True),
    "screen_on": ("屏幕亮着", True),
    "screen_off": ("屏幕熄了", True),
    "late_night": ("深夜还醒着", True),
    "headset_in": ("插着耳机", True),
    "wifi_on": ("连着 WiFi", True),
    "silent_mode": ("静音中", True),
    "dnd_on": ("勿扰中", True),
    "working": ("工作日", True),
    "resting": ("休息日", True),
    # ── 瞬时信号（最近一次，供开口引用）──
    "got_package": ("收到快递/取件码", False),
    "got_sms": ("收到短信", False),
    "got_call": ("来电", False),
    "screen_stared": ("连续盯屏", False),
}

# 事件 → 情境变更（增/删标签）。事件名与 EventConfig wire 对齐。
# value 供 battery_level 等带参事件用。
_EVENT_MAP = {
    "geofence_home": {"add": ["at_home"], "drop": ["away", "commuting"]},
    "geofence_away": {"add": ["away"], "drop": ["at_home"]},
    "geofence_work": {"add": ["working"], "drop": ["at_home", "resting"]},
    "power_connected": {"add": ["charging"], "drop": ["battery_low"]},
    "power_disconnected": {"drop": ["charging"]},
    "screen_on": {"add": ["screen_on"], "drop": ["screen_off"]},
    "screen_off": {"add": ["screen_off"], "drop": ["screen_on", "late_night"]},
    "headset_plug": {"add": ["headset_in"]},
    "headset_unplug": {"drop": ["headset_in"]},
    "wifi_connected": {"add": ["wifi_on"]},
    "wifi_disconnected": {"drop": ["wifi_on"]},
    "ringer_silent": {"add": ["silent_mode"]},
    "ringer_normal": {"drop": ["silent_mode"]},
    "dnd_on": {"add": ["dnd_on"]},
    "dnd_off": {"drop": ["dnd_on"]},
    # 瞬时信号
    "notify_package": {"add": ["got_package"]},
    "notify_routine": {"add": ["got_package"]},   # 通用重要通知（快递/银行/日程）
    "sms_received": {"add": ["got_sms"]},
    "call_incoming": {"add": ["got_call"]},
}


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def load():
    """读状态（缺失/损坏→空表）。结构：{label: {"since": ts, "signal": str|None}}"""
    try:
        with open(_state_path(), "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def save(data):
    """原子写（tmp+replace），防强杀半截。"""
    p = _state_path()
    tmp = p + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, p)
    except Exception as e:
        print("[situation] 状态写入失败（忽略）: %s" % e)


def on_event(event, value=None, now=None):
    """一个系统事件进来 → 更新情境标签。返回变更摘要 {added:[], dropped:[]}。

    value：带参事件（battery_level=15）用；battery_level<20 加 battery_low，≥25 清。
    late_night 由 proactive.py 在 23:30 后 screen_on 时调 ensure_late_night()，不在此自动判。
    """
    now = now if now is not None else time.time()
    data = load()
    added, dropped = [], []

    # 带参：电量阈值
    if event == "battery_level":
        try:
            lvl = int(value) if value is not None else None
        except Exception:
            lvl = None
        if lvl is not None:
            if lvl < 20 and "battery_low" not in data:
                data["battery_low"] = {"since": now, "signal": "电量 %d%%" % lvl}
                added.append("battery_low")
            elif lvl >= 25 and "battery_low" in data:
                del data["battery_low"]
                dropped.append("battery_low")
        save(data)
        return {"added": added, "dropped": dropped}

    rule = _EVENT_MAP.get(event)
    if not rule:
        # 未知事件不改状态，但留时间戳（供 debug）
        return {"added": [], "dropped": []}

    for lab in rule.get("add", []):
        if lab not in data:
            added.append(lab)
        data[lab] = {"since": now, "signal": value if isinstance(value, str) else None}
    for lab in rule.get("drop", []):
        if lab in data:
            del data[lab]
            dropped.append(lab)

    save(data)
    return {"added": added, "dropped": dropped}


def ensure_late_night(now=None):
    """深夜还亮屏（23:30 后 screen_on）→ 加 late_night。由 proactive.py 调。"""
    now = now if now is not None else time.time()
    lt = time.localtime(now)
    # 23:30-05:00 视为深夜
    mins = lt.tm_hour * 60 + lt.tm_min
    if mins >= 23 * 60 + 30 or mins < 5 * 60:
        data = load()
        if "late_night" not in data:
            data["late_night"] = {"since": now, "signal": None}
            save(data)
            return True
    return False


def clear(label):
    """清一个标签（主动开口后清瞬时信号，避免重复提）。"""
    data = load()
    if label in data:
        del data[label]
        save(data)
        return True
    return False


def snapshot(now=None):
    """当前情境快照（供眼色闸）：{label: {"since", "signal", "dur": 距今秒}}"""
    now = now if now is not None else time.time()
    data = load()
    out = {}
    for lab, meta in data.items():
        if isinstance(meta, dict):
            since = float(meta.get("since") or 0)
            out[lab] = {
                "since": since,
                "signal": meta.get("signal"),
                "dur": max(0, int(now - since)) if since else 0,
            }
    return out


def active_labels():
    """当前生效的标签集合。"""
    return set(load().keys())


def has(label):
    return label in load()


def context_line(now=None):
    """给 persona_voice 用的「你现在…」一句话（无情境→空串）。

    只挑持续型 + 少量瞬时信号，按重要性取 ≤3 项，语气自然。
    """
    snap = snapshot(now)
    if not snap:
        return ""
    parts = []
    # 优先级：在家/外出 > 充电/电量 > 深夜/耳机 > 瞬时信号
    prio = ["at_home", "away", "commuting", "charging", "battery_low",
            "late_night", "headset_in", "silent_mode", "dnd_on",
            "got_package", "got_sms", "screen_on"]
    desc = {k: v[0] for k, v in LABELS.items()}
    for lab in prio:
        if lab in snap:
            sig = snap[lab].get("signal")
            if sig and lab in ("got_package", "got_sms", "got_call"):
                parts.append("%s（%s）" % (desc.get(lab, lab), sig))
            else:
                parts.append(desc.get(lab, lab))
        if len(parts) >= 3:
            break
    return "；".join(parts)


# ─── main：internal:situation 通道（Kotlin 事件链调起）────────
# extras 契约：{"event": "...", "value": "..."}（value 可选）
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    ev = (extras.get("event") or "").strip()
    val = extras.get("value")
    if not ev:
        print("[situation] 无 event，忽略")
        return
    r = on_event(ev, val)
    print("[situation] %s → +%s -%s" % (ev, r["added"] or "-", r["dropped"] or "-"))
