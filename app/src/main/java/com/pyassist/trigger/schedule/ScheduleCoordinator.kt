package com.pyassist.trigger.schedule

import android.content.Context
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors

/**
 * SCHEDULE 触发器排程协调：按 config.lowPower 选精确闹钟（AlarmScheduler）或省电通道（WorkScheduler），
 * apply 前先清两条通道，供触发器页（保存/开关/删除）与 BootReceiver 复用。
 * 同时维护 triggers.nextRunAt：enabled 且 cron 合法时写下次触发时间，否则清 0（关闭即清 nextRunAt）。
 */
object ScheduleCoordinator {

    /** 应用某 SCHEDULE 触发器的当前状态：先全量取消，enabled 时按配置重新排程并回写 nextRunAt。 */
    suspend fun apply(ctx: Context, trigger: TriggerEntity, calc: NextRunCalculator) {
        cancel(ctx, trigger.id)
        val dao = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
            .triggerDao()
        if (!trigger.enabled || trigger.type != TriggerManager.TYPE_SCHEDULE) {
            dao.updateNextRunAt(trigger.id, 0L)
            return
        }
        val config = ScheduleConfig.parse(trigger.configJson)
        if (config == null) {
            dao.updateNextRunAt(trigger.id, 0L)
            return
        }
        if (config.lowPower) {
            // 省电通道不依赖 cron 预算（服务不可用时也要能排上），eval 仅用于展示下次时间
            WorkScheduler.schedule(ctx, trigger.id)
            val eval = calc.eval(config.cron)
            dao.updateNextRunAt(trigger.id, if (eval.valid && eval.nextAt > 0) eval.nextAt else 0L)
            return
        }
        val eval = calc.eval(config.cron)
        if (eval.valid && eval.nextAt > 0) {
            AlarmScheduler.schedule(ctx, trigger.id, trigger.scriptId, eval.nextAt)
            dao.updateNextRunAt(trigger.id, eval.nextAt)
        } else {
            dao.updateNextRunAt(trigger.id, 0L)
        }
    }

    /** 取消两条通道的排程（PendingIntent 按 requestCode+组件匹配，与 extras 无关）。 */
    fun cancel(ctx: Context, triggerId: Long) {
        AlarmScheduler.cancel(ctx, triggerId)
        WorkScheduler.cancel(ctx, triggerId)
    }
}
