package com.pyassist.trigger.watch

import android.content.Context
import android.util.Log
import com.pyassist.api.ChatApi
import com.pyassist.data.DataSpaceWriter
import com.pyassist.data.db.WatchEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.ConditionChecker
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Watch 引擎（观察→裁决→动作→回写的共用单步，docs/Watch运行时原语方案.md §3.3）：
 * 轮询路径（WatchScheduler.patrolOnce）、事件即评路径（WatchEventRuntime）、web 巡查路径（WatchWeb）都落到
 * 这里——同一条三语义状态机/冷却与当日配额闸/动作分发/dspace 留痕链，行为不因路径分叉。
 *
 * 条件来源三型（§十五 三级 Condition 落地）：
 * - 确定性谓词（conditions，WatchCore 纯函数）
 * - 语义条件（semantic_query，ConditionChecker.llmJudge，fail-closed；先过确定性谓词做成本预筛，
 *   谓词不通过不付 LLM 成本）
 * - web:// 巡查（verdict=hit 即条件成立，重判定通道 = internal:assistant + WATCH: 行协议）
 * 全部在调用方给的 IO 上下文执行（无 Chaquopy 调用）。
 */
object WatchEngine {

    private const val TAG = "WatchEngine"

    /** Verify Result 预算：script 动作后等待终态的节奏（5s）与上限（30s，跑不完按"运行中"披露）。 */
    private const val VERIFY_POLL_MS = 5_000L
    private const val VERIFY_WAIT_MS = 30_000L

    /**
     * 轮询入口：按 kind 分发观察（web→无头巡查；其余→快照观察器）→ 统一裁决。
     * 并发说明（⚠️ 文档外决策）：事件与轮询两路可能近乎同时评同一条 watch，无行级锁，
     * 靠冷却/当日配额闸吸收重复命中（v1 口径，动作幂等性由动作自身保证）。
     */
    suspend fun observeAndApply(ctx: Context, ep: AppEntryPoint, watch: WatchEntity) {
        val dao = ep.watchDao()
        val now = System.currentTimeMillis()
        val (cfg, cfgErr) = WatchCore.parseConfig(watch.configJson)
        if (cfg == null) {
            dao.update(watch.copy(evidence = "配置非法：$cfgErr", lastCheckAt = now))
            return
        }
        val parsed = WatchCore.parseResource(watch.resource)
        if (parsed == null) {
            dao.update(watch.copy(evidence = "资源 URI 非法：${watch.resource}", lastCheckAt = now))
            return
        }
        val (kind, target) = parsed
        if (kind == "web") {
            if (!WatchWeb.llmConfigured(ctx)) {
                dao.update(watch.copy(evidence = "LLM 未配置，web 巡查跳过", lastCheckAt = now))
                return
            }
            // 巡查意图 = semantic_query（缺省用名称）；web 判定不走 conditions/语义门
            val question = cfg.semanticQuery.takeIf { it.isNotBlank() } ?: watch.name
            val v = WatchWeb.patrol(ctx, ep, watch, question, target)
            val snapshot = mapOf("verdict" to v.verdict, "summary" to v.summary)
            applyDecision(ctx, ep, watch, cfg, snapshot, v.verdict == "hit", v.summary)
            return
        }
        observeWithSnapshot(ctx, ep, watch, WatchObservers.snapshot(ctx, watch.resource))
    }

