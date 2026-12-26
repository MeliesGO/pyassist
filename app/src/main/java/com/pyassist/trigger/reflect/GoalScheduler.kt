package com.pyassist.trigger.reflect

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.data.LlamaCppCore
import com.pyassist.data.StateStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 每日目标推进调度器（目标引擎，N3 目标自治闭环的晨间入口）：每天早上把活跃目标（goals.json）经
 * internal:assistant 送推进 agent——回顾进展 → 做一件实事 → goal_update 写备注 → 对白天还能自动
 * 推进的目标经 job_enqueue 排「目标日推进」任务（B3 队列白天地推）→ notify 播报给机主。
 * 日循环闭环：本调度器（晨，计划+首件实事+白天排程）→ B3 队列白天执行（结果写 goals.json 备注，
 * 不打扰）→ ReflectionScheduler（晚，对照备注复盘+钉明日第一步）。
 * 与每日反思互补：反思管「系统与机会的评论员」（晚 21:00），目标引擎管「认领目标的项目经理」（早 8:00）。
 *
 * 排程：WorkManager 唯一周期任务（24h，对齐每日 hour 点，默认 8:00）；开关在 prefs 默认开。
 * 无活跃目标（或全部长期无进展目标降频轮空）时 Worker 直接空转返回（不发起 LLM 调用，零成本）。
 * P2-11 自主面回收闸：prompt 只枚举精选目标（≤DAILY_PICK_CAP 条，长期无进展仅周一进），
 * 白名单不含 create_trigger——无头建触发器收闸，一律 submit_proposal 走机主批复。
 * N3 排队授权边界：job_* 仅晨间入口持有（每天一次、prompt 限 ≤3 单）；白天任务白名单
 * [DAY_TOOLS] 不含队列工具（白天不得再排队）与 notify（白天不打扰）——自繁殖链被总量闸死。
 */
object GoalScheduler {

    private const val TAG = "Goal"
    private const val WORK_NAME = "goal_daily"
    private const val PREFS = "goal_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOUR = "hour"

    /** 推进白名单：目标读写 + 查询观察 + 执行/容器脚本试跑 + 建议 + 播报（早间允许 notify）
     *  + B3 排队面（N3：晨间入口可给白天排「目标日推进」任务，prompt 限 ≤3 单/天）。
     *  P2-11 自主面回收闸：不再含 create_trigger（白名单=预授权免确认，无头建触发器=自繁殖）——
     *  想建/改触发器一律 submit_proposal 走机主批复（建议收件箱）。 */
    val GOAL_TOOLS = listOf(
        "goal_list", "goal_update", "goal_archive",
        "list_data_spaces", "query_data", "data_stats",
        "memory_search", "memory_save", "vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save",
        "list_scripts", "get_script", "run_script", "ensure_imports",
        "list_webapps", "read_webapp_file", "run_webapp_script",
        "list_triggers",
        "job_enqueue", "job_list", "job_cancel",
        "submit_proposal", "notify", "think", "update_plan", "get_time"
    )

    /** 白天推进白名单（晨间 agent 经 job_enqueue 排入 B3 的「目标日推进」任务的 skill_tools）：
     *  = 目标读写 + 查询观察 + 执行/容器脚本试跑 + 建议 + 思考面。刻意**不含**：
     *  队列工具（白天不得再排队——自繁殖链总量闸：只有晨间一次入口可排）与
     *  notify（白天不打扰机主，成果写 goals.json 备注，晚间复盘检查）。 */
    val DAY_TOOLS = listOf(
        "goal_list", "goal_update", "goal_archive",
        "list_data_spaces", "query_data", "data_stats",
        "memory_search", "memory_save", "vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save",
        "list_scripts", "get_script", "run_script", "ensure_imports",
        "list_webapps", "read_webapp_file", "run_webapp_script",
        "list_triggers",
        "submit_proposal", "think", "update_plan", "get_time"
    )

