package com.pyassist.trigger.schedule

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import java.util.concurrent.TimeUnit

/** 省电模式调度入口：WorkManager 15 分钟周期任务（低精度兜底，触发时间可能有十几分钟偏差）。 */
object WorkScheduler {

    const val PERIOD_MS = 15 * 60 * 1000L

    private fun workName(triggerId: Long) = "schedule_trigger_$triggerId"

    /** 以唯一任务名登记周期任务；重复登记走 UPDATE 保留原排程不重置。 */
    fun schedule(ctx: Context, triggerId: Long) {
        val request = PeriodicWorkRequestBuilder<ScheduleWorker>(PERIOD_MS, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(ScheduleWorker.KEY_TRIGGER_ID to triggerId))
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(workName(triggerId), ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** 取消某触发器的周期任务。 */
    fun cancel(ctx: Context, triggerId: Long) {
        WorkManager.getInstance(ctx).cancelUniqueWork(workName(triggerId))
    }
}

/**
 * 省电模式 Worker：每 15 分钟被唤起一次，检查 cron 在上一个周期窗口内是否有到点时刻，
 * 有则 fire 一次（窗口命中制：一个周期至多触发一次，错过的时刻不补）。
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class ScheduleWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val triggerId = inputData.getLong(KEY_TRIGGER_ID, -1L)
        if (triggerId <= 0) return Result.success()
        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val trigger = entryPoint.triggerDao().getById(triggerId) ?: return Result.success()
        // 已关闭/删除/切回精确模式：不执行（任务取消由 ScheduleCoordinator 负责，这里兜底）
        if (!trigger.enabled || trigger.type != TriggerManager.TYPE_SCHEDULE) return Result.success()
        val config = ScheduleConfig.parse(trigger.configJson) ?: return Result.success()
        if (!config.lowPower) return Result.success()
        val now = System.currentTimeMillis()
        val windowStartSec = (now - WorkScheduler.PERIOD_MS) / 1000.0
        val eval = entryPoint.nextRunCalculator().eval(config.cron, windowStartSec)
        if (eval.valid && eval.nextAt in 1..now) {
            // 多条件门控（与 AlarmReceiver 同款——2026-09 普查 #13：省电通道自初始提交起从未评估条件，
            // 「仅充电/仅工作日/时间段」等条件在省电模式静默失效）
            val (pass, unmet) = com.pyassist.trigger.condition.ConditionChecker.evaluateDetailed(
                applicationContext, trigger.conditionsJson,
                mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE)
            )
            if (!pass) {
                TriggerLogRecorder.log(applicationContext, triggerId, fired = false,
                    reason = "条件未满足（省电通道）：$unmet", detail = unmet)
            }
            if (pass) {
            TriggerLogRecorder.log(applicationContext, triggerId, fired = true, reason = "定时触发（省电通道）")
            when {
                // skill 定时（创建侧不写 lowPower，正常到不了这里；兜底与 AlarmReceiver 同路：
                // configJson.skill_template → scriptId≤0 哨兵直挂 internal:assistant，不跑脚本）
                com.pyassist.trigger.agenttask.AgentTaskDispatcher.isAgentTask(trigger) -> {
                    val cfgObj = runCatching { org.json.JSONObject(trigger.configJson) }
                        .getOrNull() ?: org.json.JSONObject()
                    val skillName = cfgObj.optString("skill_name")
                    val extras = mapOf(
                        TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                        "force_agent" to "1",
                        "skill_name" to skillName,
                        "skill_template" to cfgObj.optString("skill_template"),
                        "skill_tools" to cfgObj.optString("skill_tools"),
                        "voice_command" to "定时执行技能「$skillName」",
                        // 无头 agent 调用必须走 assistantConfigJson（同 AlarmReceiver），裸传 silent 回落失效端点
                        "voice_config" to com.pyassist.trigger.voice.VoiceWakeService
                            .assistantConfigJson(applicationContext, silent = true)
                    )
                    entryPoint.executionBus().startExecutionWithPath(
                        0L, "internal:assistant", "定时任务·$skillName",
                        TriggerManager.TYPE_SCHEDULE, extras, timeoutMs = 10 * 60 * 1000L
                    )
                    // S4b 自主账本：定时 fire 计数（与 AlarmReceiver 通道同埋点）
                    cfgObj.optLong("skill_id").takeIf { it > 0 }?.let { sid ->
                        entryPoint.skillDao().recordUse(sid, System.currentTimeMillis())
                    }
                    entryPoint.triggerDao().updateLastFiredAtById(triggerId, System.currentTimeMillis())
                }
                // WEBAPP 目标走容器脚本通道（scriptId=0，路径在 targetPath）
                trigger.targetType == "WEBAPP" -> {
                    entryPoint.triggerManager().fireWebapp(
                        applicationContext, trigger.targetPath, TriggerManager.TYPE_SCHEDULE,
                        mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE)
                    )
                }
                else -> {
                    entryPoint.triggerManager().fire(
                        applicationContext,
                        trigger.scriptId,
                        TriggerManager.TYPE_SCHEDULE,
                        mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE)
                    )
                }
            }
            }
            // 命中后推进下次时间展示（cron 下次到点；实际触发仍有周期偏差，属省电模式已知低精度；条件跳过同样推进）
            val next = entryPoint.nextRunCalculator().eval(config.cron)
            entryPoint.triggerDao()
                .updateNextRunAt(triggerId, if (next.valid && next.nextAt > 0) next.nextAt else 0L)
        }
        return Result.success()
    }

    companion object {
        const val KEY_TRIGGER_ID = "triggerId"
    }
}
