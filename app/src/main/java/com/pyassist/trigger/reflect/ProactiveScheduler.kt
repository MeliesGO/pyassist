package com.pyassist.trigger.reflect

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 主动智能调度（P0，docs/主动智能施工方案.md）：早安/晚安/深夜提醒三档定时开口。
 * 经 `internal:proactive` 通道送 pyext/proactive.py——眼色闸（配额/免打扰/情境）+ 人格语气渲染后
 * chat_post 上屏。不走 LLM（P0 结构化模板，瞬时可靠）；P1 扩事件驱动时机与 agent 生成。
 *
 * 排程：三套独立 WorkManager 周期任务（UPDATE 重复登记不重置），进程被杀/重启自动恢复。
 * 开关存 prefs（proactive_prefs），默认开。
 */
object ProactiveScheduler {

    private const val TAG = "Proactive"
    private const val WORK_MORNING = "proactive_morning"
    private const val WORK_EVENING = "proactive_evening"
    private const val WORK_NIGHT = "proactive_night"
    private const val WORK_BUTLER = "proactive_butler"
    private const val WORK_REVISIT = "proactive_revisit"
    private const val WORK_FORESIGHT = "proactive_foresight"
    private const val WORK_PURSUIT_PM = "pursuit_evening"
    private const val WORK_PURSUIT_SCAN = "pursuit_scan"
    private const val PREFS = "proactive_prefs"
    private const val KEY_ENABLED = "enabled"

    /** 默认时刻：早 7:30 / 晚 21:00 / 深夜 23:30（深夜另有屏幕亮闸，不必准点）。 */
    const val MORNING_HOUR = 7
    const val MORNING_MIN = 30
    const val EVENING_HOUR = 21
    const val NIGHT_HOUR = 23
    const val NIGHT_MIN = 30

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    /** 登记三套周期任务（24h 对齐各自时刻；UPDATE 不重置已排程）。 */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork(
            WORK_MORNING, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<MorningWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(MORNING_HOUR, MORNING_MIN), TimeUnit.MILLISECONDS)
                .build()
        )
        wm.enqueueUniquePeriodicWork(
            WORK_EVENING, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<EveningWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(EVENING_HOUR, 0), TimeUnit.MILLISECONDS)
                .build()
        )
        wm.enqueueUniquePeriodicWork(
            WORK_NIGHT, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<NightWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(NIGHT_HOUR, NIGHT_MIN), TimeUnit.MILLISECONDS)
                .build()
        )
        // 感官 S3：管家巡检（每晚 20:30，早于晚间汇报）
        wm.enqueueUniquePeriodicWork(
            WORK_BUTLER, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ButlerWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(20, 30), TimeUnit.MILLISECONDS)
                .build()
        )
        // 主动形态⑤：贴心朋友回访（每天 12:30，午后一次不唠叨）
        wm.enqueueUniquePeriodicWork(
            WORK_REVISIT, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RevisitWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(12, 30), TimeUnit.MILLISECONDS)
                .build()
        )
        // 主动形态②：预见（每小时检查临近事项，15min 内破窗）；非紧急扫描加电量不低约束（低电延后，省电）
        // UPDATE（非 KEEP）：存量设备已排程，KEEP 会忽略新约束；UPDATE 应用约束且保留周期不重置计时
        wm.enqueueUniquePeriodicWork(
            WORK_FORESIGHT, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ForesightWorker>(1, TimeUnit.HOURS)
                .setInitialDelay(5, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
        )
        // 追求·晚间复盘（21:30）：今天推进了什么、明天做什么
        wm.enqueueUniquePeriodicWork(
            WORK_PURSUIT_PM, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PursuitEveningWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelay(21, 30), TimeUnit.MILLISECONDS)
                .build()
        )
        // 追求·找机会（每 2 小时）：情境 × 目标 → 有机会才说；非紧急扫描加电量不低约束（UPDATE 应用约束保留周期）
        wm.enqueueUniquePeriodicWork(
            WORK_PURSUIT_SCAN, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<PursuitScanWorker>(2, TimeUnit.HOURS)
                .setInitialDelay(20, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
        )
    }

    fun cancel(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork(WORK_MORNING)
        wm.cancelUniqueWork(WORK_EVENING)
        wm.cancelUniqueWork(WORK_NIGHT)
        wm.cancelUniqueWork(WORK_BUTLER)
        wm.cancelUniqueWork(WORK_REVISIT)
        wm.cancelUniqueWork(WORK_FORESIGHT)
        wm.cancelUniqueWork(WORK_PURSUIT_PM)
        wm.cancelUniqueWork(WORK_PURSUIT_SCAN)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）。 */
    fun init(ctx: Context) {
        if (isEnabled(ctx)) schedule(ctx)
    }

    /** 距下次目标时刻的毫秒数（今日已过→明日）。 */
    private fun initialDelay(hour: Int, minute: Int): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (before(now)) add(Calendar.DAY_OF_YEAR, 1)
        }
        return target.timeInMillis - now.timeInMillis
    }

    /** 三档共用的发起（scene + 可选 extras）。suspend：startExecutionWithPath 是挂起函数。 */
    internal suspend fun fire(ctx: Context, scene: String, extras: Map<String, String> = emptyMap()) {
        try {
            val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
            val full = mutableMapOf(
                TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                "scene" to scene
            )
            full.putAll(extras)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:proactive", "主动·$scene", "PROACTIVE", full
            )
            Log.i(TAG, "主动开口已发起 scene=$scene")
        } catch (t: Throwable) {
            Log.w(TAG, "主动开口发起失败 scene=$scene", t)
        }
    }
}

