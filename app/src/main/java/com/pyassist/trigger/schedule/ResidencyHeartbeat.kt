package com.pyassist.trigger.schedule

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.data.TimeMachineStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.timeline.TimeMachineIndexer
import com.pyassist.timeline.TimelineCollector
import com.pyassist.trigger.watch.WatchScheduler
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 常驻心跳（第二刀·排程重构）：把原先四条独立 15min 周期任务（timeline_collect / watch_patrol /
 * watchlist_patrol / timemachine_index）合并成一条对齐的 `residency_heartbeat`——4 次唤醒收口为 1 次，
 * 顺序跑：① 时间线采集（轻，恒跑）② Watch 巡查（Kotlin 轻，恒跑）③〔重活闸〕常驻问答无头 agent
 * （电量不低才跑，bounded deadline 防超 WorkManager 10min 执行上限）④〔重活闸〕时光机 embedding
 * （钉充电才跑，fire-and-forget）。重活闸 [heavyGate] 与零对象冻结判定 [hasWork] 为纯函数 JVM 直测。
 *
 * 零对象冻结：[refresh] 评估四族是否有活（时间线权限/启用 watch 数/启用 watchlist 数/时光机开关），
 * 全无 → cancel 周期任务（不再空转唤醒）；有活 → schedule。re-arm 三路：init 评估一次 + [observeReArm]
 * 反应式收集器（watch/watchlist Room 流，跨进程覆盖 :py agent 建 watch）+ tm 开关/时间线授权各自 UI 写入口
 * 显式 refresh。Foresight/Pursuit 等其余非紧急周期任务在 ProactiveScheduler 侧加电量不低约束。
 */
object ResidencyHeartbeat {

    private const val TAG = "ResidencyHeartbeat"
    private const val WORK_NAME = "residency_heartbeat"

    /** 常驻问答 agent 的最低电量（%）：低于此且未充电 → 本轮跳过（省电/省 token，下次心跳再试）。 */
    const val AGENT_MIN_BATTERY_PCT = 20

    /** 心跳内常驻问答子任务的总预算（ms）：从 worker 起算 6min，给其余子任务 + WorkManager 10min 上限留余量。 */
    const val WATCHLIST_BUDGET_MS = 6 * 60 * 1000L

    /** 旧四条周期任务名（init 一次性 cancel 迁移，避免存量设备双排程）。 */
    private val LEGACY_WORKS = listOf("timeline_collect", "watch_patrol", "watchlist_patrol", "timemachine_index")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 重活闸（纯函数，JVM 直测）：embedding 钉充电；agent 充电或电量 ≥ [AGENT_MIN_BATTERY_PCT]。 */
    data class HeavyGate(val embedding: Boolean, val agent: Boolean)

    fun heavyGate(charging: Boolean, batteryPct: Int): HeavyGate =
        HeavyGate(embedding = charging, agent = charging || batteryPct >= AGENT_MIN_BATTERY_PCT)

    /** 零对象冻结判定（纯函数，JVM 直测）：四族任一有活即需心跳；全无 → 冻结。 */
    fun hasWork(
        timelineActive: Boolean, watchEnabled: Int, watchlistEnabled: Int, timemachineEnabled: Boolean
    ): Boolean = timelineActive || watchEnabled > 0 || watchlistEnabled > 0 || timemachineEnabled

