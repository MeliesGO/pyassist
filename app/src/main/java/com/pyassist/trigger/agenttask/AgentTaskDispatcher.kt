package com.pyassist.trigger.agenttask

import android.content.Context
import android.util.Log
import com.pyassist.data.LogRepository
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * 实时 agent 任务分发器（A4）：触发器 configJson 带 skill_template 时，事件到达走
 * internal:assistant 静默 agent 通道（而不是跑脚本）——通知/系统事件/PyBus/定时四类分发点共用。
 *
 * 与 AlarmReceiver 的「skill 定时」同一 extras 契约（force_agent/skill_name/skill_template/
 * skill_tools/voice_command/voice_config）；新增两处实时化保护：
 * ① 冷却闸 v2（终态落闸）：发起时只记运行中标记 `run_<triggerId>`=logId，不写冷却；事件来时
 *    按 run_logs 终态判定——未终态 → 跳过但不落闸（真实事件不被冤枉）；已终态才进入冷却判定，
 *    冷却从终态（finishedAt）起算：成功 [COOLDOWN_MS]，失败按连败指数退避
 *    （[failureBackoffMs]：60s→120s→240s…封顶 [FAILURE_BACKOFF_CAP_MS]，成功清零），
 *    端点持续故障时同一触发器最多半小时一次而非每分钟烧钱。日志被清理/异常 RUNNING 超 [STALE_RUNNING_MS] → 闸失效放行。
 * ② 缺省工具白名单 [DEFAULT_TOOLS]（configJson 未带 skill_tools 时）：只读查询 + 记忆写入 +
 *    notify + 提建议，不碰执行面。
 * 自处理纪律由创建侧（AgentApi.createAgentTrigger）写进 skill_template：agent 先自行判断
 * 值不值得处理，不值得首轮即结束（零工具调用）。
 */
object AgentTaskDispatcher {

    private const val TAG = "AgentTask"
    private const val PREFS = "agent_task_prefs"

    /** 同一触发器两次实时 agent 运行的最小间隔（成功终态起算 5 分钟）。 */
    const val COOLDOWN_MS = 300_000L

    /** 失败终态（FAILED/KILLED/TIMEOUT）的基础短冷却（1 分钟）：秒败不冤封真实事件 5 分钟。
     *  连败按 [failureBackoffMs] 指数退避（60s→120s→240s…封顶 [FAILURE_BACKOFF_CAP_MS]），
     *  端点持续故障时不再每事件烧 token；成功一次即清零连败。 */
    const val FAILURE_COOLDOWN_MS = 60_000L

    /** 失败退避封顶（30 分钟）：端点长时间故障时同一触发器最多半小时一次，而非每分钟一次。 */
    const val FAILURE_BACKOFF_CAP_MS = 30 * 60 * 1000L

    /** 运行中标记的兜底天花板（任务超时 10 分钟 + 5 分钟余量）：超时仍未终态视为异常 RUNNING，
     *  闸失效放行（正常路径 ExecutionBus 超时计时与重启兜底置 KILLED 已覆盖，此为双保险）。 */
    const val STALE_RUNNING_MS = 15 * 60 * 1000L

    /** 缺省工具白名单：只读 + 记忆 + 播报 + 建议（实时场景保守为先）。 */
    val DEFAULT_TOOLS = listOf(
        "think", "update_plan", "get_time", "device_status",
        "query_data", "data_stats", "list_data_spaces",
        "memory_search", "memory_save", "vdb_search", "vdb_scan", "vdb_save",
        "notify", "submit_proposal"
    )

    /** fire() 的结果（三态跳过语义区分，调用方据此记 TriggerLog）。 */
    sealed interface FireResult {
        /** 已发起，logId 为新运行日志 id。 */
        data class Fired(val logId: Long) : FireResult

        /** 上一次运行已终态且冷却窗口内：remainingMs 剩余；windowMs 生效窗口（成功 300s/失败 60s）。 */
        data class SkippedCooldown(val remainingMs: Long, val windowMs: Long) : FireResult

        /** 上一次运行未终态：跳过但不写冷却。 */
        data class SkippedRunning(val runningLogId: Long) : FireResult

        /** 非 agent 任务（调用方均已 isAgentTask 预检，防御分支）。 */
        data object NotAgentTask : FireResult
    }

    /** 闸口判定三态（纯逻辑，JVM 直测）。 */
    enum class GateDecision { ALLOW, COOLDOWN, RUNNING }

    /** 闸口评估结果；clearMarker=true 表示运行中标记已消费/失效（ALLOW 路径随即被新标记覆盖）。
     *  observedLogId/observedStatus：本次评估观察到的终态日志（运行中/失踪/旧键路径为 0/null），供连败记账。 */
    data class GateResult(
        val decision: GateDecision,
        val remainingMs: Long = 0L,
        val windowMs: Long = 0L,
        val clearMarker: Boolean = false,
        val observedLogId: Long = 0L,
        val observedStatus: String? = null
    )

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 触发器是否 agent 任务（configJson 带 skill_template；与 skill 定时同一约定）。 */
    fun isAgentTask(trigger: TriggerEntity): Boolean = skillTemplateOf(trigger).isNotEmpty()