    /**
     * 快照观察（事件即评路径入口）：确定性谓词 AND 语义判定 → 统一裁决。
     * snapshot=null 记「观察失败」；配置非法记 evidence；观察即观察，lastCheckAt 照常推进
     * （下一轮到期时间按最新一次观察算）。
     */
    suspend fun observeWithSnapshot(ctx: Context, ep: AppEntryPoint, watch: WatchEntity, snapshot: Map<String, String>?) {
        val dao = ep.watchDao()
        val now = System.currentTimeMillis()
        val (cfg, cfgErr) = WatchCore.parseConfig(watch.configJson)
        if (cfg == null) {
            dao.update(watch.copy(evidence = "配置非法：$cfgErr", lastCheckAt = now))
            return
        }
        if (snapshot == null) {
            dao.update(watch.copy(evidence = "观察失败：资源不可得（${watch.resource}）", lastCheckAt = now))
            return
        }
        val (pred, failWhy) = WatchCore.evalPredicates(cfg.conditions, snapshot)
        var cond = pred
        var reason = failWhy
        if (cond && cfg.semanticQuery.isNotBlank()) {
            // 语义门：快照格式化为上下文（注入当前时间，与 ConditionChecker.checkLlm 同口径）
            val nowStr = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            val ctxText = ("当前时间: $nowStr\n" +
                snapshot.entries.joinToString("\n") { (k, v) -> "$k: ${v.take(300)}" }).take(1500)
            val ok = ConditionChecker.llmJudge(ctx, cfg.semanticQuery, ctxText)
            cond = ok
            reason = if (ok) "语义判定通过" else "语义判定未通过（fail-closed）"
        }
        applyDecision(ctx, ep, watch, cfg, snapshot, cond, reason)
    }

    /** 按 watch.id 的互斥锁：轮询与事件两条路径并发评同一条 watch 时串行化读-判-写全程，
     *  防"读同一份旧状态→双双放行→双动作"（冷却闸只是节流不是互斥，吸收不了 90s 的判定窗口）。 */
    private val locks = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.sync.Mutex>()

    /** 统一裁决+应用：三语义状态机 → 冷却/当日配额闸 → 动作 → 回写 → 命中留痕。
     *  入口先按 id 重读最新行（他路径可能刚写过状态），再在 per-watch 锁内完成判定与回写。 */
    private suspend fun applyDecision(
        ctx: Context,
        ep: AppEntryPoint,
        watch: WatchEntity,
        cfg: WatchConfig,
        snapshot: Map<String, String>,
        cond: Boolean,
        condFailReason: String,
    ) {
        val fresh = locks.getOrPut(watch.id) { kotlinx.coroutines.sync.Mutex() }
        fresh.withLock {
            val dao = ep.watchDao()
            // 锁内重读：事件与轮询并发时，后进锁者必须看到先进锁者的回写（边沿/冷却/配额才不失真）
            val w = dao.getById(watch.id) ?: return
            val now = System.currentTimeMillis()
            val state = WatchCore.MachineState(
                edgeState = w.edgeState,
                firstTrueAt = w.firstTrueAt,
                firedEpisode = w.firedEpisode,
                lastFiredAt = w.lastFiredAt,
                fireCount = w.fireCount,
                fireCountDate = w.fireCountDate,
            )
            val d = WatchCore.evaluateWithCond(cfg, cond, condFailReason, snapshot, parseSnapshot(w.lastSnapshotJson), state, now, WatchScheduler.todayIso(now))
            var evidence = d.reason
            var lastFiredAt = w.lastFiredAt
            var fireCount = w.fireCount
            var fireCountDate = w.fireCountDate
            if (d.fire) {
                val actionResult = dispatchAction(ctx, ep, w, cfg, snapshot)
                evidence = "命中：${d.reason} → $actionResult"
                lastFiredAt = now
                fireCountDate = WatchScheduler.todayIso(now)
                // 当日配额基数按日期归零（否则昨天的计数会吃掉今天的配额额度）
                val baseCount = if (w.fireCountDate == fireCountDate) w.fireCount else 0
                fireCount = baseCount + d.fireCountDelta
                DataSpaceWriter.append(
                    ctx, "watches",
                    JSONObject()
                        .put("watch_id", w.id)
                        .put("watch_name", w.name)
                        .put("resource", w.resource)
                        .put("semantic", cfg.semantic)
                        .put("reason", d.reason)
                        .put("action", cfg.action.type)
                        .put("action_result", actionResult)
                )
                Log.i(TAG, "Watch ${w.id}「${w.name}」命中：${d.reason} → $actionResult")
            }
            dao.update(
                w.copy(
                    lastCheckAt = now,
                    lastSnapshotJson = JSONObject(snapshot).toString(),
                    edgeState = d.edgeState,
                    firstTrueAt = d.firstTrueAt,
                    firedEpisode = d.firedEpisode,
                    lastFiredAt = lastFiredAt,
                    fireCount = fireCount,
                    fireCountDate = fireCountDate,
                    evidence = evidence.take(300),
                )
            )
        }
    }

