package com.pyassist.trigger.watch

import android.content.Context
import android.util.Log
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.WatchEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.AgentEventParser
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.schedule.WatchlistScheduler
import com.pyassist.trigger.voice.VoiceWakeService
import kotlinx.coroutines.delay

/**
 * web:// 观察器（Watch 收编常驻问答的巡查通道，docs/Watch运行时原语方案.md §4）：
 * 无头 agent（internal:assistant 哨兵通道）按巡查模板打开页面，末行按 `WATCH:HIT|…/NOCHANGE|…/
 * PENDING|…` 行协议裁决（模板与解析直接复用 WatchlistScheduler 的既有契约）；HIT=条件成立，
 * 交给 WatchEngine 的 evaluateWithCond 走三语义状态机（becomes → 命中沿即通知）。
 * web watch 的巡查意图 = config.semantic_query（缺省用 watch.name）——conditions/semantic
 * 门不参与 web 判定。LLM 未配置直接跳过（同 WatchlistScheduler 口径）。
 */
object WatchWeb {

    private const val TAG = "WatchWeb"

    /** 终态轮询节奏（5s）与单次巡查等待上限（15 分钟；发起超时同额，到点 TIMEOUT 终态自然收口）。 */
    private const val POLL_INTERVAL_MS = 5_000L
    private const val WAIT_TIMEOUT_MS = 15 * 60 * 1000L

    /** LLM 配置判定（照 WatchlistScheduler：ollama 本机后端无需 key；openai 兼容看新旧两个 key 槽）。 */
    fun llmConfigured(ctx: Context): Boolean {
        val prefs = VoiceWakeService.prefs(ctx)
        if (VoiceWakeService.llmProvider(prefs) == VoiceWakeService.LLM_PROVIDER_OLLAMA) return true
        return !prefs.getString(VoiceWakeService.KEY_OPENAI_API_KEY, "").isNullOrBlank() ||
            !prefs.getString(VoiceWakeService.KEY_API_KEY, "").isNullOrBlank()
    }

    /** 巡查判定结果：verdict ∈ hit/nochange/pending + 摘要（作为 evidence 与未满足原因）。 */
    data class Verdict(val verdict: String, val summary: String)

    /**
     * 发起一次巡查（Kotlin→Python：ExecutionBus.startExecutionWithPath → :py 内置助手），
     * 轮询 run_logs 终态后按 WATCH: 行裁决。extras 照 WatchlistScheduler 先例（auto_allow=mid、
     * 不带 chat_post——命中与否由 WatchEngine 裁决后自己处理）。
     */
    suspend fun patrol(ctx: Context, ep: AppEntryPoint, watch: WatchEntity, question: String, url: String): Verdict {
        return try {
            val logId = ep.executionBus().startExecutionWithPath(
                0L, "internal:assistant", "Watch·${watch.name.take(12)}", WatchScheduler.TYPE_WATCH,
                mapOf(
                    TriggerManager.KEY_TRIGGER to "watch",
                    "voice_command" to "Watch 巡查：${watch.name}（$url）",
                    "force_agent" to "1",
                    "skill_name" to "Watch 巡查",
                    "skill_template" to WatchlistScheduler.buildPatrolTemplate(
                        question, url, watch.evidence
                    ),
                    "voice_config" to VoiceWakeService.assistantConfigJson(ctx, silent = true),
                    "auto_allow" to "mid",
                ),
                timeoutMs = WAIT_TIMEOUT_MS,
            )
            val log = awaitTerminal(ep, logId)
            if (log == null || log.status != "SUCCESS") {
                val why = if (log == null) "运行记录失踪" else "运行未成功（${log.status}）"
                Verdict("pending", "巡查失败：$why")
            } else {
                val finalSay = AgentEventParser.extractSay(log.output).orEmpty()
                val parse = WatchlistScheduler.extractVerdict(finalSay)
                    ?: WatchlistScheduler.extractVerdict(log.output)
                when (parse?.verdict) {
                    WatchlistScheduler.Verdict.HIT -> Verdict("hit", parse.summary)
                    WatchlistScheduler.Verdict.NOCHANGE -> Verdict("nochange", parse.summary)
                    WatchlistScheduler.Verdict.PENDING, null ->
                        Verdict("pending", parse?.summary?.let { "暂未判定：$it" } ?: "巡查失败：未输出 WATCH 判定行")
                    else -> Verdict("pending", "巡查失败：未知判定")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Watch ${watch.id} 巡查异常", t)
            Verdict("pending", "巡查失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 轮询 run_logs 至终态（5s 一次，上限 15 分钟）；超时返回当前值（仍 RUNNING 按失败处理）。 */
    private suspend fun awaitTerminal(ep: AppEntryPoint, logId: Long): RunLogEntity? {
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val log = ep.runLogDao().getById(logId)
            if (log == null || log.status != "RUNNING") return log
            delay(POLL_INTERVAL_MS)
        }
        Log.w(TAG, "等待巡查终态超时：logId=$logId")
        return ep.runLogDao().getById(logId)
    }
}
