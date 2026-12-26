package com.pyassist.trigger.reflect

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.data.LlamaCppCore
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 每日反思调度器（A+B Phase 3）：每天固定时刻把「反思指令」经 internal:assistant 通道送
 * 静默 agent——读数据空间（runs/notify/triggers）总结健康度、修复低危失败、把值得做的
 * 事情经 submit_proposal 提交建议收件箱。复用语音助手既有执行链（确认分级/skill 白名单全继承）。
 * N3 目标自治闭环的晚间入口：对照 goals.json 白天备注复盘各目标、goal_update 钉明日第一步，
 * 与 GoalScheduler（晨，计划+晨间实事+白天排程）闭环成完整日循环。
 *
 * 排程：WorkManager 唯一周期任务（24h，对齐每日 hour 点；UPDATE 重复登记不重置），
 * 进程被杀/重启自动恢复，无需开机接收器。开关与时刻存 prefs，默认开、21:00。
 */
object ReflectionScheduler {

    private const val TAG = "Reflection"
    private const val WORK_NAME = "reflection_daily"
    private const val PREFS = "reflection_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOUR = "hour"

    /** 反思白名单：读事实底座（原始行/向量库/记忆）+ 低危修复 + 写报告/提建议 + 目标复盘写面。
     *  P2-11 自主面回收闸：不再含 create_trigger（白名单=预授权免确认，无头建触发器=自繁殖）——
     *  想建/改触发器一律 submit_proposal 走机主批复（建议收件箱）。
     *  S2b：update_profile = 常驻用户画像蒸馏写入口（profile.py，≤800 字三段式），白名单放行免确认弹窗。
     *  S4：follow_up = 回访断链修复写入口（companion.add_followup，承诺/悬而未决 → 几天后回访），白名单放行免确认弹窗。
     *  N3：goal_update/goal_archive = 晚间目标复盘写面（对照白天备注调计划/钉明日第一步）；
     *  刻意不含 job_*（晚间只复盘不排队——自繁殖链总量闸：排队权限仅晨间 GoalScheduler 入口持有）。 */
    val REFLECT_TOOLS = listOf(
        "list_data_spaces", "query_data", "data_stats",
        "list_scripts", "get_script", "create_script", "update_script", "run_script", "ensure_imports",
        "list_triggers",
        "memory_search", "memory_save", "vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save",
        "goal_list", "goal_update", "goal_archive",
        "experiment_list", "experiment_create", "experiment_activate",
        "submit_proposal", "think", "update_plan", "update_profile", "follow_up"
    )

