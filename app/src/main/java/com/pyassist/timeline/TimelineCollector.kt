package com.pyassist.timeline

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Process
import android.util.Log
import com.pyassist.data.DataSpaceWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 时间线采集器（全量记忆 Total Recall）：每 15 分钟（WorkManager 下限）把
 * ① App 使用会话（UsageStats 前/后台事件配对成 {pkg,start,end}）
 * ② 位置轨迹点（lastKnown 位移 >300m 才记，省电）
 * 镜像进 dspace「timeline」空间（query_data 可查；30 天留存由 memdistill 周期裁剪）。
 *
 * 权限降级：未授权使用统计（PACKAGE_USAGE_STATS）→ 会话采集整体跳过；
 * 未授权定位 → 只跳过轨迹点。两者都不影响其他列（通知镜像早已在 notify 空间）。
 * 剪贴板背景读取被 Android 10+ 系统硬禁，本采集器不含剪贴板（诚实边界）。
 */
object TimelineCollector {

    private const val TAG = "Timeline"
    private const val PREFS = "timeline_prefs"
    private const val KEY_LAST_POLL = "last_poll_ms"
    private const val KEY_FG_PKG = "fg_pkg"
    private const val KEY_FG_SINCE = "fg_since"
    private const val KEY_LAST_LAT = "last_lat"
    private const val KEY_LAST_LNG = "last_lng"

    /** 应用会话（配对面产物的单元）。 */
    data class Session(val pkg: String, val startMs: Long, val endMs: Long)

    /** 位置轨迹最小位移（米）。 */
    private const val MIN_MOVE_M = 300f

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 使用统计权限（引导用户去 设置→使用情况访问权限 授权；UI 据此显示提示卡）。 */
    fun usageAccessGranted(ctx: Context): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 定位权限（细/粗任一）。 */
    fun locationGranted(ctx: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    /**
     * 前/后台事件配成会话（纯函数，JVM 单测直测）：
     * 遍历有序事件，MOVE_TO_FOREGROUND 开一段（同包重复开=先闭前一段），
     * MOVE_TO_BACKGROUND/SCREEN_OFF/关机 闭当前段；返回 (新会话, 结束时仍在前台的包+起始时刻)。
     * 超短会话（<5s，解锁即锁屏类噪音）丢弃。
     */
    fun pairSessions(
        events: List<Triple<Int, String, Long>>,
        openPkg: String?, openSince: Long
    ): Triple<List<Session>, String?, Long> {
        val out = mutableListOf<Session>()
        var curPkg = openPkg
        var curSince = openSince
        fun close(end: Long) {
            val p = curPkg ?: return
            if (end - curSince >= 5000) out += Session(p, curSince, end)
            curPkg = null
            curSince = 0
        }
        for ((type, pkg, ts) in events) {
            when (type) {
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    close(ts)
                    curPkg = pkg
                    curSince = ts
                }
                UsageEvents.Event.MOVE_TO_BACKGROUND -> close(ts)
                // 息屏/锁屏即闭段（SCREEN_NON_INTERACTIVE 覆盖息屏；无关机事件——跨轮询的
                // 未闭合段由「下次 FOREGROUND 先闭前段」兜底，最长虚长 15 分钟可接受）
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> close(ts)
            }
        }
        return Triple(out, curPkg, curSince)
    }

    /** 采集一轮（Worker 与 UI 手动刷新共用）：上次轮询点 → 现在。返回写入条数。 */
    suspend fun collectOnce(ctx: Context, now: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        val prefs = prefs(ctx)
        var written = 0
        // ── ① App 使用会话 ──
        if (usageAccessGranted(ctx)) {
            runCatching {
                val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
                var from = prefs.getLong(KEY_LAST_POLL, 0L)
                if (from <= 0L || from > now) from = now - 6 * 3600_000L  // 首跑回看 6h（防爆量）
                val raw = mutableListOf<Triple<Int, String, Long>>()
                val ev = usm.queryEvents(from, now)
                val e = UsageEvents.Event()
                while (ev.hasNextEvent()) {
                    ev.getNextEvent(e)
                    if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                        e.eventType == UsageEvents.Event.MOVE_TO_BACKGROUND ||
                        e.eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                    ) {
                        raw += Triple(e.eventType, e.packageName, e.timeStamp)
                    }
                }
                val (sessions, openPkg, openSince) = pairSessions(
                    raw,
                    prefs.getString(KEY_FG_PKG, null)?.takeIf { it.isNotBlank() },
                    prefs.getLong(KEY_FG_SINCE, 0L)
                )
                sessions.forEach { s ->
                    DataSpaceWriter.append(
                        ctx, "timeline",
                        JSONObject().put("type", "app").put("pkg", s.pkg)
                            .put("start", s.startMs).put("end", s.endMs)
                            .put("dur_s", ((s.endMs - s.startMs) / 1000).toInt()),
                        s.endMs
                    )
                    written++
                }
                prefs.edit()
                    .putString(KEY_FG_PKG, openPkg ?: "")
                    .putLong(KEY_FG_SINCE, openSince)
                    .apply()
            }.onFailure { Log.w(TAG, "使用会话采集失败", it) }
        }
        // ── ② 位置轨迹点 ──
        if (locationGranted(ctx)) {
            runCatching {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val loc: Location? = lm.getProviders(true)
                    .firstNotNullOfOrNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                if (loc != null) {
                    val lastLat = prefs.getLong(KEY_LAST_LAT, Long.MIN_VALUE)
                    val lastLng = prefs.getLong(KEY_LAST_LNG, Long.MIN_VALUE)
                    val moved = if (lastLat == Long.MIN_VALUE) Float.MAX_VALUE
                    else FloatArray(1).also {
                        Location.distanceBetween(
                            lastLat / 1e6, lastLng / 1e6, loc.latitude, loc.longitude, it
                        )
                    }[0]
                    if (moved > MIN_MOVE_M) {
                        DataSpaceWriter.append(
                            ctx, "timeline",
                            JSONObject().put("type", "loc")
                                .put("lat", (loc.latitude * 1e6).roundToInt())
                                .put("lng", (loc.longitude * 1e6).roundToInt())
                                .put("acc", loc.accuracy.toInt())
                        )
                        written++
                        prefs.edit()
                            .putLong(KEY_LAST_LAT, (loc.latitude * 1e6).roundToInt().toLong())
                            .putLong(KEY_LAST_LNG, (loc.longitude * 1e6).roundToInt().toLong())
                            .apply()
                    }
                }
            }.onFailure { Log.w(TAG, "位置采集失败", it) }
        }
        prefs.edit().putLong(KEY_LAST_POLL, now).apply()
        written
    }
}
