package com.pyassist.api

import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject

/**
 * Python→Kotlin：Android 系统日历读写（预见/日程提醒用）。
 * 需 READ_CALENDAR 权限（运行时申请）；写需 WRITE_CALENDAR。
 * 全部方法 try-catch 不抛，失败返回空表/false。
 */
class CalendarApi(private val ctx: Context) {

    /**
     * 读未来 N 天的日历事件（按开始时间升序）。
     * @param days 未来几天（默认 7）
     * @return JSON 数组字符串：[{id,title,dtstart,dtend,allDay,location,calendarName}]
     */
    fun upcomingEvents(days: Int = 7): String = try {
        val now = System.currentTimeMillis()
        val end = now + days.toLong() * 24 * 60 * 60 * 1000
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            appendPath("byrange")
            appendPath(now.toString())
            appendPath(end.toString())
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME
        )
        val arr = JSONArray()
        ctx.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            val idIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
            val beginIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = c.getColumnIndex(CalendarContract.Instances.END)
            val titleIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val locIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
            val allDayIdx = c.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            val calIdx = c.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
            while (c.moveToNext()) {
                arr.put(JSONObject()
                    .put("id", c.getLong(idIdx))
                    .put("title", c.getString(titleIdx) ?: "")
                    .put("dtstart", c.getLong(beginIdx))
                    .put("dtend", c.getLong(endIdx))
                    .put("allDay", c.getInt(allDayIdx) == 1)
                    .put("location", c.getString(locIdx) ?: "")
                    .put("calendarName", c.getString(calIdx) ?: "")
                )
            }
        }
        arr.toString()
    } catch (e: Exception) {
        "[]"
    }

    /**
     * 读今明两天的「即将发生」事件（预见用）：从现在起 N 小时内开始的。
     * @param hours 未来几小时（默认 24）
     */
    fun imminentEvents(hours: Int = 24): String = try {
        val now = System.currentTimeMillis()
        val end = now + hours.toLong() * 60 * 60 * 1000
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            appendPath("byrange")
            appendPath(now.toString())
            appendPath(end.toString())
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY
        )
        val arr = JSONArray()
        ctx.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            val idIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
            val beginIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = c.getColumnIndex(CalendarContract.Instances.END)
            val titleIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val locIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
            val allDayIdx = c.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            while (c.moveToNext()) {
                // 跳过全天事件（无精确时刻，不适合「还有 N 分钟」提醒）
                if (c.getInt(allDayIdx) == 1) continue
                arr.put(JSONObject()
                    .put("id", c.getLong(idIdx))
                    .put("title", c.getString(titleIdx) ?: "")
                    .put("dtstart", c.getLong(beginIdx))
                    .put("dtend", c.getLong(endIdx))
                    .put("location", c.getString(locIdx) ?: "")
                )
            }
        }
        arr.toString()
    } catch (e: Exception) {
        "[]"
    }

    /** 检查日历权限（READ_CALENDAR）。 */
    fun hasPermission(): Boolean = try {
        ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }
}