    /** 反思指令（Worker 静默跑与聊天页「立即反思」共用一份；主动智能 A2：目标导向）。
     *  事实底座：query_data 直查 dspace 原始行（runs/notify/triggers/actions）+ vdb_list_spaces 知识库规模——
     *  观察蒸馏子系统（A1）已删除（S1a：归档条目零消费者），原 query_data 退路扶正为正路。 */
    fun prompt(): String = """
【每日反思】请做一次目标导向的每日反思。事实底座靠自己查，按这个顺序来：
1. 读事实：query_data 直查原始行汇总今天——runs（-24h：运行成败/失败焦点）、notify（-24h：来源集中度/高频标题信号）、triggers（-7d：触发命中）、actions（-24h：你的写类动作留痕）；再 vdb_list_spaces 扫一眼知识库规模
2. 对目标：memory_search 检索机主的目标/偏好/进行中的事项（如备考），把今晚的发现往这些目标上靠
3. 做四件事：
   a. 修故障：对失败焦点脚本（get_script 先读代码），原因明确且低危的直接 update_script 修复并 run_script 验证；修不好如实记录
   b. 找机会：结合高频通知信号、闲置触发器（list_triggers 对照 triggers 命中）、机主目标，值得机主决定的用 submit_proposal 提交（title 一句话 / detail 写依据 / task 写成采纳后可直接执行的自然语言指令），最多 3 条，宁缺毋滥
   c. 对目标复盘：goal_list 读全部活跃目标（每步含验收标准 acceptance、证据 evidence、卡点 blocker、next_action，以及细分任务 tasks——每项任务有自己的状态/验收标准/证据/卡点/截止 due；白天的「目标日推进」任务会把验收证据写回步骤或 tasks 任务），对照 steps[].evidence、tasks[].evidence 与今天的 actions 留痕判断每个目标今天有没有实事进展（按证据说话，不只看备注）；有证据推进的更新步骤或 task_index 任务状态并用 goal_update 把下一步钉准（next_action 写「明日第一步」）；步骤或任务验收标准缺失/不可验证的补 acceptance；粗颗粒步骤（没有 tasks 或只有多日区间）重排/拆成更细颗粒度 tasks：每项 1 天内可完成、有可验证验收标准与 due 截止日期；推进不动或没证据的目标不要写空泛安慰备注——用 goal_update 标 blocker 写清缺什么/卡在哪（任务级配 step_index+task_index），能重排就重排 steps/tasks 并给每项补验收标准，连续多天推进不动的用 submit_proposal 建议机主归档或调整
   d. 写报告：把今晚结论用 vdb_save(space="agent", kind="reflection") 写入 agent 空间（正文开头带日期如「反思 09-09」）——内容=健康度一句话 + 今天你替机主做了什么（对着 actions 留痕说，没有就写无）+ 修了什么 + 建议摘要 + 各活跃目标今日证据/卡点/明日第一步一览；机主随时会问「昨晚反思了什么」，这份报告就是答案
   e. 更画像：根据今天的记忆与互动，调 update_profile 更新常驻用户画像（只更新画像正文，≤800 字，三段式：TA 是谁 / TA 在意什么 / 相处要点）——写失败不阻塞，画像维持旧版下次再更
   f. 记回访：回顾今天的会话/任务，有用户承诺或悬而未决的问题则调 follow_up 记录（≤2 条；promise=用户说再想想/改天弄、task=交付后待确认、question=问过没结论）——同一件事已在队列会只延后，不会重复
规则：
- 禁止调用 notify 等打扰性工具；禁止高危动作；修脚本前先看代码再动手
- 想建/改触发器一律 submit_proposal 交机主批复，本通道不能直接建
- 复盘判定要有据：说某目标「有/无进展」必须能对着 steps[].evidence、tasks[].evidence、目标备注或 actions 留痕说出口，无证据不算进展；晚上不要凭备注判定任务完成，按 task_index 证据核对
- 报告务实简短（≤300 字），有一说一；今天没什么值得说的就写「今日平稳」加一句事实
- 结尾用一两句话总结今日系统健康度
    """.trimIndent()

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    /** 反思时刻（小时，0-23）。 */
    fun hour(ctx: Context): Int = prefs(ctx).getInt(KEY_HOUR, 21).coerceIn(0, 23)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    /** 对齐每天 hour 点（默认 21:00）排 24h 周期任务；重复登记 UPDATE 保留既有周期。 */
    fun schedule(ctx: Context) {
        val hour = hour(ctx)
        val now = Calendar.getInstance()
        val next = (Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }).timeInMillis
        val request = PeriodicWorkRequestBuilder<ReflectionWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(next - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        Log.i(TAG, "每日反思已排程：对齐每天 $hour 点（next=$next）")
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用）。 */
    fun init(ctx: Context) {
        if (isEnabled(ctx)) schedule(ctx)
    }
}

/**
 * 每日反思 Worker：组装静默 agent extras（白名单限反思工具）→ internal:assistant 通道执行。
 * 结果不播报不通知（silent）；产出物 = 数据空间的修复动作 + 收件箱建议，由机主主动查看。
 */
class ReflectionWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            // 机内 agent 引擎配置（与语音助手/MCP run_task 同一份 voice_wake prefs）——
            // 只传 silent 会回落内置 MiMo 缺省端点（已 401 失效），反思每晚必败
            var voiceConfig = VoiceWakeService.assistantConfigJson(applicationContext, silent = true)
            // 算力路由：reflection=local_big → 夜间切本地大档（ensureServer 幂等；失败回落云端配置）
            if (com.pyassist.data.ModelRoutingConfig.tierFor(applicationContext, "reflection") == "local_big") {
                val lm = ep.llamaCppManager()
                val ok = runCatching { lm.ensureServer() }.getOrDefault(false)
                if (ok) {
                    val cur = lm.currentModel()?.removeSuffix(".gguf") ?: ""
                    if (cur.isNotEmpty()) {
                        voiceConfig = JSONObject(voiceConfig)
                            .put("llm_provider", "openai")
                            .put("openai_base_url", LlamaCppCore.OPENAI_BASE_URL)
                            .put("openai_model", cur)
                            .put("openai_api_key", "")
                            .toString()
                        Log.i("Reflection", "夜间反思已切本地大档：$cur")
                    }
                }
            }
            val extras = mapOf(
                TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                "voice_command" to ReflectionScheduler.prompt(),
                "force_agent" to "1",
                "skill_name" to "每日反思",
                "skill_tools" to JSONArray(ReflectionScheduler.REFLECT_TOOLS).toString(),
                "voice_config" to voiceConfig
            )
            ep.executionBus().startExecutionWithPath(
                0L, "internal:assistant", "每日反思", "REFLECTION", extras
            )
            Log.i("Reflection", "每日反思已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Reflection", "每日反思发起失败", t)
            Result.retry()
        }
    }
}