/** 早安（7:30）：结构化问候 + 今日提示（P1 扩 agent 生成带记忆/日程）。 */
class MorningWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            ProactiveScheduler.fire(applicationContext, "morning")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "早安发起失败", t)
            Result.retry()
        }
    }
}

/** 晚间汇报（21:00）：今日总结/昨日未完（P1 接反思产出）。 */
class EveningWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            ProactiveScheduler.fire(applicationContext, "evening")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "晚间发起失败", t)
            Result.retry()
        }
    }
}

/** 深夜提醒（23:30）：屏幕还亮才提（眼色闸在 proactive.py 里判），每天最多 1 次。 */
class NightWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            ProactiveScheduler.fire(applicationContext, "night", mapOf("screen_long" to "1"))
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "深夜提醒发起失败", t)
            Result.retry()
        }
    }
}

/** 管家巡检（感官 S3，20:30）：触发器健康检查 → 有异常才提建议+汇报（无异常不打扰）。 */
class ButlerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:butler", "管家巡检", "BUTLER",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "health"
                )
            )
            Log.i("Proactive", "管家巡检已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "管家巡检发起失败", t)
            Result.retry()
        }
    }
}

/** 贴心朋友回访（主动形态⑤，12:30）：到期事项 → 像朋友一样回访「上次说的那个…」。 */
class RevisitWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:companion", "朋友回访", "COMPANION",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "due"
                )
            )
            Log.i("Proactive", "朋友回访已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "朋友回访发起失败", t)
            Result.retry()
        }
    }
}

/** 预见（主动形态②，每小时）：检查临近事项 → 15min 内破窗 / 1h 内提醒。 */
class ForesightWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:foresight", "预见检查", "FORESIGHT",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "check"
                )
            )
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "预见检查发起失败", t)
            Result.success()  // 每小时任务，失败不重试（下次再来）
        }
    }
}

/** 追求·晚间复盘（21:30）：今天推进了什么、明天做什么 → 像朋友一样汇报。 */
class PursuitEveningWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:pursuit", "追求·晚间复盘", "PURSUIT",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "evening"
                )
            )
            Log.i("Proactive", "追求晚间复盘已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Proactive", "追求晚间复盘发起失败", t)
            Result.retry()
        }
    }
}

/** 追求·找机会（每 2 小时）：情境 × 目标 → 有机会才说（宁缺毋滥）。 */
class PursuitScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:pursuit", "追求·找机会", "PURSUIT",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "scan"
                )
            )
            Result.success()
        } catch (t: Throwable) {
            Result.success()
        }
    }
}
