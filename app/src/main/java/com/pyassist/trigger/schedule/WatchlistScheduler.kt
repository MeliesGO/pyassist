package com.pyassist.trigger.schedule

import android.content.Context
import android.util.Log
import com.pyassist.api.ChatApi
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.WatchlistDao
import com.pyassist.data.db.WatchlistEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.AgentEventParser
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import kotlinx.coroutines.delay

/**
 * 常驻问答巡查逻辑（关注列表/悬而未决的问题）：扫 watchlist 表到期项（启用且 上次巡查+频率 ≤ now），
 * 逐项经 internal:assistant 通道发起无头 agent 判定——agent 用 ubuntu-fetch（静态页）或 ubuntu-playwright
 * （JS 渲染/交互）打开目标页面，末行按协议输出 `WATCH:HIT|… / WATCH:NOCHANGE|… / WATCH:PENDING|…` 判定行；
 * 轮询 run_logs 到终态后裁决：HIT → 记命中并经 ChatApi 主动消息（含通知）推给用户；NOCHANGE/PENDING → 只回写现状摘要。
 * 逐项串行（防 LLM 并发），单项异常不炸整批；extras 不带 chat_post（命中与否由巡查裁决后自己发）。
 *
 * 第二刀起排程收口到 [ResidencyHeartbeat]（单条对齐心跳，电量不低才跑），本 object 只保留巡查逻辑
 * [patrolOnce] 与纯函数。判定行解析/到期判定为纯函数（WatchlistCoreTest 直测）。巡查按 [patrolOnce] 的
 * deadlineMs bounded（逐项 await 不超剩余预算，超预算剩余项下次心跳再查），防超 WorkManager 10min 执行上限。
 */
object WatchlistScheduler {

    private const val TAG = "Watchlist"

    /** 终态轮询节奏（5s）。 */
    private const val POLL_INTERVAL_MS = 5_000L

    // ---- 纯逻辑（JVM 单测直测，见 WatchlistCoreTest）----

    /** 巡查判定三态（`WATCH:` 行协议：命中 / 无变化未满足 / 暂时无法判定）。 */
    enum class Verdict { HIT, NOCHANGE, PENDING }

    /** 判定行解析结果：三态 + 摘要（竖线/空格后的余文，可为空串）。 */
    data class WatchParse(val verdict: Verdict, val summary: String)

    /**
     * 单行判定解析：`WATCH:<三态>|<摘要>`。容忍大小写（watch:hit）、前后空白、无竖线变体
     * （`WATCH:HIT 摘要` / 裸 `WATCH:PENDING`）与全角冒号；非判定行/畸形行（空体、未知三态词）返回 null。
     */
    internal fun parseWatchLine(line: String): WatchParse? {
        val t = line.trim().replace('：', ':')
        if (!t.startsWith("WATCH:", ignoreCase = true)) return null
        val body = t.substring(6).trim()
        if (body.isEmpty()) return null
        val token = body.takeWhile { it != '|' && !it.isWhitespace() }
        val verdict = when (token.uppercase()) {
            "HIT" -> Verdict.HIT
            "NOCHANGE" -> Verdict.NOCHANGE
            "PENDING" -> Verdict.PENDING
            else -> return null
        }
        val summary = body.substring(token.length).trimStart { it == '|' || it.isWhitespace() }
        return WatchParse(verdict, summary)
    }

    /** 从一段文本取最后一条可解析的 WATCH 判定行（协议要求末行输出；宽松取最后一条，前面的分析过程不拦）。 */
    internal fun extractVerdict(text: String): WatchParse? =
        text.lineSequence().mapNotNull { parseWatchLine(it) }.lastOrNull()

    /** 到期判定（与 WatchlistDao.dueItems 的 SQL 同语义：启用且 上次巡查+频率 ≤ now，边界含等号）。 */
    internal fun isDue(enabled: Boolean, lastCheckAt: Long, freqMinutes: Int, now: Long): Boolean =
        enabled && lastCheckAt + freqMinutes * 60_000L <= now