    /**
     * 动作分发（Kotlin→执行面）：notify 走 ChatApi 主动消息；script 走 TriggerManager 铁轨并
     * **验证结果**（30 秒预算内等终态——成功/失败/仍在运行都如实写进 evidence，不"发了就算"）；
     * workflow 走 fireWorkflow（只记 logId，工作流自身有运行记录面）。
     */
    private suspend fun dispatchAction(
        ctx: Context,
        ep: AppEntryPoint,
        watch: WatchEntity,
        cfg: WatchConfig,
        snapshot: Map<String, String>,
    ): String = try {
        when (cfg.action.type) {
            WatchCore.ACTION_NOTIFY -> {
                val msg = WatchCore.expandTemplate(cfg.action.message, snapshot)
                val r = ChatApi(ctx).post(msg, "Watch · ${watch.name}", silent = cfg.policy.silent)
                if (JSONObject(r).optBoolean("ok")) "已推送主动消息"
                else "推送失败：${JSONObject(r).optString("error")}"
            }
            WatchCore.ACTION_SCRIPT -> {
                val logId = ep.triggerManager().fire(ctx, cfg.action.scriptId, WatchScheduler.TYPE_WATCH, actionExtras(watch, snapshot))
                val log = awaitTerminalShort(ep, logId)
                when {
                    log == null -> "已触发脚本 #${cfg.action.scriptId}（logId=$logId，运行记录失踪）"
                    log.status == "RUNNING" -> "已触发脚本（logId=$logId，${VERIFY_WAIT_MS / 1000} 秒内未跑完，结果看日志）"
                    log.status == "SUCCESS" -> "脚本执行成功（logId=$logId）"
                    else -> "脚本执行失败（${log.status}，logId=$logId）"
                }
            }
            WatchCore.ACTION_WORKFLOW -> {
                val logId = ep.triggerManager().fireWorkflow(ctx, cfg.action.workflowId, WatchScheduler.TYPE_WATCH, actionExtras(watch, snapshot))
                "已触发工作流 #${cfg.action.workflowId}（logId=$logId）"
            }
            else -> "未知动作类型：${cfg.action.type}"
        }
    } catch (t: Throwable) {
        Log.w(TAG, "Watch ${watch.id} 动作分发失败", t)
        "动作失败：${t.message ?: t.javaClass.simpleName}"
    }

    /** Verify Result 等待：5s 一次轮 run_logs，30s 预算；到点仍 RUNNING 按"运行中"返回。 */
    private suspend fun awaitTerminalShort(ep: AppEntryPoint, logId: Long): com.pyassist.data.db.RunLogEntity? {
        val deadline = System.currentTimeMillis() + VERIFY_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val log = ep.runLogDao().getById(logId)
            if (log == null || log.status != "RUNNING") return log
            delay(VERIFY_POLL_MS)
        }
        return ep.runLogDao().getById(logId)
    }

    /** 动作 extras：来源标记 + watch 身份 + 观察快照全量键值（脚本侧 intent_extra() 可读）。 */
    private fun actionExtras(watch: WatchEntity, snapshot: Map<String, String>): Map<String, String> =
        mapOf(
            TriggerManager.KEY_TRIGGER to "watch",
            "watch_id" to watch.id.toString(),
            "watch_name" to watch.name,
        ) + snapshot

    /** 上次快照 JSON → Map（空/损坏按无上次快照处理，changes 语义首观察不触发）。 */
    private fun parseSnapshot(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        return try {
            val o = JSONObject(json)
            val m = mutableMapOf<String, String>()
            for (k in o.keys()) m[k] = o.optString(k)
            m
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
