package com.pyassist.timeline

import android.content.Context
import android.util.Log
import com.pyassist.data.TimeMachineStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager

/**
 * 个人时光机索引逻辑：经 internal:timemachine 通道跑 pyext.timemachine——把 dspace「screen」空间
 * （PyAccessibilityService 采集的屏幕可见文本）的新行索引进语义空间，留存裁剪同路（天数读 TimeMachineStore）。
 *
 * 第二刀起排程收口到 [com.pyassist.trigger.schedule.ResidencyHeartbeat]（单条对齐心跳，embedding 钉充电才跑），
 * 本 object 只保留发起逻辑 [indexOnce]，不再自排周期任务。总开关自检仍在 indexOnce 内（关时直接返回）。
 */
object TimeMachineIndexer {

    /**
     * 发起一轮索引（心跳调用，IO 上下文）：总开关关 → 直接返回；开 → 照 internal:vdbrebuild 发起路径
     * （executionBus.startExecutionWithPath），extras 带留存天数，5 分钟超时。发起即返回（不等执行终态），
     * 索引进展看运行日志。
     */
    suspend fun indexOnce(ctx: Context, ep: AppEntryPoint) {
        val store = TimeMachineStore.get(ctx)
        if (!store.isEnabled()) return
        ep.executionBus().startExecutionWithPath(
            0L, "internal:timemachine", "时光机索引", "TIMEMACHINE",
            mapOf(
                TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                "retention_days" to store.retentionDays().toString()
            ),
            timeoutMs = 300_000   // 5 分钟（一轮索引量级小，预算照 internal:memdistill）
        )
        Log.i("TimeMachine", "时光机索引已发起")
    }
}