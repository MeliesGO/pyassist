# pyext/perception.py —— 感知配置（docs/感知配置设计.md）：你是谁/在哪/怎么叫你。
# 调用方向：situation.py / proactive.py / persona_voice.py 读配置；体设置页写配置。
# 存储：$HOME/perception.json（地址/称呼/偏好；Kotlin 侧经 prefs body_settings 同步）。
#
# 设计：「体」的眼睛是好的（30+ 事件），但没告诉它「你是谁、在哪」。
# 本模块是感知配置中心——你告诉它 → 它才能真正感知你。
import json
import os
import time

_STATE_FILE = "perception.json"

# 默认配置
DEFAULTS = {
    "user_name": "",              # 你的称呼（如「小明」）
    "assistant_name": "伊迪丝",    # 它的称呼
    "style": "warm",              # 语气偏好 warm/brief/playful
    "locations": {                # 常去地点
        "home": {"name": "家", "lat": 0, "lng": 0, "radius": 200},
        "work": {"name": "公司", "lat": 0, "lng": 0, "radius": 200},
    },
    "commute_days": [],           # 通勤日（0=周一..6=周日）
    "status_show": ["situation", "goal", "memory"],  # 状态卡片显示项
    "status_refresh_sec": 60,     # 状态刷新间隔
    "show_on_lockscreen": True,   # 锁屏是否显示状态
}


def _state_path():
    return os.path.join(os.environ.get("HOME") or ".", _STATE_FILE)


def load():
    """读感知配置（缺失字段用 DEFAULTS 补全）。"""
    try:
        with open(_state_path(), "r", encoding="utf-8") as f:
            d = json.load(f)
    except Exception:
        d = {}
    result = dict(DEFAULTS)
    for k, v in (d or {}).items():
        if k == "locations":
            merged = dict(DEFAULTS["locations"])
            merged.update(v or {})
            result["locations"] = merged
        else:
            result[k] = v
    return result


def save(data):
    p = _state_path()
    tmp = p + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, p)
    except Exception as e:
        print("[perception] 配置写入失败（忽略）: %s" % e)


def get(key, default=None):
    d = load()
    return d.get(key, default)


def set_value(key, value):
    d = load()
    d[key] = value
    save(d)
    return {"ok": True}


# ─── 身份（你是谁）────────────────────────────────────

def user_name():
    """你的称呼（主动消息用）。"""
    return (load().get("user_name") or "").strip()


def assistant_name():
    """它的称呼。"""
    return (load().get("assistant_name") or "伊迪丝").strip()


def style():
    """语气偏好。"""
    return (load().get("style") or "warm").strip()


# ─── 地点（你在哪）⭐ ─────────────────────────────────

def locations():
    """所有配置的地点。返回 {key: {name, lat, lng, radius}}"""
    return load().get("locations") or dict(DEFAULTS["locations"])


def location(key):
    """单个地点（home/work/custom_x）。"""
    return locations().get(key)


def set_location(key, name, lat, lng, radius=200):
    """设置地点（家/公司/常去）。"""
    d = load()
    locs = d.get("locations") or {}
    locs[key] = {"name": name, "lat": float(lat), "lng": float(lng), "radius": int(radius)}
    d["locations"] = locs
    save(d)
    return {"ok": True, "location": locs[key]}


def has_home():
    """是否配置了家（lat/lng 非零）。"""
    home = location("home")
    return bool(home and home.get("lat") and home.get("lng"))


def has_work():
    """是否配置了公司。"""
    work = location("work")
    return bool(work and work.get("lat") and work.get("lng"))


def location_line():
    """地点摘要（状态卡片用）。如「家✓ 公司✓」"""
    parts = []
    if has_home():
        parts.append("家✓")
    else:
        parts.append("家✗")
    if has_work():
        parts.append("公司✓")
    else:
        parts.append("公司✗")
    return " ".join(parts)


# ─── 感知源配置 ─────────────────────────────────────

def perception_status():
    """感知源状态摘要（状态卡片/设置页用）。"""
    return {
        "geofence": has_home() or has_work(),
        "location_configured": has_home(),
        "calendar": True,  # 日历已接
        "battery": True,   # 电量事件已接
        "screen": True,    # 屏幕事件已接
    }


# ─── 状态展示配置 ─────────────────────────────────────

def status_show():
    """状态卡片显示项列表。"""
    return load().get("status_show") or DEFAULTS["status_show"]


def show_on_lockscreen():
    return bool(load().get("show_on_lockscreen", True))


# ─── 给状态卡片用的综合摘要 ─────────────────────────

def body_status_summary(now=None):
    """体状态综合摘要（状态卡片数据源）。返回 dict。

    {"situation", "battery", "charging", "goal", "memory", "location"}
    """
    now = now if now is not None else time.time()
    # 情境
    try:
        from pyext import situation
        snap = situation.snapshot(now)
        ctx = situation.context_line(now)
    except Exception:
        snap = {}
        ctx = ""
    # 电量/充电（从 situation 或直接查）
    battery = ""
    charging = "charging" in snap
    if "battery_low" in snap:
        battery = "低电量"
    # 目标
    try:
        from pyext import goals
        gs = goals.load()
        active = [g for g in gs if g.get("status") == "active"]
        if active:
            g = active[0]
            plan = g.get("plan") or []
            done = sum(1 for s in plan if s.get("status") == "done")
            goal = "%s %d/%d" % (g.get("title", "")[:10], done, len(plan))
        else:
            goal = ""
    except Exception:
        goal = ""
    # 记忆数
    try:
        from pyext import memdb
        s = memdb.db().recall("test", top_k=1, min_score=0.0)
        memory = "记忆"
    except Exception:
        memory = ""
    return {
        "situation": ctx,
        "battery": battery,
        "charging": charging,
        "goal": goal,
        "memory": memory,
        "location": location_line(),
    }


# ─── main：internal:perception 通道 ─────────────────────
# extras 契约：
#   {"action": "summary"}         → 打印感知配置摘要
#   {"action": "set_name", "value": "小明"}
#   {"action": "set_location", "key": "home", "name": "家", "lat": "0", "lng": "0", "radius": "200"}
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "summary").strip()

    if action == "set_name":
        set_value("user_name", extras.get("value") or "")
        print("[perception] 称呼已设为：%s" % user_name())
    elif action == "set_location":
        r = set_location(
            (extras.get("key") or "home").strip(),
            extras.get("name") or "",
            extras.get("lat") or 0,
            extras.get("lng") or 0,
            int(extras.get("radius") or 200)
        )
        print("[perception] 地点已设：%s" % r)
    elif action == "summary":
        d = load()
        print("[perception] 称呼=%s | 语气=%s | %s | 感知源=%s" % (
            user_name() or "（未设）", style(), location_line(),
            perception_status()))
    else:
        print("[perception] 未知 action=%s" % action)
