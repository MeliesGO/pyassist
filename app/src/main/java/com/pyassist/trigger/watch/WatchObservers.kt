package com.pyassist.trigger.watch

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Watch 观察器注册表（docs/Watch运行时原语方案.md §4）：resource URI → 归一化快照（键值全字符串，
 * 供谓词评估与 lastSnapshot 对比）。四族：device://（battery/network/screen，读法与 ConditionChecker
 * 同源，轮询）、dspace://<space>（直读 files/dataspace.db 最新一行展平——通用逃生舱，轮询）、
 * file://ws/<dir>（工作区目录快照，事件驱动 + 轮询兜底）、notify://<pkg|all>（通知快照，
 * 事件驱动 + dspace notify 空间轮询兜底）。返回 null = 观察失败（URI 非法/未知 kind/资源不可得），
 * 调用方记 evidence 不触发。
 */
object WatchObservers {

    private const val TAG = "WatchObservers"
    private const val DSPACE_DB = "dataspace.db"

    /** device:// 合法目标词表。 */
    val DEVICE_TARGETS = setOf("battery", "network", "screen")

    /** 取一次观察快照；IO 线程执行。null=观察失败。 */
    suspend fun snapshot(context: Context, resource: String): Map<String, String>? =
        withContext(Dispatchers.IO) {
            val (kind, target) = WatchCore.parseResource(resource) ?: return@withContext null
            try {
                when (kind) {
                    "device" -> deviceSnapshot(context, target)
                    "dspace" -> dspaceSnapshot(context, target)
                    "file" -> fileSnapshot(context, target)
                    "notify" -> notifySnapshot(context, target)
                    "http" -> WatchHttp.fetch(target)
                    else -> null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "观察失败 $resource: ${t.message}")
                null
            }
        }

    /** device://battery | network | screen。 */
    private fun deviceSnapshot(context: Context, target: String): Map<String, String>? = when (target) {
        "battery" -> {
            val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            mapOf(
                "level" to pct.toString(),
                "charging" to (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL).toString()
            )
        }
        "network" -> {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            mapOf("type" to when {
                caps == null -> "disconnected"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "other"
            })
        }
        "screen" -> {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            mapOf("on" to pm.isInteractive.toString())
        }
        else -> null
    }

    /** file://ws/<dir>：目录快照（键 file_count/latest_name/latest_mtime）；越界/目录不存在 → null。 */
    private fun fileSnapshot(context: Context, target: String): Map<String, String>? {
        val root = WatchFileSnap.resolveWsRoot(context.filesDir)
        val dir = WatchFileSnap.resolveTarget(root, target) ?: return null
        return WatchFileSnap.dirSnapshot(dir)
    }

    /**
     * notify://<pkg|all>：dspace notify 空间里该包最新一行的 pkg/title/text（+ts）。
     * 事件驱动为主（WatchEventRuntime），本快照是轮询兜底；库不存在 → null，
     * 库在但没有该包的行 → 空 Map（"暂无通知"不是观察失败，谓词按键缺失不满足）。
     */
    private fun notifySnapshot(context: Context, target: String): Map<String, String>? {
        val dbFile = File(context.filesDir, DSPACE_DB)
        if (!dbFile.exists()) return null
        val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery(
                "SELECT ts, data FROM entries WHERE space = ? ORDER BY ts DESC LIMIT 30",
                arrayOf("notify")
            ).use { c ->
                while (c.moveToNext()) {
                    val obj = try { JSONObject(c.getString(1)) } catch (_: Exception) { JSONObject() }
                    // 静音通知与事件路径同语义（muted=「别烦我」不触发）——轮询兜底也不评
                    if (obj.optBoolean("muted")) continue
                    // 通知镜像键历史为 "package"（NotifyListenerService 写入），容忍 "pkg" 变体
                    val pkg = obj.optString("package").ifEmpty { obj.optString("pkg") }
                    if (target != "all" && pkg != target) continue
                    val out = mutableMapOf<String, String>()
                    for (k in obj.keys()) {
                        val v = obj.opt(k) ?: continue
                        if (v is JSONObject || v is org.json.JSONArray) continue
                        out[k] = v.toString()
                    }
                    out["ts"] = c.getLong(0).toString()
                    return out
                }
                return emptyMap()
            }
        } finally {
            db.close()
        }
    }

    /**
     * dspace://<space>：最新一行展平（data 顶层标量字段 + ts）。库不存在/空间无行 → null
     * （观察失败而非空快照，避免 changes 语义把"库还没建"当成变化起点）。
     */
    private fun dspaceSnapshot(context: Context, space: String): Map<String, String>? {
        val dbFile = File(context.filesDir, DSPACE_DB)
        if (!dbFile.exists()) return null
        val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery(
                "SELECT ts, data FROM entries WHERE space = ? ORDER BY ts DESC LIMIT 1",
                arrayOf(space)
            ).use { c ->
                if (!c.moveToNext()) return null
                val obj = try { JSONObject(c.getString(1)) } catch (_: Exception) { JSONObject() }
                obj.put("ts", c.getLong(0))
                val out = mutableMapOf<String, String>()
                for (k in obj.keys()) {
                    val v = obj.opt(k) ?: continue
                    if (v is JSONObject || v is org.json.JSONArray) continue  // 嵌套结构不进谓词面
                    out[k] = v.toString()
                }
                return out
            }
        } finally {
            db.close()
        }
    }
}
