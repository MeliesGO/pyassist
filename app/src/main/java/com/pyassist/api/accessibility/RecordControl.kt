package com.pyassist.api.accessibility

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp
import com.pyassist.data.WorkspaceManager
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「教一遍就会」录制控制（主进程）：状态文件读写 + 常驻录制通知 + 停止入口。
 *
 * 与 :py 进程录制器钉死的契约：
 * - 状态文件 filesDir/recording_state.json：{"recording":bool,"session":"yyyyMMdd_HHmmss","startedAt":ms}
 *   ——本类写（主进程），录制器（:py）读；
 * - 产物目录 `<工作区>/recordings/<session>/`（events.jsonl + meta.json + nodes/ + shots/），
 *   工作区根解析与 WorkspaceManager.rootOf 同源。
 *
 * 通知「停止」action 形态 = 动态注册的 RecordStopReceiver（本文件内）：start 时注册、stop 时注销，
 * RECEIVER_NOT_EXPORTED + action/package 双限定，不新增 manifest 组件。代价：主进程被杀后通知按钮
 * 失效（悬浮球菜单里的停止仍可用，状态文件在磁盘不丢）。
 */
object RecordControl {

    private const val TAG = "RecordControl"
    private const val STATE_FILE = "recording_state.json"
    private const val NOTIFY_ID = 1005

    /** 录制通知「停止」按钮的广播 action（仅本应用内，配合 RECEIVER_NOT_EXPORTED）。 */
    const val ACTION_STOP_RECORD = "com.pyassist.action.STOP_RECORD"

    /** 录制期间动态注册的停止接收器（非录制期为 null）。 */
    private var stopReceiver: RecordStopReceiver? = null

    /** 是否录制中（读状态文件；文件缺失/坏 JSON/IO 异常一律按未录制容错）。 */
    fun isRecording(ctx: Context): Boolean = runCatching {
        readState(ctx.applicationContext)?.optBoolean("recording", false) == true
    }.getOrDefault(false)

    /** 开始录制：若已在录制先按 stop 收尾（旧会话照常泛化）；随后生成 session、原子写状态、挂常驻通知。 */
    @Synchronized
    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (isRecording(appCtx)) stop(appCtx)
        val session = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        // 预建产物目录（录制器只管往里写；空目录=无事件，泛化侧据此识别空录制）
        File(WorkspaceManager.rootOf(appCtx), "recordings/$session").mkdirs()
        writeState(appCtx, recording = true, session = session, startedAt = System.currentTimeMillis())
        registerStopReceiver(appCtx)
        showNotification(appCtx)
        Log.i(TAG, "开始录制：$session")
    }

    /** 停止录制：状态置 false（原子写）、撤通知、触发静默泛化（Kotlin→Python：经 ExecutionBus 送内置 agent）。 */
    @Synchronized
    fun stop(ctx: Context) {
        val appCtx = ctx.applicationContext
        val state = runCatching { readState(appCtx) }.getOrNull()
        val session = state?.optString("session").orEmpty()
        writeState(
            appCtx, recording = false,
            session = session,
            startedAt = state?.optLong("startedAt", 0L) ?: 0L
        )
        unregisterStopReceiver(appCtx)
        NotificationManagerCompat.from(appCtx).cancel(NOTIFY_ID)
        Log.i(TAG, "停止录制：$session")
        if (session.isNotBlank()) RecordGeneralizer.generalize(appCtx, session)
    }

    // ---------- 内部 ----------

    private fun readState(ctx: Context): JSONObject? = runCatching {
        val f = File(ctx.filesDir, STATE_FILE)
        if (!f.isFile) null else JSONObject(f.readText())
    }.getOrNull()

    /** 原子写状态文件：tmp 写好后 rename 覆盖（rename 失败兜底直写，保证状态可读）。 */
    private fun writeState(ctx: Context, recording: Boolean, session: String, startedAt: Long) {
        val json = JSONObject()
            .put("recording", recording)
            .put("session", session)
            .put("startedAt", startedAt)
            .toString()
        val target = File(ctx.filesDir, STATE_FILE)
        val tmp = File(ctx.filesDir, "$STATE_FILE.tmp")
        runCatching {
            tmp.writeText(json)
            if (!tmp.renameTo(target)) {
                target.writeText(json)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "写录制状态失败", it) }
    }

    /** 常驻录制通知（CHANNEL_ENGINE 低打扰无提示音）：点通知回主界面，「停止」action 走动态接收器。 */
    private fun showNotification(ctx: Context) {
        val contentIntent = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getBroadcast(
            ctx, 1,
            Intent(ACTION_STOP_RECORD).setPackage(ctx.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, PyAssistApp.CHANNEL_ENGINE)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("● 录制中 · 教一遍就会")
            .setContentText("正常操作一遍即可，完成后点「停止」生成脚本")
            .setContentIntent(contentIntent)
            .addAction(0, "停止", stopIntent)
            .setOngoing(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(NOTIFY_ID, n)
        } catch (_: SecurityException) {
            // 通知权限被拒：录制本身不受影响（状态文件已写），仅少了通知栏停止入口
        }
    }

    private fun registerStopReceiver(ctx: Context) {
        unregisterStopReceiver(ctx)
        val receiver = RecordStopReceiver()
        runCatching {
            ContextCompat.registerReceiver(
                ctx, receiver, IntentFilter(ACTION_STOP_RECORD),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            stopReceiver = receiver
        }.onFailure { Log.w(TAG, "注册停止接收器失败", it) }
    }

    private fun unregisterStopReceiver(ctx: Context) {
        stopReceiver?.let {
            runCatching { ctx.unregisterReceiver(it) }
            stopReceiver = null
        }
    }
}

/** 录制通知「停止」按钮接收器（主进程，动态注册；收到广播在后台线程收尾本次录制）。 */
class RecordStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != RecordControl.ACTION_STOP_RECORD) return
        val pending = goAsync()
        Thread {
            try {
                RecordControl.stop(context.applicationContext)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