    /** 读 skill_template（configJson 非法按无降级）。 */
    fun skillTemplateOf(trigger: TriggerEntity): String = runCatching {
        JSONObject(trigger.configJson).optString("skill_template").trim()
    }.getOrDefault("")

    /** 冷却判定（纯函数，JVM 直测）：base>0 且距 now 不足 cooldownMs → 冷却中。 */
    fun cooledDown(base: Long, now: Long, cooldownMs: Long = COOLDOWN_MS): Boolean =
        base > 0 && now - base < cooldownMs

    /** 失败指数退避窗口（纯函数）：连败 streak 次 → base×2^(streak-1)，封顶 [FAILURE_BACKOFF_CAP_MS]；
     *  streak≤1 取基础 [FAILURE_COOLDOWN_MS]。成功清零连败后回到基础窗口。 */
    fun failureBackoffMs(streak: Int): Long {
        if (streak <= 1) return FAILURE_COOLDOWN_MS
        val exp = (streak - 1).coerceAtMost(30)
        return (FAILURE_COOLDOWN_MS * (1L shl exp)).coerceAtMost(FAILURE_BACKOFF_CAP_MS)
    }

    /** 连败记账结果：streak 新连败数、acct 已记账终态 logId、changed 是否需要落盘。 */
    data class StreakUpdate(val streak: Int, val acct: Long, val changed: Boolean)

    /** 终态连败记账（纯函数）：每个终态 logId 只记一次（acct 去重）；成功清零、失败 +1。
     *  observedLogId≤0（运行中/日志失踪/旧键路径）不记账。 */
    fun accountStreak(prevStreak: Int, prevAcct: Long, observedLogId: Long, observedStatus: String?): StreakUpdate {
        if (observedLogId <= 0 || observedLogId == prevAcct) return StreakUpdate(prevStreak, prevAcct, false)
        val s = if (observedStatus == LogRepository.STATUS_SUCCESS) 0 else prevStreak + 1
        return StreakUpdate(s, observedLogId, true)
    }

    /** 冷却窗口用的连败数（纯函数）：本标记终态已记账 → 用已存 streak（窗口稳定不漂移）；
     *  尚未记账 →  anticipated streak+1（首次观察到该终态时按下一档退避封窗）。 */
    fun windowStreakFor(streak: Int, acct: Long, marker: Long): Int =
        if (marker > 0 && marker == acct) streak else streak + 1

    /**
     * 终态落闸（纯函数，JVM 直测）：成功走 successCooldownMs，失败终态走 failureCooldownMs，
     * 均从 finishedAt（缺省回落 startedAt）起算；两个时间戳都缺 → 无法起算，放行。
     */
    fun gateForTerminal(
        status: String, startedAt: Long, finishedAt: Long, now: Long,
        successCooldownMs: Long = COOLDOWN_MS, failureCooldownMs: Long = FAILURE_COOLDOWN_MS
    ): GateResult {
        val base = if (finishedAt > 0) finishedAt else startedAt
        if (base <= 0) return GateResult(GateDecision.ALLOW, clearMarker = true)
        val window = if (status == LogRepository.STATUS_SUCCESS) successCooldownMs else failureCooldownMs
        return if (cooledDown(base, now, window)) {
            GateResult(GateDecision.COOLDOWN, remainingMs = window - (now - base), windowMs = window)
        } else {
            GateResult(GateDecision.ALLOW, windowMs = window, clearMarker = true)
        }
    }

    /**
     * 闸口评估（挂起查一次终态；logLoader 抽象便于 JVM 单测 mock DAO）：
     * - 无运行中标记 → 只兼容旧版 `last_*` 发起落闸键（升级后最多再封一个窗口）；
     * - 标记 logId 的日志已被清理 → 闸失效放行；
     * - RUNNING 且未超 [STALE_RUNNING_MS] → RUNNING（跳过不落闸）；异常超时 RUNNING → 放行；
     * - 其余终态 → [gateForTerminal]。
     */
    suspend fun evaluateGate(
        markerLogId: Long, legacyLast: Long, now: Long,
        failureCooldownMs: Long = FAILURE_COOLDOWN_MS,
        logLoader: suspend (Long) -> RunLogEntity?
    ): GateResult {
        if (markerLogId <= 0) {
            return if (cooledDown(legacyLast, now)) {
                GateResult(
                    GateDecision.COOLDOWN,
                    remainingMs = COOLDOWN_MS - (now - legacyLast),
                    windowMs = COOLDOWN_MS
                )
            } else {
                GateResult(GateDecision.ALLOW)
            }
        }
        val log = logLoader(markerLogId)
            ?: return GateResult(GateDecision.ALLOW, clearMarker = true)
        return when {
            log.status == LogRepository.STATUS_RUNNING ->
                if (now - log.startedAt <= STALE_RUNNING_MS) GateResult(GateDecision.RUNNING)
                else GateResult(GateDecision.ALLOW, clearMarker = true)
            else -> gateForTerminal(
                log.status, log.startedAt, log.finishedAt, now, failureCooldownMs = failureCooldownMs
            ).copy(observedLogId = markerLogId, observedStatus = log.status)
        }
    }

