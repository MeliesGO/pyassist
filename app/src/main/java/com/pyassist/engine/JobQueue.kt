package com.pyassist.engine

import android.content.Context
import android.util.Log
import com.pyassist.data.LogRepository
import com.pyassist.data.db.JobDao
import com.pyassist.data.db.JobEntity
import com.pyassist.data.db.RunLogDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 任务队列引擎（B3 任务队列与可靠执行 substrate）：ExecutionBus 前置的 Room 排队层。
 * 延迟执行（runAt）/失败退避重试（JobPolicy.backoffDelaySec）/运行窗口（含跨夜）/
 * 并发限额（[MAX_PARALLEL]）/幂等键（同键存活任务不重复入队）/任务链（A 成功→自动入队 B）。
 *
 * 进程纪律：@Singleton 按进程各持一份，调度循环/派发/终态观察只在主进程跑（自有
 * [isMainProcess] 判定，不跨类引用 ExecutionBus 私有）；一切 Room/ExecutionBus 调用在
 * IO 协程，不碰 Python（Python 侧入队/取消/查询经主进程 JobOpsService Messenger 桥）。
 * 终态语义一律走 [JobPolicy]，本类只做 IO。
 */
@Singleton
class JobQueue @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus,
    private val jobDao: JobDao,
    private val runLogDao: RunLogDao,
    private val logRepository: LogRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** tick 互斥：调度循环与 enqueue 后的立即 tick 不会并发派发。 */
    private val tickMutex = Mutex()

    /** 调度唤醒信号（CONFLATED）：入队/终态时投递；空队列停泊的调度循环据此醒来，无任务时零轮询。 */
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    /** jobId → 终态观察协程（RUNNING 期间每 [OBSERVE_INTERVAL_MS] 查一次 run_logs 终态）。 */
    private val observeJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    init {
        // 主进程权威：进程重启后上次残留 RUNNING 任务（:py 已随之消亡）按 RETRY 路径重新排队；
        // :py 进程若实例化本类不得清扫/调度（同 ExecutionBus init 守卫先例）。
        if (isMainProcess()) {
            scope.launch {
                sweepOnStartup()
                schedulerLoop()
            }
        }
    }

    /**
     * 事件驱动调度循环（省电止血）：每拍 tick 后按队列状态决定下一拍——
     * 空队列（无 PENDING 无 RUNNING）停泊等 [wakeSignal]，零唤醒；仅运行中按 30s 安全回收节拍；
     * 有时刻到期任务（可能被运行窗口拦）按 30s 复查窗口；其余睡到最近未来 runAt。
     * 入队/终态投递信号即时唤醒，不再永久 30s 轮询空转。
     */
    private suspend fun schedulerLoop() {
        while (true) {
            runCatching { tick() }.onFailure { Log.w(TAG, "任务队列 tick 失败", it) }
            val pending = jobDao.getByStatus(JobPolicy.ST_PENDING)
            val running = jobDao.countRunning()
            if (pending.isEmpty() && running == 0) {
                wakeSignal.receive()
                continue
            }
            val now = System.currentTimeMillis()
            val delayMs = when {
                pending.isEmpty() -> TICK_INTERVAL_MS
                pending.any { it.runAt <= now } -> TICK_INTERVAL_MS
                else -> (pending.minOf { it.runAt } - now).coerceAtLeast(500L)
            }
            withTimeoutOrNull(delayMs) { wakeSignal.receive() }
        }
    }

    /** 入队（幂等）：idemKey 非空时同键存活（PENDING/RUNNING）任务直接返回既有 id；插入后投递唤醒信号即时调度。 */
    suspend fun enqueue(
        kind: String,
        targetKey: String,
        displayName: String = "",
        extrasJson: String = "",
        delaySec: Long = 0,
        windowStartMin: Int = -1,
        windowEndMin: Int = -1,
        retryMax: Int = 0,
        backoffSec: Long = 60,
        idemKey: String? = null,
        chainJson: String = ""
    ): Long {
        val key = idemKey?.trim()?.ifBlank { null }
        if (key != null) {
            jobDao.getByIdempotency(key)?.let { return it.id }
        }
        val now = System.currentTimeMillis()
        val id = jobDao.insert(
            JobEntity(
                kind = kind, targetKey = targetKey, displayName = displayName,
                extrasJson = extrasJson, status = JobPolicy.ST_PENDING,
                runAt = now + delaySec.coerceAtLeast(0) * 1000,
                windowStartMin = windowStartMin, windowEndMin = windowEndMin,
                retryMax = retryMax, backoffSec = backoffSec,
                idempotencyKey = key, chainJson = chainJson,
                createdAt = now, updatedAt = now
            )
        )
        wakeSignal.trySend(Unit)   // 唤醒调度循环立即 tick（空队列停泊时据此醒来）
        return id
    }

    /** 取消：PENDING→CANCELLED；RUNNING→先停主进程总线执行再置 CANCELLED（终态观察协程见状态即退）。 */
    suspend fun cancel(jobId: Long): Boolean {
        val e = jobDao.getById(jobId) ?: return false
        when (e.status) {
            JobPolicy.ST_PENDING, JobPolicy.ST_RUNNING -> {
                if (e.status == JobPolicy.ST_RUNNING && e.runLogId > 0) {
                    executionBus.stopExecution(e.runLogId)
                }
                jobDao.update(e.copy(status = JobPolicy.ST_CANCELLED, updatedAt = System.currentTimeMillis()))
                return true
            }
            else -> return false
        }
    }

    /** 任务清单（status 空串=全部），JobOpsService 查询桥用。 */
    suspend fun list(status: String): List<JobEntity> =
        if (status.isBlank()) {
            jobDao.getByStatus(JobPolicy.ST_PENDING) + jobDao.getByStatus(JobPolicy.ST_RUNNING) +
                jobDao.getByStatus(JobPolicy.ST_DONE) + jobDao.getByStatus(JobPolicy.ST_FAILED) +
                jobDao.getByStatus(JobPolicy.ST_CANCELLED)
        } else {
            jobDao.getByStatus(status.trim().uppercase())
        }

    /** 主进程启动清扫：残留 RUNNING → 按 onTerminal 的 RETRY 路径重新排队（retryCount+1，超上限置 FAILED「进程重启丢失」）。 */
    private suspend fun sweepOnStartup() {
        jobDao.getByStatus(JobPolicy.ST_RUNNING).forEach { e ->
            when (val d = JobPolicy.onTerminal(LogRepository.STATUS_KILLED, e)) {
                is JobPolicy.Decision.Retry -> jobDao.update(
                    e.copy(
                        status = JobPolicy.ST_PENDING,
                        runAt = System.currentTimeMillis() + d.delaySec * 1000,
                        retryCount = e.retryCount + 1,
                        lastError = "进程重启丢失，自动重排",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                else -> jobDao.update(
                    e.copy(
                        status = JobPolicy.ST_FAILED, lastError = "进程重启丢失",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /** 一拍调度：回收（RUNNING 但 run 已终态/失踪）→ 按并发空位取到期任务派发。 */
    private suspend fun tick() = tickMutex.withLock {
        reclaim()
        val slots = MAX_PARALLEL - jobDao.countRunning()
        if (slots <= 0) return
        val nowMs = System.currentTimeMillis()
        val nowMin = nowMinOfDay()
        // 窗口过滤在 Kotlin 侧（跨夜语义 SQL 表达不值当）；limit 给足再由 MAX_PARALLEL 收口
        val due = jobDao.getDue(nowMs, slots + WINDOW_FILTER_HEADROOM).filter { JobPolicy.isDue(it, nowMs, nowMin) }
        due.take(slots).forEach { dispatch(it) }
    }

    /** 回收：RUNNING 任务的 run_logs 行已终态→按 onTerminal 收尾；行失踪→按 KILLED 处理。 */
    private suspend fun reclaim() {
        jobDao.getByStatus(JobPolicy.ST_RUNNING).forEach { e ->
            if (observeJobs.containsKey(e.id)) return@forEach  // 观察协程在管，不双收尾
            val run = if (e.runLogId > 0) runLogDao.getById(e.runLogId) else null
            when {
                run == null -> handleTerminal(e, LogRepository.STATUS_KILLED, "run_logs 行失踪")
                run.status != LogRepository.STATUS_RUNNING -> handleTerminal(e, run.status, run.status)
            }
        }
    }

    /** 派发一单：script→startExecution（triggerType=JOB）；task→startExecutionWithPath（0L+自定义路径）；派发异常按 FAILED 走 onTerminal（可重试则退避重排）。 */
    private suspend fun dispatch(e: JobEntity) {
        val extras = parseExtras(e.extrasJson)
        try {
            val logId = when (e.kind) {
                "script" -> executionBus.startExecution(e.targetKey.toLong(), TRIGGER_TYPE_JOB, extras)
                else -> executionBus.startExecutionWithPath(
                    0L, e.targetKey, e.displayName.ifBlank { e.targetKey },
                    TRIGGER_TYPE_JOB, extras, timeoutMs = 0
                )
            }
            jobDao.update(
                e.copy(status = JobPolicy.ST_RUNNING, runLogId = logId, updatedAt = System.currentTimeMillis())
            )
            startObservation(e.id)
        } catch (t: Throwable) {
            Log.w(TAG, "任务派发失败 job=${e.id}", t)
            handleTerminal(e, LogRepository.STATUS_FAILED, t.message ?: t.javaClass.simpleName)
        }
    }

    /** 终态观察：每 [OBSERVE_INTERVAL_MS] 查 run_logs 终态→JobPolicy.onTerminal 落库；job 行被外部改态（如取消）即退。 */
    private fun startObservation(jobId: Long) {
        observeJobs[jobId]?.cancel()
        observeJobs[jobId] = scope.launch {
            try {
                while (true) {
                    delay(OBSERVE_INTERVAL_MS)
                    val e = jobDao.getById(jobId) ?: return@launch
                    if (e.status != JobPolicy.ST_RUNNING) return@launch  // 已被取消/回收
                    if (e.runLogId <= 0) return@launch
                    val run = runLogDao.getById(e.runLogId)
                    if (run == null) {
                        handleTerminal(e, LogRepository.STATUS_KILLED, "run_logs 行失踪")
                        return@launch
                    }
                    if (run.status != LogRepository.STATUS_RUNNING) {
                        handleTerminal(e, run.status, run.status)
                        return@launch
                    }
                }
            } finally {
                observeJobs -= jobId
            }
        }
    }

    /** 终态落库（唯一出口）：Retry→PENDING+runAt 退避+retryCount+1；EnqueueChain→解析入队下一棒（链错误记 lastError 仍 DONE）；Done→DONE；Failed→FAILED+lastError。 */
    private suspend fun handleTerminal(e: JobEntity, runStatus: String, lastError: String) {
        val now = System.currentTimeMillis()
        when (val d = JobPolicy.onTerminal(runStatus, e)) {
            is JobPolicy.Decision.Retry -> jobDao.update(
                e.copy(
                    status = JobPolicy.ST_PENDING, runAt = now + d.delaySec * 1000,
                    retryCount = e.retryCount + 1, lastError = lastError, updatedAt = now
                )
            )
            is JobPolicy.Decision.EnqueueChain -> {
                var chainError = ""
                runCatching {
                    val c = JSONObject(d.chainJson)
                    enqueue(
                        kind = c.getString("kind"),
                        targetKey = c.getString("targetKey"),
                        displayName = c.optString("displayName"),
                        extrasJson = c.optString("extrasJson"),
                        delaySec = c.optLong("delaySec", 0)
                    )
                }.onFailure { chainError = it.message ?: it.javaClass.simpleName }
                jobDao.update(
                    e.copy(
                        status = JobPolicy.ST_DONE,
                        lastError = chainError,
                        updatedAt = now
                    )
                )
            }
            JobPolicy.Decision.Done -> jobDao.update(
                e.copy(status = JobPolicy.ST_DONE, lastError = lastError, updatedAt = now)
            )
            JobPolicy.Decision.Failed -> jobDao.update(
                e.copy(status = JobPolicy.ST_FAILED, lastError = lastError, updatedAt = now)
            )
        }
        wakeSignal.trySend(Unit)   // 终态后唤醒调度循环：重排重试/回收空位/空队列停泊
    }

    /** extrasJson（JSON 对象串）→ Map<String,String>；空/非法回落空 map（派发不因此失败）。 */
    private fun parseExtras(extrasJson: String): Map<String, String> {
        if (extrasJson.isBlank()) return emptyMap()
        return runCatching {
            val o = JSONObject(extrasJson)
            val m = mutableMapOf<String, String>()
            o.keys().forEach { k -> m[k] = o.optString(k) }
            m
        }.getOrDefault(emptyMap())
    }

    /** 当前本地时刻的当天分钟数（运行窗口判定用，与 isInWindow 契约一致）。 */
    private fun nowMinOfDay(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    companion object {
        private const val TAG = "JobQueue"

        /** 并发限额：同时在跑的队列任务上限（空位 = MAX_PARALLEL - countRunning）。 */
        const val MAX_PARALLEL = 2

        /** 活跃节拍（ms）：仅运行中/有到期任务被窗口拦时按此复查；空队列停泊零唤醒，未来到期睡到 runAt。 */
        private const val TICK_INTERVAL_MS = 30_000L

        /** 终态观察轮询间隔（ms）。 */
        private const val OBSERVE_INTERVAL_MS = 5_000L

        /** 队列任务在 run_logs 的触发类型（LogTaxonomy 按 scriptId>0 落 script 分类）。 */
        const val TRIGGER_TYPE_JOB = "JOB"

        /** 窗口过滤余量：getDue 多取一些再按 JobPolicy.isDue 过滤（跨夜窗口 SQL 不表达）。 */
        private const val WINDOW_FILTER_HEADROOM = 8

        /** 当前进程名（诊断/守卫用；与 ExecutionBus 同思路，本类自持一份不跨类引用私有）。 */
        private fun currentProc(): String = runCatching {
            android.app.Application.getProcessName()
        }.getOrDefault("?")

        /** 是否主进程（:py 侧实例不清扫不调度）。 */
        private fun isMainProcess(): Boolean {
            val proc = currentProc()
            return proc == "?" || !proc.endsWith(":py")
        }
    }
}