    /**
     * 巡查判定指令模板（skill_template）：带问题原文/目标 URL/上次现状，教 agent 选 fetch 或 playwright
     * 打开页面，并逐字强调末行 `WATCH:` 输出协议（巡查靠它裁决，格式错了按判定失败落证据）。
     */
    internal fun buildPatrolTemplate(question: String, url: String, lastEvidence: String): String {
        val last = lastEvidence.trim()
        val lastBlock = if (last.isNotEmpty())
            "上次现状：$last\n请对照上次现状判断有无实质变化——无实质变化一律 NOCHANGE，不要重复报命中。\n"
        else ""
        return """
【常驻问答巡查】你是网页巡查员。用户在关注一个悬而未决的问题，请打开目标页面，结合页面内容判定：问题的答案是否已出现、或条件是否已满足。

用户问题：$question
目标页面：$url
$lastBlock
巡查方式：
1. 静态页（文章/文档/商品页等）优先用 ubuntu-fetch 服务的 fetch 工具（工具名形如 mcp__ubuntu-fetch__fetch，更轻）；
2. 需要 JS 渲染或交互（点展开/翻页）时用 ubuntu-playwright 服务：先 mcp__ubuntu-playwright__browser_navigate 打开，再 browser_snapshot 取文本快照，按 ref 交互后再取一次快照确认；
3. 页面打不开/要登录/有验证码，或内容不足以判定时，不要硬闯不要猜，按 PENDING 输出。

判定口径：
- 答案已出现或条件已满足 → HIT，证据一句话说清关键事实（数值/价格/时间等）；
- 页面正常但答案未出现、条件未满足、或与上次现状无实质变化 → NOCHANGE，一句话概括当前现状；
- 暂时无法判定（页面异常/需登录/内容缺失）→ PENDING，一句话说明原因。

【输出格式（逐字遵守）】你的最后一行必须是且只能是以下三种之一：
WATCH:HIT|<命中证据一句话>
WATCH:NOCHANGE|<现状一句话（无变化/未满足）>
WATCH:PENDING|<暂时无法判定的原因>
该行必须以 WATCH: 开头、三态词与摘要之间用 | 分隔、单独成行、前后不得有任何其他字符；最后一行之外可正常写你的分析过程。
        """.trimIndent()
    }

    // ---- 巡查执行（心跳调用，IO 上下文）----

    /** LLM 配置判定：ollama 本机后端无需 key；openai 兼容后端看 openai_api_key 或旧版 api_key（内置 MiMo 端点）。 */
    private fun llmConfigured(ctx: Context): Boolean {
        val prefs = VoiceWakeService.prefs(ctx)
        if (VoiceWakeService.llmProvider(prefs) == VoiceWakeService.LLM_PROVIDER_OLLAMA) return true
        return !prefs.getString(VoiceWakeService.KEY_OPENAI_API_KEY, "").isNullOrBlank() ||
            !prefs.getString(VoiceWakeService.KEY_API_KEY, "").isNullOrBlank()
    }

    /**
     * 巡查一轮（bounded）：LLM 未配置 → 跳过；无到期项 → 返回。否则逐项串行巡查，每项 await 预算 =
     * 剩余 deadline（≥30s 下限）；now ≥ deadlineMs 时停止启动新项（剩余项下次心跳再查），防超 WorkManager 上限。
     */
    suspend fun patrolOnce(ctx: Context, ep: AppEntryPoint, deadlineMs: Long) {
        if (!llmConfigured(ctx)) {
            Log.i(TAG, "LLM 未配置（无 API key），常驻问答本轮巡查跳过")
            return
        }
        val dao = ep.watchlistDao()
        val due = dao.dueItems(System.currentTimeMillis())
        if (due.isEmpty()) return
        Log.i(TAG, "常驻问答巡查：${due.size} 项到期")
        for (idx in due.indices) {
            val now = System.currentTimeMillis()
            if (now >= deadlineMs) {
                Log.i(TAG, "常驻问答达本轮预算上限，剩余 ${due.size - idx} 项下次心跳再查")
                break
            }
            val awaitMs = (deadlineMs - now).coerceAtLeast(30_000L)
            try {
                patrolOne(ctx, due[idx], dao, ep, awaitMs)
            } catch (t: Throwable) {
                Log.w(TAG, "巡查项 ${due[idx].id} 异常（不炸整批）", t)
            }
        }
    }

