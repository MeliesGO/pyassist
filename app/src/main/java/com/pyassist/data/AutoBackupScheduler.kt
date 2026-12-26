package com.pyassist.data

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 自动备份调度器（P1）：WorkManager 唯一周期任务，每日凌晨 3:00 全量备份到 /sdcard/Documents
 * （pyassist_auto_<ts>.pabackup，成功后轮转保留最近 5 份）。模式存 prefs：每日/每周/关闭，
 * 设置页「备份与恢复」读写，改动即重排程。默认每日（事故教训：卸载一次全清，自动备份必须默认开）。
 */
object AutoBackupScheduler {

    private const val TAG = "AutoBackup"
    private const val WORK_NAME = "autobackup_periodic"
    private const val PREFS = "autobackup_prefs"
    private const val KEY_MODE = "mode"

    const val MODE_DAILY = "daily"
    const val MODE_WEEKLY = "weekly"
    const val MODE_OFF = "off"
    private const val HOUR = 3
    private const val MINUTE = 0

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前模式（默认每日）。 */
    fun mode(ctx: Context): String = prefs(ctx).getString(KEY_MODE, MODE_DAILY) ?: MODE_DAILY

    fun setMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString(KEY_MODE, mode).apply()
        if (mode == MODE_OFF) cancel(ctx) else schedule(ctx)
    }

    /** 下次触发时刻（对齐当天 3:00，已过则明天；纯函数单测直调）。 */
    internal fun nextRunAt(now: Calendar): Long =
        (Calendar.getInstance().apply {
            timeInMillis = now.timeInMillis
            set(Calendar.HOUR_OF_DAY, HOUR)
            set(Calendar.MINUTE, MINUTE)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }).timeInMillis

    /** 按 prefs 排程：每日/每周（7 天）周期 + 首次对齐凌晨 3:00。 */
    fun schedule(ctx: Context) {
        val intervalHours = if (mode(ctx) == MODE_WEEKLY) 7 * 24L else 24L
        val now = Calendar.getInstance()
        val next = nextRunAt(now)
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(intervalHours, TimeUnit.HOURS)
            .setInitialDelay(next - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        Log.i(TAG, "自动备份已排程：${mode(ctx)} 3:00（next=$next）")
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）。 */
    fun init(ctx: Context) {
        if (mode(ctx) != MODE_OFF) schedule(ctx)
    }
}

/** 自动备份 Worker：主进程内做全量备份（含工作区，不加密）；失败 retry（WorkManager 退避）。 */
class AutoBackupWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        return try {
            val helper = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
                .fullBackupHelper()
            when (val r = helper.createBackup(BackupPurpose.AUTO, includeWorkspace = true)) {
                is ExportResult.Success -> {
                    Log.i("AutoBackup", "自动备份完成：${r.path}")
                    Result.success()
                }
                // 未授权「所有文件访问」重试也没用，直接放弃（用户授权后下个周期自然恢复）
                ExportResult.NoPermission -> {
                    Log.w("AutoBackup", "自动备份跳过：未授权所有文件访问")
                    Result.success()
                }
                is ExportResult.Error -> {
                    Log.w("AutoBackup", "自动备份失败：${r.msg}")
                    Result.retry()
                }
            }
        } catch (t: Throwable) {
            Log.w("AutoBackup", "自动备份异常", t)
            Result.retry()
        }
    }
}
