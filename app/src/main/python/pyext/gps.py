# pyext/gps.py —— GPS/定位增强（扩展库新增）：新鲜定位 / 轨迹采样 / 距离测速 / 半径判定。
# 依赖 Kotlin DeviceApi（bridge.device.locationFreshJson / locationJson，调用方向：Python → Kotlin）；
# 权限 ACCESS_FINE_LOCATION（Manifest 已声明）。无权限/超时/室内无点 → None，不抛异常。
#
# 注意：location()/track() 会阻塞等待定位（最多 timeout 秒，占用一个执行线程），
# 脚本总时长上限 5 分钟——track 的 seconds 请预留余量。
#
# 典型用法：
#   from pyext import gps
#   loc = gps.location(timeout=20, min_accuracy=30)   # 新鲜定位（精度 ≤30 米才要）
#   if loc: notify(title="位置", text=f"{loc['lat']:.5f},{loc['lng']:.5f} ±{loc.get('accuracy',0):.0f}m")
#   pts = gps.track(every=10, seconds=60)             # 轨迹采样（60 秒内每 10 秒一个点）
#   m = gps.total_distance(pts)                        # 轨迹总长（米）
#   gps.within_radius(loc, 39.9042, 116.4074, 500)     # 是否在公司 500 米内
import json
import math
import time

from pyassist import _bridge

EARTH_R = 6371000.0  # 平均地球半径（米）


def _dev():
    return _bridge.get_bridge().device


def _parse(raw):
    if not raw:
        return None
    try:
        return json.loads(raw)
    except ValueError:
        return None


def last():
    """最近一次「已知」定位（缓存，秒回但可能过时/None）：{"lat","lng","provider"}。"""
    return _parse(_dev().locationJson())


def location(timeout=20, min_accuracy=0.0):
    """等待一次「新鲜」定位：{"lat","lng","accuracy","speed","bearing","time","provider"}。

    timeout 秒内反复索取（系统一次定位回调即返回，循环用于精度过滤重试）；
    min_accuracy（米）>0 时只接受精度不低于它的点；
    超时/无权限/始终不达标 → 回退 last()（可能 None）。
    """
    deadline = time.time() + max(1, timeout)
    while True:
        remain_ms = int(max(1000, (deadline - time.time()) * 1000))
        loc = _parse(_dev().locationFreshJson(remain_ms))
        if loc and (min_accuracy <= 0 or (loc.get("accuracy") or 1e9) <= min_accuracy):
            return loc
        if time.time() >= deadline:
            return last()


def distance(lat1, lng1, lat2, lng2):
    """两点球面距离（haversine，米）。"""
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lng2 - lng1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * EARTH_R * math.asin(math.sqrt(a))


def total_distance(points):
    """轨迹总长（米）：points = [{"lat":..,"lng":..}, ...]，少于 2 点返回 0。"""
    total = 0.0
    for a, b in zip(points, points[1:]):
        total += distance(a["lat"], a["lng"], b["lat"], b["lng"])
    return total


def speed(loc_a, loc_b):
    """两定位点间平均速度（米/秒；按各自 time 戳，缺 time 用固定 1s 兜底）。"""
    d = distance(loc_a["lat"], loc_a["lng"], loc_b["lat"], loc_b["lng"])
    dt = ((loc_b.get("time") or 0) - (loc_a.get("time") or 0)) / 1000.0
    return d / dt if dt > 0 else 0.0


def within_radius(loc, lat, lng, meters):
    """loc（定位 dict）是否在 (lat, lng) 半径 meters 米内；loc 为 None 返回 False。"""
    if not loc:
        return False
    return distance(loc["lat"], loc["lng"], lat, lng) <= meters


def track(every=5, seconds=60, min_accuracy=0.0):
    """轨迹采样：seconds 秒内每 every 秒取一次新鲜定位，返回点列表（含首个立即点）。

    单点失败（None）跳过；总时长计入脚本 5 分钟上限，请预留余量。
    """
    deadline = time.time() + max(every, seconds)
    pts = []
    while time.time() < deadline:
        loc = location(timeout=max(1, min(every, deadline - time.time())), min_accuracy=min_accuracy)
        if loc:
            pts.append(loc)
        if time.time() + every > deadline:
            break
        time.sleep(every)
    return pts
