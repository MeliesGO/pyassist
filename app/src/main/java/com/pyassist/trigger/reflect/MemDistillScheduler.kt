package com.pyassist.trigger.reflect

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 记忆蒸馏调度器（S1b：纯结构清理）：每 N 天（默认 3 天）凌晨（默认 3:30，避开反思时段）
 * 经 internal:memdistill 通道跑 pyext.memdistill——agent 私有记忆（向量库 space=agent）去重
 * （精确/近重复）+ 过期快照清理 + 备份轮转（LLM 聚类压缩已移除）；通道顺带承担 dspace 留存裁剪
 * （timeline/runs/actions/triggers 30 天、notify 14 天；原 observer 每日职责，observer 删除后迁入）。
 *
 * 排程：WorkManager 唯一周期任务（intervalDays 间隔，对齐 hour:minute；UPDATE 重复登记不重置）。
 * 开关/间隔/时刻存 prefs（向量记忆库页「记忆蒸馏」卡片读写，改动即重排程）。
 */
object MemDistillScheduler {

    private const val TAG = "MemDistill"
    private const val WORK_NAME = "memdistill_periodic"
    private const val PREFS = "memdistill_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_DAYS = "interval_days"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"

    const val DEFAULT_INTERVAL_DAYS = 3
    const val DEFAULT_HOUR = 3
    const val DEFAULT_MINUTE = 30

    /** 间隔天数合法区间（设置卡片步进器范围）。 */
    const val MIN_INTERVAL_DAYS = 1
    const val MAX_INTERVAL_DAYS = 14

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    /** 蒸馏间隔天数（默认 3，钳位 1-14）。 */
    fun intervalDays(ctx: Context): Int =
        prefs(ctx).getInt(KEY_INTERVAL_DAYS, DEFAULT_INTERVAL_DAYS).coerceIn(MIN_INTERVAL_DAYS, MAX_INTERVAL_DAYS)

    /** 触发时刻（默认 3:30）。 */
    fun hour(ctx: Context): Int = prefs(ctx).getInt(KEY_HOUR, DEFAULT_HOUR).coerceIn(0, 23)
    fun minute(ctx: Context): Int = prefs(ctx).getInt(KEY_MINUTE, DEFAULT_MINUTE).coerceIn(0, 59)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    fun setIntervalDays(ctx: Context, days: Int) {
        prefs(ctx).edit().putInt(KEY_INTERVAL_DAYS, days).apply()
        if (isEnabled(ctx)) schedule(ctx)   // 改配置即重排程
    }

    fun setTime(ctx: Context, hour: Int, minute: Int) {
        prefs(ctx).edit().putInt(KEY_HOUR, hour).putInt(KEY_MINUTE, minute).apply()
        if (isEnabled(ctx)) schedule(ctx)
    }

    /** 下次触发时刻（对齐当天 hour:minute，已过则明天；纯函数单测直调）。 */
    internal fun nextRunAt(now: Calendar, hour: Int, minute: Int): Long =
        (Calendar.getInstance().apply {
            timeInMillis = now.timeInMillis
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }).timeInMillis

    /** 间隔天数 → 周期间隔小时数（钳位后换算；纯函数单测直调）。 */
    internal fun intervalHours(days: Int): Long =
        days.coerceIn(MIN_INTERVAL_DAYS, MAX_INTERVAL_DAYS) * 24L

    /** 按 prefs 配置排程：intervalDays 天周期 + 首次对齐 hour:minute（重复登记 UPDATE 保留既有周期）。 */
    fun schedule(ctx: Context) {
        val days = intervalDays(ctx)
        val now = Calendar.getInstance()
        val next = nextRunAt(now, hour(ctx), minute(ctx))
        val request = PeriodicWorkRequestBuilder<MemDistillWorker>(intervalHours(days), TimeUnit.HOURS)
            .setInitialDelay(next - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        Log.i(TAG, "记忆蒸馏已排程：每 $days 天 ${hour(ctx)}:%02d（next=$next）".format(minute(ctx)))
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）。 */
    fun init(ctx: Context) {
        if (isEnabled(ctx)) schedule(ctx)
    }
}

/**
 * 记忆蒸馏 Worker：组装 voice_config（与每日反思同一份 voice_wake prefs——
 * 只传 silent 会回落已失效的内置端点）→ internal:memdistill 通道执行，5 分钟超时。
 * 结果由 pyext.memdistill 自行 notify 报告，Worker 不播报。
 */
class MemDistillWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            val voiceConfig = VoiceWakeService.assistantConfigJson(applicationContext, silent = true)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:memdistill", "记忆蒸馏", "MEMDISTILL",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "voice_config" to voiceConfig
                ),
                timeoutMs = 300_000   // 5 分钟（pyext 侧同额预算，超预算安全收尾）
            )
            Log.i("MemDistill", "记忆蒸馏已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("MemDistill", "记忆蒸馏发起失败", t)
            Result.retry()
        }
    }
}
