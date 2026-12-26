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
 * 夜循环总线（NightOps，心智进化三件套共享底座）：把所有「夜间脑力活」收进一条串行阶段管线，
 * 避免多个 LLM/训练负载并发互踩（功耗与 token 双炸）。
 *
 * 阶段管线（docs/心智进化三件套施工方案.md §〇）：
 *   21:00 每日反思（ReflectionScheduler 既有，独立排程）→ 本总线 22:00 主批：
 *   [实验分析 experiment → 技能编译 skillgrow → 心智日批 mind → 睡眠巩固 dream → 世界模型 world → 巡检 memcheck]
 *   → 02:30 训练批 forge（仅充电）。
 *
 * 执行契约：Kotlin 只负责「算出启用的阶段清单 + 充电约束」，真正的串行在 :py 进程内
 * pyext/nightops.main() 完成（阶段逐个 try 降级，一段失败不影响后续）；未就绪模块
 * 自动跳过留痕——总线先行，阶段逐个点亮。
 * 每阶段独立 prefs 开关 + 总开关；阶段留痕写 dspace「nightops」空间，AutonomyLedger 可见。
 */
object NightOpsScheduler {

    private const val TAG = "NightOps"
    private const val WORK_MAIN = "nightops_main"
    private const val WORK_FORGE = "nightops_forge"
    private const val PREFS = "nightops_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_STAGE = "stage_"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"

    const val DEFAULT_HOUR = 22
    const val DEFAULT_MINUTE = 0
    const val FORGE_HOUR = 2
    const val FORGE_MINUTE = 30

    /** 主批阶段与顺序（extras["stages"] 契约；:py 侧按此串行）。dream 接在 mind 后消化当日积累，
     *  memcheck 收尾：坏了要出声。 */
    val MAIN_STAGES = listOf("experiment", "skillgrow", "mind", "dream", "world", "memcheck")

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun isStageEnabled(ctx: Context, stage: String): Boolean =
        prefs(ctx).getBoolean(KEY_STAGE + stage, true)

    fun setStageEnabled(ctx: Context, stage: String, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_STAGE + stage, enabled).apply()
    }

    fun hour(ctx: Context): Int = prefs(ctx).getInt(KEY_HOUR, DEFAULT_HOUR).coerceIn(0, 23)
    fun minute(ctx: Context): Int = prefs(ctx).getInt(KEY_MINUTE, DEFAULT_MINUTE).coerceIn(0, 59)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    /** 登记两套周期任务：主批（对齐 hour:minute）+ 训练批（02:30，充电约束由 WorkManager 保证）。 */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        val mainRequest = PeriodicWorkRequestBuilder<NightOpsWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelay(ctx, hour(ctx), minute(ctx)), TimeUnit.MILLISECONDS)
            .build()
        wm.enqueueUniquePeriodicWork(WORK_MAIN, ExistingPeriodicWorkPolicy.UPDATE, mainRequest)
        val forgeRequest = PeriodicWorkRequestBuilder<ForgeWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelay(ctx, FORGE_HOUR, FORGE_MINUTE), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK_FORGE, ExistingPeriodicWorkPolicy.UPDATE, forgeRequest)
        Log.i(TAG, "夜循环已排程：主批每天 ${hour(ctx)}:%02d + 训练批每天 $FORGE_HOUR:$FORGE_MINUTE（充电时）"
            .format(minute(ctx)))
    }

    fun cancel(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork(WORK_MAIN)
        wm.cancelUniqueWork(WORK_FORGE)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）。 */
    fun init(ctx: Context) {
        if (isEnabled(ctx)) schedule(ctx)
    }

    /** 距下次目标时刻的毫秒数（今日已过→明日；纯函数单测直调）。 */
    internal fun initialDelay(ctx: Context, hour: Int, minute: Int): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            timeInMillis = now.timeInMillis
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }
        return target.timeInMillis - now.timeInMillis
    }

    /** 主批启用的阶段清单（prefs 过滤；纯函数单测直调）。 */
    internal fun enabledStages(ctx: Context): String =
        MAIN_STAGES.filter { isStageEnabled(ctx, it) }.joinToString(",")
}

/**
 * 夜循环主批 Worker：实验分析 → 技能编译 → 心智日批 → 睡眠记忆巩固 → 世界模型 → 巡检（启用的阶段串行）。
 * internal:nightops extras 契约 {"action":"main","stages":"experiment,skillgrow,mind,dream,world,memcheck"}；
 * 编译零 LLM 无需 voice_config；串行与降级在 pyext/nightops 侧完成。
 */
class NightOpsWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val stages = NightOpsScheduler.enabledStages(applicationContext)
            if (stages.isBlank()) {
                Log.i("NightOps", "全部主批阶段已停用，空转")
                return@withContext Result.success()
            }
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:nightops", "夜循环主批", "NIGHTOPS",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "main",
                    "stages" to stages
                ),
                timeoutMs = 600_000   // 10 分钟：多阶段串行上限（各阶段内部自带降级）
            )
            Log.i("NightOps", "夜循环主批已发起 stages=$stages")
            Result.success()
        } catch (t: Throwable) {
            Log.w("NightOps", "夜循环主批发起失败", t)
            Result.retry()
        }
    }
}

/**
 * 夜循环训练批 Worker：Forge 微模型工厂夜间重训（默认 02:30）。
 * 充电约束由 WorkManager Constraints 保证——不充电时 WorkManager 自动推迟到条件满足，
 * 无需自判电量。extras 契约 {"action":"forge"}。
 */
class ForgeWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            ep.executionBus().startExecutionWithPath(
                0L, "internal:nightops", "夜循环训练批", "NIGHTOPS",
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                    "action" to "forge"
                ),
                timeoutMs = 600_000
            )
            Log.i("NightOps", "夜循环训练批已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("NightOps", "夜循环训练批发起失败", t)
            Result.retry()
        }
    }
}
