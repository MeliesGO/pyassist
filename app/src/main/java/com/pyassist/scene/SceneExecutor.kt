package com.pyassist.scene

import android.content.Context
import android.util.Log
import com.pyassist.api.NotifyApi
import com.pyassist.data.LogRepository
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.SceneDao
import com.pyassist.data.db.ScriptDao
import com.pyassist.trigger.PyEventTriggerDispatcher
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * 场景执行器：顺序执行场景动作，单动作失败不中断后续，逐动作返回 {type, ok, detail}。
 *
 * 执行路径全部复用既有实现：script 动作 = TriggerManager.fire + 轮询 run_logs 等终态
 * （同 8765 /call wait=1 策略，单动作上限 60s 不硬杀）；panel_card = McpTools.runPanelCardCore
 * （run_panel_card 同一核心）；notify = NotifyApi（无权限降级日志）；event = PyEventTriggerDispatcher。
 *
 * ⚠️ 文档外决策：场景执行本身不写 run_logs（该表 scriptId 语义强绑脚本，sentinel 值改动牵动
 * LogTaxonomy 契约，不值当）——动作级痕迹由各 script/panel_card 动作自己的 run_logs 承担，
 * 场景级结果以本类返回值 + Logcat 呈现。
 */
@Singleton
class SceneExecutor @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val sceneDao: SceneDao,
    private val scriptDao: ScriptDao,
    private val triggerManager: TriggerManager,
    private val runLogDao: RunLogDao,
    private val pyEventDispatcher: PyEventTriggerDispatcher
) {
    /** 单动作执行结果。 */
    data class ActionOutcome(val type: String, val ok: Boolean, val detail: String)

    /** 一次场景运行的结构化结果（ok=全部动作成功；空场景 ok=true）。 */
    data class SceneRunResult(
        val sceneId: Long,
        val sceneName: String,
        val ok: Boolean,
        val results: List<ActionOutcome>,
        val durationMs: Long
    )

    /** 按 id 执行场景；budgetMs=整体时间预算（超预算跳过剩余动作，0=不限）。null=场景不存在。 */
    suspend fun runScene(sceneId: Long, budgetMs: Long = 0L): SceneRunResult? {
        val scene = sceneDao.getById(sceneId) ?: return null
        return runActions(scene.id, scene.name, SceneAction.parseList(scene.actionsJson), budgetMs)
    }

    /** 顺序执行动作列表（核心循环）：每动作 try 住记录后继续；budgetMs>0 时逐动作检查剩余预算。 */
    suspend fun runActions(
        sceneId: Long,
        sceneName: String,
        actions: List<SceneAction>,
        budgetMs: Long = 0L
    ): SceneRunResult {
        val start = System.currentTimeMillis()
        val deadline = if (budgetMs > 0) start + budgetMs else Long.MAX_VALUE
        val results = mutableListOf<ActionOutcome>()
        for ((i, action) in actions.withIndex()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                results += ActionOutcome(action.type, false, "整体时间预算耗尽，跳过剩余 ${actions.size - i} 个动作")
                break
            }
            results += try {
                runAction(action, remaining)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ActionOutcome(action.type, false, "执行异常：${t.message ?: t.javaClass.simpleName}")
            }
        }
        val ok = results.all { it.ok }
        Log.i(TAG, "场景「$sceneName」执行完成 ok=$ok，${results.size}/${actions.size} 动作，${System.currentTimeMillis() - start}ms")
        return SceneRunResult(sceneId, sceneName, ok, results, System.currentTimeMillis() - start)
    }

    /** 单动作分发（budgetMs 为含整体预算约束的本次上限）。 */
    private suspend fun runAction(a: SceneAction, budgetMs: Long): ActionOutcome = when (a.type) {
        SceneAction.TYPE_SCRIPT -> runScriptAction(a, budgetMs)
        SceneAction.TYPE_PANEL_CARD -> {
            // 与 MCP run_panel_card 同一核心实现（toggle 取反/乐观落盘/等终态）
            val r = com.pyassist.webide.McpTools.runPanelCardCore(
                ctx, a.panel, a.card, TRIGGER_VALUE, minOf(budgetMs, ACTION_TIMEOUT_MS)
            )
            ActionOutcome(a.type, r.ok, r.detail)
        }
        SceneAction.TYPE_NOTIFY -> {
            NotifyApi(ctx).notify(a.title.ifBlank { "场景" }, a.text, notifyIdSeq.getAndIncrement())
            ActionOutcome(a.type, true, "已发通知：${a.title.ifBlank { a.text.take(20) }}")
        }
        SceneAction.TYPE_EVENT -> {
            pyEventDispatcher.fireExternal(a.topic.trim(), a.data.ifBlank { null }, TRIGGER_VALUE)
            ActionOutcome(a.type, true, "事件已注入：${a.topic.trim()}")
        }
        SceneAction.TYPE_WEBHOOK -> runWebhookAction(a, budgetMs)
        else -> ActionOutcome(a.type, false, "未知动作类型：${a.type}")
    }

    /**
     * webhook 动作（n8n 双向配方①）：POST url，body 模板经 WebhookCore 展开。
     * 2xx 视为成功；超时/非 2xx/网络错误如实报 detail。
     */
    private suspend fun runWebhookAction(a: SceneAction, budgetMs: Long): ActionOutcome {
        val urlErr = com.pyassist.data.WebhookCore.validateUrl(a.url)
        if (urlErr != null) return ActionOutcome(a.type, false, urlErr)
        val vars = com.pyassist.data.WebhookCore.buildVars(
            System.currentTimeMillis(), trigger = TRIGGER_VALUE, name = ""
        )
        val body = com.pyassist.data.WebhookCore.expandTemplate(a.body, vars, emptyMap())
        val timeoutMs = minOf(budgetMs, ACTION_TIMEOUT_MS).toInt().coerceIn(1_000, 30_000)
        return try {
            val conn = java.net.URL(a.url).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code in 200..299) ActionOutcome(a.type, true, "HTTP $code")
                else ActionOutcome(a.type, false, "HTTP $code: ${resp.take(120)}")
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            ActionOutcome(a.type, false, "请求失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * script 动作：TriggerManager.fire（triggerType=SCENE，extras 带 trigger=scene + params 并入）
     * → 轮询 run_logs 等终态（400ms 一拍，与 /call wait=1 同策略）；超时只报不停（脚本继续跑）。
     */
    private suspend fun runScriptAction(a: SceneAction, budgetMs: Long): ActionOutcome {
        val script = scriptDao.getById(a.scriptId)
            ?: return ActionOutcome(a.type, false, "脚本不存在 id=${a.scriptId}")
        val extras = LinkedHashMap<String, String>()
        // params（JSON 对象字符串）并入 extras：值全字符串化，同 /call 的 body 合并语义
        if (a.params.isNotBlank()) {
            val obj = try {
                JSONObject(a.params)
            } catch (_: Exception) {
                null
            } ?: return ActionOutcome(a.type, false, "params 不是合法 JSON 对象：${a.params.take(40)}")
            obj.keys().forEach { k -> extras[k] = obj.opt(k)?.toString() ?: "" }
        }
        // trigger=scene 固定最后写入，params 里的同名键不可覆盖（同 /call 语义）
        extras[TriggerManager.KEY_TRIGGER] = TRIGGER_VALUE
        val logId = triggerManager.fire(ctx, a.scriptId, TriggerManager.TYPE_SCENE, extras)
        val waitMs = minOf(budgetMs, ACTION_TIMEOUT_MS)
        val deadline = System.currentTimeMillis() + waitMs
        var log = runLogDao.getById(logId)
        while (log != null && log.status == LogRepository.STATUS_RUNNING && System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            log = runLogDao.getById(logId)
        }
        return when {
            log == null -> ActionOutcome(a.type, false, "运行记录缺失 logId=$logId")
            log.status == LogRepository.STATUS_RUNNING ->
                ActionOutcome(a.type, false, "等待超时（>${waitMs / 1000}s），脚本仍在运行 logId=$logId")
            else -> ActionOutcome(a.type, log.status == LogRepository.STATUS_SUCCESS,
                "脚本「${script.name}」→ ${log.status}")
        }
    }

    companion object {
        private const val TAG = "SceneExecutor"

        /** 场景动作的来源标记（extras["trigger"] / panel_card 的 extras["trigger"]）。 */
        const val TRIGGER_VALUE = "scene"

        /** 单动作执行上限（script/panel_card 内脚本等终态的时限）。 */
        const val ACTION_TIMEOUT_MS = 60_000L
        private const val POLL_MS = 400L

        /** 通知 id 序列（场景通知不复用脚本 1001 / MCP 1002，连发多条互不覆盖）。 */
        private val notifyIdSeq = AtomicInteger(3000)
    }
}
