# pyext/calendar.py —— 日历操作：读取/创建/删除日历事件
# 依赖 Kotlin 侧 bridge.device 或直接用 Android ContentProvider
# ⚠️ 需要 READ_CALENDAR / WRITE_CALENDAR 权限（设置页可申请）
import json
from pyassist import _bridge


def _query(content_uri, projection, selection=None, selection_args=None, sort_order=None):
    """查询 ContentProvider（通过 Kotlin 桥接）"""
    try:
        bridge = _bridge.get_bridge()
        # 使用 bridge 的 context 查询
        ctx = bridge.device  # 临时借用 context
        # 通过 Python 直接调用 Android ContentResolver
        from android.content import ContentResolver
        from android.net import Uri
        resolver = ctx.getContentResolver()
        uri = Uri.parse(content_uri)
        cursor = resolver.query(uri, projection, selection, selection_args, sort_order)
        if cursor is None:
            return []
        results = []
        while cursor.moveToNext():
            row = {}
            for i, col in enumerate(projection):
                row[col] = cursor.getString(i)
            results.append(row)
        cursor.close()
        return results
    except Exception as e:
        return []


def _insert(content_uri, values):
    """插入 ContentProvider"""
    try:
        bridge = _bridge.get_bridge()
        ctx = bridge.device
        from android.content import ContentResolver
        from android.net import Uri
        resolver = ctx.getContentResolver()
        uri = Uri.parse(content_uri)
        result_uri = resolver.insert(uri, values)
        return result_uri is not None
    except Exception:
        return False


def list_events(days=7):
    """获取未来 N 天的日历事件

    Args:
        days: 查看未来几天（默认 7）

    Returns:
        [{"id": str, "title": str, "description": str, "dtstart": str, "dtend": str, "all_day": bool, "location": str}]
    """
    import time
    now_ms = int(time.time() * 1000)
    end_ms = now_ms + days * 24 * 60 * 60 * 1000

    projection = [
        "calendar_id", "title", "description",
        "dtstart", "dtend", "allDay", "eventLocation"
    ]

    try:
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        ctx = bridge.device
        from android.net import Uri
        from android.provider import CalendarContract

        uri = CalendarContract.Events.CONTENT_URI
        selection = "dtstart >= ? AND dtstart <= ?"
        selection_args = [str(now_ms), str(end_ms)]
        sort_order = "dtstart ASC"

        cursor = ctx.getContentResolver().query(
            uri, projection, selection, selection_args, sort_order
        )
        if cursor is None:
            return []

        events = []
        while cursor.moveToNext():
            events.append({
                "id": cursor.getString(0) or "",
                "title": cursor.getString(1) or "",
                "description": cursor.getString(2) or "",
                "dtstart": cursor.getString(3) or "",
                "dtend": cursor.getString(4) or "",
                "all_day": cursor.getString(5) == "1",
                "location": cursor.getString(6) or ""
            })
        cursor.close()
        return events
    except Exception as e:
        return []


def add_event(title, description="", dtstart_ms=0, dtend_ms=0, all_day=False, location=""):
    """添加日历事件

    Args:
        title: 事件标题
        description: 事件描述
        dtstart_ms: 开始时间（epoch 毫秒）
        dtend_ms: 结束时间（epoch 毫秒）
        all_day: 是否全天事件
        location: 地点

    Returns:
        True 成功，False 失败
    """
    try:
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        ctx = bridge.device
        from android.content import ContentValues
        from android.provider import CalendarContract

        values = ContentValues()
        values.put(CalendarContract.Events.CALENDAR_ID, 1)  # 默认日历
        values.put(CalendarContract.Events.TITLE, title)
        values.put(CalendarContract.Events.DESCRIPTION, description)
        values.put(CalendarContract.Events.DTSTART, dtstart_ms)
        values.put(CalendarContract.Events.DTEND, dtend_ms if dtend_ms else dtstart_ms + 3600000)
        values.put(CalendarContract.Events.ALL_DAY, 1 if all_day else 0)
        values.put(CalendarContract.Events.EVENT_TIMEZONE, "Asia/Shanghai")
        if location:
            values.put(CalendarContract.Events.EVENT_LOCATION, location)

        uri = ctx.getContentResolver().insert(CalendarContract.Events.CONTENT_URI, values)
        return uri is not None
    except Exception:
        return False


def today_events():
    """获取今天的日历事件"""
    import time
    now = time.localtime()
    start_of_day = int(time.mktime((now.tm_year, now.tm_mon, now.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)
    end_of_day = start_of_day + 24 * 60 * 60 * 1000

    try:
        from pyassist import _bridge
        bridge = _bridge.get_bridge()
        ctx = bridge.device
        from android.provider import CalendarContract

        projection = ["title", "description", "dtstart", "dtend", "allDay", "eventLocation"]
        selection = "dtstart >= ? AND dtstart <= ?"
        selection_args = [str(start_of_day), str(end_of_day)]

        cursor = ctx.getContentResolver().query(
            CalendarContract.Events.CONTENT_URI,
            projection, selection, selection_args, "dtstart ASC"
        )
        if cursor is None:
            return []

        events = []
        while cursor.moveToNext():
            events.append({
                "title": cursor.getString(0) or "",
                "description": cursor.getString(1) or "",
                "dtstart": cursor.getString(2) or "",
                "dtend": cursor.getString(3) or "",
                "all_day": cursor.getString(4) == "1",
                "location": cursor.getString(5) or ""
            })
        cursor.close()
        return events
    except Exception:
        return []