    /** 充电状态（sticky ACTION_BATTERY_CHANGED，照 ConditionChecker.checkCharging 同法）。 */
    internal fun chargingNow(ctx: Context): Boolean {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val s = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    /** 电量百分比（BatteryManager，照 ConditionChecker.checkBatteryLevel 同法；读失败回落 0）。 */
    internal fun batteryPctNow(ctx: Context): Int {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceAtLeast(0)
    }

    fun schedule(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<HeartbeatWorker>(15, TimeUnit.MINUTES).build()
        )
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 评估四族是否有活 → schedule/cancel（init 与写入口共用；挂起查 DAO 计数）。 */
    suspend fun refresh(ctx: Context) {
        val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        val timelineActive = TimelineCollector.usageAccessGranted(ctx) || TimelineCollector.locationGranted(ctx)
        val watchEnabled = ep.watchDao().countEnabled()
        val watchlistEnabled = ep.watchlistDao().countEnabled()
        val tmEnabled = TimeMachineStore.get(ctx).isEnabled()
        val active = hasWork(timelineActive, watchEnabled, watchlistEnabled, tmEnabled)
        if (active) schedule(ctx) else cancel(ctx)
        Log.i(TAG, "心跳${if (active) "排程" else "冻结（零对象）"}：timeline=$timelineActive watch=$watchEnabled watchlist=$watchlistEnabled tm=$tmEnabled")
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）：先 cancel 旧四条迁移，再评估冻结/排程 + 挂反应式 re-arm。 */
    fun init(ctx: Context) {
        if (!isMainProcess()) return
        val wm = WorkManager.getInstance(ctx)
        LEGACY_WORKS.forEach { wm.cancelUniqueWork(it) }
        scope.launch { runCatching { refresh(ctx) }.onFailure { Log.w(TAG, "心跳 refresh 失败", it) } }
        observeReArm(ctx.applicationContext)
    }

    /**
     * 反应式 re-arm（主进程常驻收集器，事件驱动无轮询）：watch/watchlist 启用数任一变化即重评冻结/排程。
     * 走 Room Flow——跨进程失效广播覆盖 :py agent 桥建 watch（watch 创建只在 :py 侧，UI 无创建入口），
     * 照 PyNavHost 未读角标先例（AppModule enableMultiInstanceInvalidation，invalidation 跨进程有效）。
     * distinctUntilChanged 滤掉巡查回写 lastCheckAt 等非启用态变更，避免每轮巡查无谓 re-enqueue。
     * tm 开关/时间线授权不走 Room，由各自 UI 写入口（TimeMachineScreen/TimelineViewModel）显式 refresh。
     */
    private fun observeReArm(appCtx: Context) {
        val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
        scope.launch {
            combine(
                ep.watchDao().observeAll().map { list -> list.count { it.enabled } },
                ep.watchlistDao().observeAll().map { list -> list.count { it.enabled } }
            ) { w, wl -> w to wl }
                .distinctUntilChanged()
                .collect { runCatching { refresh(appCtx) }.onFailure { Log.w(TAG, "反应式 re-arm 失败", it) } }
        }
    }

    /** 是否主进程（:py 侧不排程不挂收集器；照 WatchFileObserver.isMainProcess 同思路自持一份）。 */
    private fun isMainProcess(): Boolean {
        val proc = runCatching { android.app.Application.getProcessName() }.getOrDefault("?")
        return proc == "?" || !proc.endsWith(":py")
    }
}

/**
 * 常驻心跳 Worker：一条 15min 周期任务顺序跑四族子任务（轻活恒跑、重活按 [ResidencyHeartbeat.heavyGate] 闸）。
 * 单项异常不炸整批（runCatching 包裹）；常驻问答按 deadline bounded（防超 WorkManager 10min 上限）。
 * 恒 success（尽力而为，下一轮自然覆盖；不 retry 避免额外唤醒）。
 */
class HeartbeatWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        val start = System.currentTimeMillis()
        // ① 时间线采集（轻，内部自检权限）
        runCatching { TimelineCollector.collectOnce(ctx) }
            .onFailure { Log.w(TAG, "时间线采集失败", it) }
        // ② Watch 巡查（Kotlin 轻，内部无到期项空转 + file observer 对账）
        runCatching { WatchScheduler.patrolOnce(ctx, ep) }
            .onFailure { Log.w(TAG, "Watch 巡查失败", it) }
        // 重活闸：充电/电量决定 embedding 与 agent 是否本轮跑
        val gate = ResidencyHeartbeat.heavyGate(
            ResidencyHeartbeat.chargingNow(ctx), ResidencyHeartbeat.batteryPctNow(ctx)
        )
        // ③ 常驻问答无头 agent（电量不低；bounded deadline，逐项串行，超预算剩余项下次心跳再查）
        if (gate.agent) {
            runCatching { WatchlistScheduler.patrolOnce(ctx, ep, start + ResidencyHeartbeat.WATCHLIST_BUDGET_MS) }
                .onFailure { Log.w(TAG, "常驻问答巡查失败", it) }
        }
        // ④ 时光机 embedding（钉充电；fire-and-forget，内部自检总开关）
        if (gate.embedding) {
            runCatching { TimeMachineIndexer.indexOnce(ctx, ep) }
                .onFailure { Log.w(TAG, "时光机索引发起失败", it) }
        }
        Result.success()
    }

    private companion object {
        private const val TAG = "ResidencyHeartbeat"
    }
}