    /** fire() 未放行时按结果记 TriggerLog（冷却中/运行中区分文案）；Fired/NotAgentTask 不记。 */
    suspend fun logSkip(ctx: Context, triggerId: Long, result: FireResult) {
        when (result) {
            is FireResult.SkippedCooldown -> TriggerLogRecorder.log(
                ctx, triggerId, fired = false, reason = "实时任务冷却中",
                detail = "冷却剩余 ${result.remainingMs / 1000}s（窗口 ${result.windowMs / 1000}s，终态起算）"
            )
            is FireResult.SkippedRunning -> TriggerLogRecorder.log(
                ctx, triggerId, fired = false, reason = "上一任务运行中",
                detail = "logId=${result.runningLogId} 未终态，本次跳过且不写冷却"
            )
            else -> Unit
        }
    }

    /** 闸口 check-and-set 互斥（同触发器并发事件只放行一次；v1 发起落闸同款竞态，v2 顺手收掉）。 */
    private val fireMutex = Mutex()

    /**
     * 发起一次实时 agent 运行。返回 [FireResult]（调用方用 [logSkip] 记 TriggerLog 跳过原因）。
     * voice_command 携带触发上下文（类型 + extras 摘要），agent 据此自行判断是否处理。
     * 发起成功只写运行中标记 `run_<triggerId>`=logId，冷却等终态到达后才生效（见 [evaluateGate]）。
     */
    suspend fun fire(
        ctx: Context, trigger: TriggerEntity, triggerType: String, extras: Map<String, String>
    ): FireResult {
        val template = skillTemplateOf(trigger)
        if (template.isEmpty()) return FireResult.NotAgentTask
        val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        return fireMutex.withLock {
            val p = prefs(ctx)
            val markerKey = "run_${trigger.id}"
            val failKey = "fail_${trigger.id}"
            val acctKey = "acct_${trigger.id}"
            val marker = p.getLong(markerKey, 0L)
            val streak = p.getInt(failKey, 0)
            val acct = p.getLong(acctKey, 0L)
            val gate = evaluateGate(
                marker,
                p.getLong("last_${trigger.id}", 0L),
                System.currentTimeMillis(),
                failureCooldownMs = failureBackoffMs(windowStreakFor(streak, acct, marker))
            ) { logId -> ep.runLogDao().getById(logId) }
            // 终态连败记账（每个终态 logId 只记一次）：成功清零、失败 +1，驱动下次指数退避窗口
            val upd = accountStreak(streak, acct, gate.observedLogId, gate.observedStatus)
            if (upd.changed) {
                p.edit().putInt(failKey, upd.streak).putLong(acctKey, upd.acct).apply()
            }
            when (gate.decision) {
                GateDecision.RUNNING -> {
                    Log.i(TAG, "上一实时任务运行中，跳过不落闸 triggerId=${trigger.id}")
                    return@withLock FireResult.SkippedRunning(p.getLong(markerKey, 0L))
                }
                GateDecision.COOLDOWN -> {
                    Log.i(TAG, "实时任务冷却中（终态起算），跳过 triggerId=${trigger.id}")
                    return@withLock FireResult.SkippedCooldown(gate.remainingMs, gate.windowMs)
                }
                GateDecision.ALLOW -> Unit
            }
            val cfg = runCatching { JSONObject(trigger.configJson) }.getOrNull() ?: JSONObject()
            val skillName = cfg.optString("skill_name").ifBlank { "实时任务" }
            val skillTools = cfg.optString("skill_tools").ifBlank { JSONArray(DEFAULT_TOOLS).toString() }
            val contextLines = extras.entries
                .filter { it.key.length < 40 }
                .take(12)
                .joinToString("\n") { "- ${it.key} = ${it.value.take(120)}" }
            val assistantExtras = extras.toMutableMap().apply {
                put("force_agent", "1")
                put("skill_name", skillName)
                put("skill_template", template)
                put("skill_tools", skillTools)
                put("voice_command", "【实时触发 · $triggerType】\n上下文：\n$contextLines")
                put("voice_config", VoiceWakeService.assistantConfigJson(ctx, silent = true))
            }
            val logId = ep.executionBus().startExecutionWithPath(
                0L, "internal:assistant", "实时任务·$skillName", triggerType, assistantExtras,
                timeoutMs = 10 * 60 * 1000L
            )
            // 终态落闸 v2：只挂运行中标记；旧版 `last_*` 发起落闸键一次性退役
            p.edit().putLong(markerKey, logId).remove("last_${trigger.id}").apply()
            Log.i(TAG, "实时任务已发起 triggerId=${trigger.id} logId=$logId")
            FireResult.Fired(logId)
        }
    }
}