    // ─── P2-11 每日推进精选（与 pyext/goals.daily_pick 双端同构，改动必须同步；
    //     常量词表由 tools/tests/test_headless_whitelist_gate.py 钉住） ───
    const val DAILY_PICK_CAP = 6
    const val STALE_DAYS = 14

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else cancel(ctx)
    }

    fun schedule(ctx: Context) {
        if (!isEnabled(ctx)) {
            cancel(ctx)
            return
        }
        val hour = prefs(ctx).getInt(KEY_HOUR, 8).coerceIn(0, 23)
        val now = Calendar.getInstance()
        val next = (Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }).timeInMillis
        val request = PeriodicWorkRequestBuilder<GoalWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(next - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        Log.i(TAG, "每日目标推进已排程：对齐每天 $hour 点（next=$next）")
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    /** 进程启动登记（幂等；PyAssistApp 主进程调用；关闭状态下不排程）。 */
    fun init(ctx: Context) {
        if (!isEnabled(ctx)) {
            cancel(ctx)
            return
        }
        schedule(ctx)
    }

    /** 活跃目标（读 StateStore[goals]，与 pyext/goals 同契约；损坏按空表降级）。 */
    private fun activeGoals(ctx: Context): JSONArray {
        val json = runCatching {
            StateStore.get(ctx).getJson(StateStore.domainGoals(), StateStore.goalsFile(ctx), "[]")
        }.getOrNull() ?: return JSONArray()
        val all = runCatching { JSONArray(json) }.getOrNull() ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until all.length()) {
            val g = all.optJSONObject(i) ?: continue
            if (g.optString("status") == "active") out.put(g)
        }
        return out
    }

    /** 最近活动时间（秒）：created_at / 最后一条备注 / 时间线最新事件取大（与 pyext/goals._last_activity 同规则；
     *  证据/卡点/下一步都会刷新活跃度）。 */
    fun lastActivitySec(g: JSONObject): Long {
        var ts = g.optLong("created_at")
        val notes = g.optJSONArray("notes")
        if (notes != null && notes.length() > 0) {
            ts = maxOf(ts, notes.optJSONObject(notes.length() - 1)?.optLong("ts") ?: 0L)
        }
        val timeline = g.optJSONArray("timeline")
        if (timeline != null) {
            for (i in 0 until timeline.length()) {
                val ev = timeline.optJSONObject(i) ?: continue
                ts = maxOf(ts, ev.optLong("ts"))
            }
        }
        return ts
    }

    /** 长期无进展：距今 ≥ STALE_DAYS 天无任何活动（与 pyext/goals.is_stale 同规则）。 */
    fun isStale(g: JSONObject, nowSec: Long): Boolean =
        nowSec - lastActivitySec(g) >= STALE_DAYS * 86400L

    /** 每日精选（与 pyext/goals.daily_pick 同规则）：新鲜目标每日都进（最近活跃倒序优先）；
     *  长期无进展目标降频为仅周一进清单（最久未动优先，先浮出的先提示归档）；总量 ≤ DAILY_PICK_CAP。 */
    fun selectDaily(goals: JSONArray, nowSec: Long, monday: Boolean): List<JSONObject> {
        val items = (0 until goals.length()).map { goals.getJSONObject(it) }
        val fresh = items.filter { !isStale(it, nowSec) }.sortedByDescending { lastActivitySec(it) }
        val stale = items.filter { isStale(it, nowSec) }.sortedBy { lastActivitySec(it) }
        return (fresh + if (monday) stale else emptyList()).take(DAILY_PICK_CAP)
    }

    /** 推进指令：精选后的活跃目标枚举进 prompt；无活跃目标或全部降频轮空返回 null（Worker 空转，零 LLM 成本）。 */
    fun prompt(ctx: Context): String? {
        val all = activeGoals(ctx)
        if (all.length() == 0) return null
        val nowSec = System.currentTimeMillis() / 1000
        val monday = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) == Calendar.MONDAY
        val goals = selectDaily(all, nowSec, monday)
        if (goals.isEmpty()) return null
        val dayToolsJson = JSONArray(DAY_TOOLS).toString()
        val sb = StringBuilder("【每日目标推进】你是目标引擎，负责把机主的长期目标往前推，并对今天做计划。今日推进目标：\n")
        goals.forEachIndexed { i, g ->
            // #L8：用户可手改 goals.json——缺字段/非对象元素不得抛崩整个目标引擎（optString/安全访问兜底）
            sb.append("${i + 1}. [${g.optString("id")}]「${g.optString("title")}」")
            if (isStale(g, nowSec)) sb.append("｜⚠️长期无进展（${STALE_DAYS}天+）：先查卡点/改计划，今天仍推进不出实事就 submit_proposal 建议机主归档或调整")
            val detail = g.optString("detail")
            if (detail.isNotBlank()) sb.append("（$detail）")
            val goalBlocker = g.optString("blocker")
            if (goalBlocker.isNotBlank()) sb.append("｜⚠️卡点：$goalBlocker")
            val nextAction = g.optString("next_action")
            if (nextAction.isNotBlank()) sb.append("｜下一步：$nextAction")
            val plan = g.optJSONArray("plan") ?: JSONArray()
            if (plan.length() > 0) {
                sb.append("｜计划：")
                for (j in 0 until plan.length()) {
                    val s = plan.optJSONObject(j) ?: continue
                    sb.append("${"①②③④⑤⑥⑦⑧⑨".getOrElse(j) { '·' }}[${s.optString("status")}] ${s.optString("text")}")
                    val acceptance = s.optString("acceptance")
                    if (acceptance.isNotBlank()) sb.append("（验收：$acceptance）")
                    val ev = s.optJSONArray("evidence")
                    if (ev != null && ev.length() > 0) {
                        val last = ev.optJSONObject(ev.length() - 1)
                        val kind = last?.optString("kind").orEmpty()
                        val summary = last?.optString("summary").orEmpty()
                        if (summary.isNotBlank()) {
                            sb.append("（证据${ev.length()}条·最近${if (kind.isNotBlank()) "[$kind]" else ""}：$summary）")
                        }
                    }
                    val stepBlocker = s.optString("blocker")
                    if (stepBlocker.isNotBlank()) sb.append(" ⚠️卡点：$stepBlocker")
                    val tasks = s.optJSONArray("tasks")
                    if (tasks != null && tasks.length() > 0) {
                        sb.append("｜细分任务：")
                        for (k in 0 until tasks.length()) {
                            val t = tasks.optJSONObject(k) ?: continue
                            sb.append("${k + 1}. [${t.optString("status", "pending")}] ${t.optString("text")}")
                            val due = t.optString("due")
                            if (due.isNotBlank()) sb.append("（截止：$due）")
                            val taskAcc = t.optString("acceptance")
                            if (taskAcc.isNotBlank()) sb.append("（验收：$taskAcc）")
                            val tev = t.optJSONArray("evidence")
                            if (tev != null && tev.length() > 0) {
                                val lastT = tev.optJSONObject(tev.length() - 1)
                                val tKind = lastT?.optString("kind").orEmpty()
                                val tSummary = lastT?.optString("summary").orEmpty()
                                if (tSummary.isNotBlank()) {
                                    sb.append("（证据${tev.length()}条·最近${if (tKind.isNotBlank()) "[$tKind]" else ""}：$tSummary）")
                                }
                            }
                            val taskBlocker = t.optString("blocker")
                            if (taskBlocker.isNotBlank()) sb.append(" ⚠️卡点：$taskBlocker")
                            sb.append("；")
                        }
                    }
                    sb.append("  ")
                }
            }
            val notes = g.optJSONArray("notes")
            if (notes != null && notes.length() > 0) {
                sb.append("｜最近进展：${notes.optJSONObject(notes.length() - 1)?.optString("text").orEmpty()}")
            }
            sb.append('\n')
        }
        if (all.length() > goals.size) {
            sb.append("（另有 ${all.length() - goals.size} 个活跃目标今日未排进清单（降频/轮空），无需处理）\n")
        }
        sb.append(
            """
对每个目标依次：
1. 回顾与细化拆解：goal_list 看最新状态，重点看每步的验收标准 acceptance、已有 evidence、卡点 blocker、上次留下的 next_action，以及每步的细分任务 tasks（每项有自己的状态/验收标准/证据/卡点/截止 due）。若步骤还太粗（没有 tasks、只有多日区间、缺少可当天验收的交付物），先用 goal_update 给该 step_index 传 tasks（整表替换）或 add_tasks（追加）拆成更细颗粒度的可执行任务：每项一个具体动作/交付物，必须带可验证 acceptance 和 due 截止日期（如 2026-12-21 或 12-21），颗粒度以 1 天内能做完/能验收为准；需要事实就 query_data 查 runs/notify/actions，或 vdb_search(space=agent) 找相关记忆
2. 晨间实事：优先做今天到期或最接近完成的细分任务（task_index），做一个能落地的小颗粒实事（出题/整理/检查/纠错/提醒——用白名单工具真做，不是嘴上说）；先用 task_index 处理现有任务卡点或上次 next_action；没有细分任务的步骤先拆 tasks 再推进
3. 记录证据：更新细分任务状态用 goal_update(step_index+task_index, step_status=...)，更新整步用 step_index 且该步无 tasks（有 tasks 的步骤状态由任务自动汇总）；标 step_status="done" 必须同时传 evidence={kind, summary, ref}（任务级配 step_index+task_index）——证据必须来自实际工具结果（run_script 日志 id/query_data 数字或行/metric/artifact/截图/web 状态/数据查询条件），summary 写具体数字或结论，ref 写 run_log_id/文件/查询条件；任务或步骤缺验收标准先用 goal_update acceptance 绑定可验证标准；完成后写 note 记早间具体进展（禁止「一切正常」）
4. 白天地推（闭环关键）：对今天还有明确下一步、且不需要机主在场就能自动做的目标，用 job_enqueue 排白天跟进任务——
   kind="task"、target="internal:assistant"、display_name="目标日推进：<目标名>"
   extras_json 必含三键：voice_command=「白天任务书：针对哪个目标 id/step_index/task_index、具体做哪个细分任务（若步骤还没拆 tasks 先按验收标准拆成 1 天内可完成的任务并写回）、要做什么+怎么做、按该任务/步骤的验收标准 acceptance 自动跑验收命令或数据查询，把结果用 goal_update evidence 写回对应步骤或任务（未过验收不得标 done），再写 note；卡住就 goal_update blocker 标出」、
   skill_name="目标日推进：<目标名>"、skill_tools=$dayToolsJson
   idem_key="goalpush:<目标id>:<月日>:<序号>" 防重复排队；用 delay_sec 或 window（如 "12:30-14:00"）安排在合理时段
   全天 ≤3 单、宁缺毋滥：只排「有明确下一步、白天能自动做、不需要机主决定」的事，没有值得排的就别硬排
5. 卡点与重排：推进不动时不准写空泛安慰备注——用 goal_update blocker 写清缺什么/卡在哪（任务卡点配 step_index+task_index，步骤卡点只配 step_index，整个目标卡点不传 step_index）；能改计划就重排 steps/tasks 并给每项补 acceptance 与 due，依赖机主决策的用 submit_proposal；机主侧的卡点已解除就 goal_update clear_blocker 解除
6. 播报：notify 发一条通知（标题=目标名，正文=早间进展/证据+卡点+今天安排（含已排的白天任务））
全部步骤 done 且有证据的目标用 goal_archive(done=true) 归档并在通知里祝贺机主。
规则：
- 需要机主决定的事用 submit_proposal，别擅自做高危动作；想建/改触发器一律 submit_proposal 交机主批复，本通道不能直接建
- 没有计划步骤的目标别空转：能补就 goal_update 补 steps/tasks 并给每步绑 acceptance，连续推进不出实事就 submit_proposal 建议归档
- 推进要具体——能跑出数字的就跑（正确率/条数/完成量），把结果作为 evidence 挂到对应步骤或细分任务；没有条件做的就写明卡点，禁止只改状态或写「继续努力」
- 白天任务不得再排队（队列工具不在白天白名单）、不得 notify 打扰；白天成果必须把验收证据写回 goals 步骤/任务并写一条备注，晚间复盘会按证据与 tasks 检查
- 结尾一句话总结今天各目标的整体推进情况（有证据的完成 + 当前卡点）
            """.trimIndent()
        )
        return sb.toString()
    }
}