    /**
     * 单项巡查：发起无头 agent 判定（extras 照 RecordGeneralizer 先例；auto_allow=mid 放开
     * fetch/playwright/run_script 免确认，不带 chat_post）→ 等终态（awaitMs 预算）→ 提取判定 → 回写/推送。
     */
    private suspend fun patrolOne(
        ctx: Context, item: WatchlistEntity, dao: WatchlistDao, ep: AppEntryPoint, awaitMs: Long
    ) {
        val logId = ep.executionBus().startExecutionWithPath(
            0L, "internal:assistant", "常驻问答·${item.question.take(12)}", "WATCHLIST",
            mapOf(
                TriggerManager.KEY_TRIGGER to "watchlist",
                "voice_command" to "常驻问答巡查：${item.question}（${item.url}）",
                "force_agent" to "1",
                "skill_name" to "常驻问答",
                "skill_template" to buildPatrolTemplate(item.question, item.url, item.evidence),
                "voice_config" to VoiceWakeService.assistantConfigJson(ctx, silent = true),
                "auto_allow" to "mid"
            ),
            timeoutMs = awaitMs   // 与终态轮询预算同额，超预算 TIMEOUT 终态收口
        )
        val log = awaitTerminal(ep, logId, awaitMs)
        val now = System.currentTimeMillis()
        if (log == null || log.status != "SUCCESS") {
            val why = if (log == null) "运行记录失踪" else "运行未成功（${log.status}）"
            dao.update(item.copy(evidence = "判定失败：$why", lastCheckAt = now))
            Log.w(TAG, "巡查项 ${item.id} $why")
            return
        }
        // 提取判定：extractSay 取最终回答，找最后一行 WATCH: 前缀；最终回答缺失时兜底扫全量输出
        val finalSay = AgentEventParser.extractSay(log.output).orEmpty()
        val parse = extractVerdict(finalSay) ?: extractVerdict(log.output)
        when (parse?.verdict) {
            Verdict.HIT -> {
                dao.update(item.copy(status = "hit", hitAt = now, evidence = parse.summary, lastCheckAt = now))
                ChatApi(ctx).post(
                    "你关注的「${item.question}」有答案了：\n\n${finalSay.ifBlank { parse.summary }}",
                    "常驻问答"
                )
                Log.i(TAG, "巡查项 ${item.id} 命中：${parse.summary}")
            }
            Verdict.NOCHANGE -> {
                dao.update(item.copy(evidence = parse.summary, lastCheckAt = now))
                Log.i(TAG, "巡查项 ${item.id} 无变化：${parse.summary}")
            }
            Verdict.PENDING -> {
                dao.update(item.copy(evidence = "判定失败：${parse.summary.ifBlank { "暂无说明" }}", lastCheckAt = now))
                Log.i(TAG, "巡查项 ${item.id} 暂未判定：${parse.summary}")
            }
            null -> {
                dao.update(item.copy(evidence = "判定失败：未输出 WATCH 判定行", lastCheckAt = now))
                Log.w(TAG, "巡查项 ${item.id} 未输出判定行")
            }
        }
    }

    /** 轮询 run_logs 至终态（5s 一次，上限 timeoutMs）；超时返回当前值（仍 RUNNING 按失败处理），行失踪返回 null。 */
    private suspend fun awaitTerminal(ep: AppEntryPoint, logId: Long, timeoutMs: Long): RunLogEntity? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val log = ep.runLogDao().getById(logId)
            if (log == null || log.status != "RUNNING") return log
            delay(POLL_INTERVAL_MS)
        }
        Log.w(TAG, "等待终态超时：logId=$logId")
        return ep.runLogDao().getById(logId)
    }
}