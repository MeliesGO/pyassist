package com.pyassist.trigger.watch

import android.content.Context
import android.util.Log
import com.pyassist.di.AppEntryPoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Watch 运行时巡查逻辑（docs/Watch运行时原语方案.md §3.3）：扫 watches 表到期项（启用且
 * 上次观察+pollMinutes ≤ now），逐项串行：观察器取快照 → WatchEngine 单步裁决（三语义状态机/
 * 冷却配额/动作分发/留痕/回写）。无到期项空转；判定全在主进程 Kotlin（无 Chaquopy 调用）。
 * 事件型资源（notify/file）由 WatchEventRuntime 即评，轮询只是兜底与状态刷新。
 *
 * 第二刀起排程收口到 [com.pyassist.trigger.schedule.ResidencyHeartbeat]（单条对齐心跳），
 * 本 object 只保留巡查逻辑 [patrolOnce] 与纯函数，不再自排周期任务。
 */
object WatchScheduler {

    /** run_logs.triggerType / extras["trigger"] 的来源标记（不落 triggers 表，同 HTTP 先例）。 */
    const val TYPE_WATCH = "WATCH"

    private const val TAG = "WatchRuntime"

    /**
     * 巡查一轮（心跳调用，IO 上下文）：逐项串行（单项异常不炸整批）；配置非法/观察失败只记 evidence 不触发。
     * 收尾顺手 reload file 观察器（agent 在 :py 进程建的 file:// watch，主进程最迟一轮心跳后挂上事件观察）。
     */
    suspend fun patrolOnce(ctx: Context, ep: AppEntryPoint) {
        val dao = ep.watchDao()
        val due = dao.dueItems(System.currentTimeMillis())
        if (due.isNotEmpty()) {
            Log.i(TAG, "Watch 巡查：${due.size} 项到期")
            due.forEach { watch ->
                try {
                    WatchEngine.observeAndApply(ctx, ep, watch)
                } catch (t: Throwable) {
                    Log.w(TAG, "Watch ${watch.id} 异常（不炸整批）", t)
                }
            }
        }
        // file 观察器对账：表里的 file:// watch 与已挂 observer 求差（幂等，无变化时空转）
        WatchFileObserver.reload(ctx)
    }

    /** 本地日期 ISO 串（当日配额记账键）。 */
    internal fun todayIso(now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
}