/**
 * 目标推进 Worker：组装静默 agent extras（GOAL_TOOLS 白名单）→ internal:assistant 执行。
 * 产物 = goals.json 的计划状态/进展备注 + 通知播报；actions 数据空间自动留痕（A3）。
 */
class GoalWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val prompt = GoalScheduler.prompt(applicationContext)
            if (prompt == null) {
                Log.i("Goal", "今日无待推进目标（无活跃或全部降频轮空），空转")
                return@withContext Result.success()
            }
            val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
            var voiceConfig = VoiceWakeService.assistantConfigJson(applicationContext, silent = true)
            // 算力路由：goal_push=local_big → 夜间切本地大档（同反思Worker；失败回落云端）
            if (com.pyassist.data.ModelRoutingConfig.tierFor(applicationContext, "goal_push") == "local_big") {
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
                        Log.i("Goal", "目标推进已切本地大档：$cur")
                    }
                }
            }
            val extras = mapOf(
                TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                "voice_command" to prompt,
                "force_agent" to "1",
                "skill_name" to "目标推进",
                "skill_tools" to JSONArray(GoalScheduler.GOAL_TOOLS).toString(),
                "voice_config" to voiceConfig
            )
            ep.executionBus().startExecutionWithPath(
                0L, "internal:assistant", "每日目标推进", "GOAL", extras,
                timeoutMs = 30 * 60 * 1000L  // 与语音助手一致的上限（多目标串行推进可能跑脚本）
            )
            Log.i("Goal", "每日目标推进已发起")
            Result.success()
        } catch (t: Throwable) {
            Log.w("Goal", "每日目标推进发起失败", t)
            Result.retry()
        }
    }
}
