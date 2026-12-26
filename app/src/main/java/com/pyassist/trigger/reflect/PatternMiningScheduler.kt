package com.pyassist.trigger.reflect

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 主动闭环·行为模式挖掘调度（每晚一次）：无头 agent 分析时光机/时间线数据里的重复规律
 * （高频时段/固定场景/重复行为），把可自动化的发现经 submit_proposal 投进建议收件箱——
 * 机主在 AI 页点「采纳」即由 agent 建成真实自动化（触发器/智能任务）。完成时经
 * chat_post=1 把发现摘要主动写进聊天页（P1 主动消息通道），闭环：它自己想到 → 你一键采纳。
 * 排程/登记照 ReflectionScheduler（对齐每天固定时刻的 24h 周期任务）。
 */
object PatternMiningScheduler {

    private const val WORK_NAME = "pattern_mining"
    private const val PREFS = "pyassist_prefs"
    private const val KEY_ENABLED = "pattern_mining_enabled"
    private const val KEY_HOUR = "pattern_mining_hour"

    /** 挖掘指令模板（skill_template）：数据源用法 + 模式口径 + 去重纪律 + 产出协议。 */
    internal val PROMPT = """
【行为模式挖掘】你是机主的数字生活分析师。目标：从机主最近 7 天的行为数据里找出"重复出现的规律"，把值得自动化的发现变成建议。

可用数据（用 query_data 按时间窗分段读，别一次全拉）：
- timeline 空间：App 使用会话（type=app，前台/后台配对）与位置轨迹（type=loc）——看"什么时间常开什么 App、常在哪儿"
- screen 空间：时光机屏幕文本（type=screen 或按 pkg 过滤）——看"在那些 App 里实际看什么内容"
- notify 空间：通知镜像——看"什么消息高频打扰"
语义回忆可用 timemachine_search 辅助定位具体内容。

挖掘口径（全部满足才算模式）：
1. 近 7 天重复 ≥3 次（或每个工作日/每天稳定出现）；
2. 有明确的时间/地点/前后文规律（不是随机行为）；
3. 能落成真实自动化：定时推送/到点执行脚本/条件提醒/定时整理——落不了的洞察不提。

去重纪律（重要，别烦机主）：
- 先 list_triggers 看现有触发器、再用 memory_search 搜「模式挖掘」看你以前提过什么——已存在/已提过的方向不提；
- 本轮提出的方向用 memory_save 记一条（kind=pattern，正文带「模式挖掘」与方向名），下周对照不提重。

产出：
1. submit_proposal 提交 ≤3 条建议（title=一句话模式，detail=数据依据（出现频次/时段），task=具体可执行的自动化指令——机主点采纳后你会收到 task 当指令执行，所以 task 要写成完整指令，如「创建智能任务：每天 8:00 整理昨天的错题并推送」）；
2. 最终回答 = 给机主看的一段发现摘要（≤200 字，先说发现了几个模式，再逐条一句话；没有值得提的就如实说「本周暂无新发现」加一句事实——这段会被主动推到聊天页）。
    """.trimIndent()

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    /** 挖掘时刻（小时，0-23；默认 22 点，避开 21 点反思时段）。 */
    fun hour(ctx: Context): Int = prefs(ctx).getInt(KEY_HOUR, 22).coerceIn(0, 23)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    /** 对齐每天 hour:30 排 24h 周期任务（半点错峰整点任务群）；重复登记 UPDATE 保留既有周期。 */
    fun schedule(ctx: Context) {
        val hour = hour(ctx)
        val now = Calendar.getInstance()
        val next = (Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }).timeInMillis
        val request = PeriodicWorkRequestBuilder<PatternMiningWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(next - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        Log.i(TAG, "行为模式挖掘已排程：对齐每天 $hour:30（next=$next）")
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用，照 ReflectionScheduler.init）。 */
    fun init(ctx: Context) {
        if (isEnabled(ctx)) schedule(ctx)
    }

    /** 立即挖一轮（手动/测试入口：一次性任务，不影响每晚周期排程）。 */
    fun runNow(ctx: Context) {
        WorkManager.getInstance(ctx).enqueue(
            androidx.work.OneTimeWorkRequestBuilder<PatternMiningWorker>().build()
        )
        Log.i(TAG, "行为模式挖掘：手动发起一轮")
    }

    const val TAG = "PatternMining"
}

/**
 * 模式挖掘 Worker：组装静默 agent extras（fire-and-forget）→ internal:assistant 通道执行。
 * 完成时 assistant 收尾按 chat_post=1 把发现摘要写进聊天页（来源「模式挖掘」），无需本 Worker 等待。
 */
class PatternMiningWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            // 与反思同一份引擎配置（只传 silent 会回落失效缺省端点——无头红线）
            val extras = mapOf(
                TriggerManager.KEY_TRIGGER to "pattern_mining",
                "voice_command" to "分析我最近的行为数据，找出可以自动化的规律",
                "force_agent" to "1",
                "skill_name" to "模式挖掘",
                // 提议准确率回路（主线 A3）：历史采纳/忽略战绩注入挖掘指令——越被忽略越收紧门槛、
                // 越被采纳越敢提，被拒过的方向不重复提
                "skill_template" to PatternMiningScheduler.PROMPT + proposalStatsBlock(ep),
                "voice_config" to VoiceWakeService.assistantConfigJson(applicationContext, silent = true),
                // 挖掘只需只读面+提议（query_data/timemachine_search/memory/list_triggers/submit_proposal
                // 全 low）；mid 预授权兜底它顺手试跑验证脚本——high 仍每次确认
                "auto_allow" to "mid",
                // 完成时把发现摘要写进 AI 页（P1 主动消息）；夜间日报属性——静默进聊天页只亮角标，
                // 不弹悬浮通知（A4 主动消息分级；命中类如常驻问答仍走高优）
                "chat_post" to "1",
                "chat_silent" to "1"
            )
            ep.executionBus().startExecutionWithPath(
                0L, "internal:assistant", "行为模式挖掘", "PATTERN_MINING", extras,
                timeoutMs = 20 * 60 * 1000L  // 数据面大：与录制泛化同额（默认 5 分钟不够）
            )
            Log.i(PatternMiningScheduler.TAG, "行为模式挖掘已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w(PatternMiningScheduler.TAG, "行为模式挖掘发起失败", t)
            Result.retry()
        }
    }

    /** 提议战绩块（A3）：采纳/忽略计数 + 最近 5 条提议标题，拼进挖掘指令末尾；查库失败静默返回空串。 */
    private suspend fun proposalStatsBlock(ep: AppEntryPoint): String = try {
        val counts = ep.proposalDao().countByStatus().associate { it.status to it.cnt }
        val accepted = counts[1] ?: 0
        val ignored = counts[2] ?: 0
        val recent = ep.proposalDao().recentTitles(5)
        if (accepted == 0 && ignored == 0 && recent.isEmpty()) ""
        else buildString {
            append("\n\n【历史战绩】此前你的提议被采纳 ").append(accepted).append(" 条、被忽略 ").append(ignored).append(" 条。")
            if (ignored > accepted) append("被忽略偏多——本轮提高门槛，只提真正高频高价值的。")
            if (recent.isNotEmpty()) append("\n最近已提过的方向（不得重复提）：").append(recent.joinToString("；"))
        }
    } catch (t: Throwable) {
        Log.w(PatternMiningScheduler.TAG, "提议战绩查询失败（本轮不带战绩块）", t)
        ""
    }
}
