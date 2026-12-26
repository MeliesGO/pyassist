package com.pyassist.trigger

import android.content.Context
import android.util.Log
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.engine.ExecutionBus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 内部事件触发分发器（Step 20）：订阅 ExecutionBus 全部脚本输出，扫描 `[PY_EVENT]{json}` 行
 * （pybus.Bus.emit 的协议行，见 python/pybus.py），把 enabled 且 topic 匹配的 PY_EVENT 触发器
 * 对应脚本/工作流拉起，extras 带 event_topic / event_data。
 *
 * 防循环：事件的来源脚本（按 logId 查 run_logs）与触发器目标脚本相同则跳过（A  emit 的话题
 * 不会拉起 A 自己）；A→B→A 这类多跳循环不做全局防护，由用户在条件/逻辑里自行收敛。
 *
 * 生命周期：主进程 Application.onCreate 调 start()（幂等），随进程存活。
 */
@Singleton
class PyEventTriggerDispatcher @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus,
    private val triggerManager: TriggerManager,
    private val triggerDao: TriggerDao,
    private val runLogDao: RunLogDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var started = false

    /** 启动输出监听（幂等；主进程调用）。 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            val buffers = HashMap<Long, StringBuilder>()
            executionBus.outputEvents.collect { ev ->
                val sb = buffers.getOrPut(ev.logId) { StringBuilder() }
                sb.append(ev.text)
                var idx = sb.indexOf('\n')
                while (idx >= 0) {
                    handleLine(ev.logId, sb.substring(0, idx))
                    sb.delete(0, idx + 1)
                    idx = sb.indexOf('\n')
                }
                // 防御：长期运行缓冲 map 有界（正常行都很短，按 logId 淘汰最旧的）
                if (buffers.size > 32) buffers.remove(buffers.keys.first())
            }
        }
        Log.i(TAG, "内部事件触发监听已启动")
    }

    /** 解析一行输出；命中 [PY_EVENT] 协议行则异步分发。 */
    private fun handleLine(logId: Long, line: String) {
        val p = line.indexOf(PREFIX)
        if (p < 0) return
        val obj = try {
            JSONObject(line.substring(p + PREFIX.length))
        } catch (t: Throwable) {
            Log.w(TAG, "PY_EVENT 行 JSON 解析失败: $line", t)
            return
        }
        val topic = obj.optString("topic").trim()
        if (topic.isEmpty()) return
        val data = if (obj.has("data")) obj.opt("data") else null
        scope.launch { fireMatching(logId, topic, data) }
    }

    /**
     * 外部设备经 HTTP /event 注入的事件（Step 32 跨设备事件总线）：与本地 emit 同路径分发。
     * logId 传 0（run_logs 查无此行 → sourceScriptId=null，不会误判自触发）。
     */
    fun fireExternal(topic: String, data: Any?, source: String) {
        if (topic.isBlank()) return
        scope.launch { fireMatching(0L, topic.trim(), data, source) }
    }

    /** 找 enabled 且 topic 匹配的 PY_EVENT 触发器，逐个拉起（自触发跳过）。 */
    private suspend fun fireMatching(logId: Long, topic: String, data: Any?, source: String = "local") {
        val sourceScriptId = runCatching { runLogDao.getById(logId)?.scriptId }.getOrNull()
        val matching = triggerDao.getEnabled().filter { t ->
            t.type == TriggerManager.TYPE_PY_EVENT &&
                runCatching { JSONObject(t.configJson).optString("topic") }.getOrDefault("") == topic
        }
        if (matching.isEmpty()) return
        Log.i(TAG, "内部事件 topic=$topic 命中 ${matching.size} 个触发器（来源 logId=$logId）")
        val extras = buildMap {
            put(TriggerManager.KEY_TRIGGER, TRIGGER_VALUE)
            put("event_topic", topic)
            put("event_source", source)   // local=本机 pybus emit；http_remote=外部设备 HTTP 注入
            if (data != null && data != JSONObject.NULL) {
                put("event_data", if (data is String) data else data.toString())
            }
        }
        for (t in matching) {
            // D2 触发器级防抖（configJson {"topic":...,"debounceSec":N}）：窗口内被拦直接跳过
            val debounceSec = runCatching { JSONObject(t.configJson).optInt("debounceSec") }.getOrDefault(0)
            if (debounceSec > 0 && !TriggerDebounce.shouldFire(ctx, "t${t.id}", debounceSec * 1000L)) {
                Log.d(TAG, "触发器 ${t.id} 命中 ${debounceSec}s 防抖，跳过 topic=$topic")
                continue
            }
            if (t.targetType != "WORKFLOW" && sourceScriptId != null && t.scriptId == sourceScriptId) {
                Log.i(TAG, "跳过自触发循环: scriptId=$sourceScriptId topic=$topic")
                TriggerLogRecorder.log(ctx, t.id, fired = false, reason = "防自触发跳过（目标=事件来源脚本）")
                continue
            }
            try {
                TriggerLogRecorder.log(ctx, t.id, fired = true, reason = "PY_EVENT：$topic")
                // A4：configJson 带 skill_template 走实时 agent（冷却闸防风暴）
                if (com.pyassist.trigger.agenttask.AgentTaskDispatcher.isAgentTask(t)) {
                    com.pyassist.trigger.agenttask.AgentTaskDispatcher.logSkip(ctx, t.id,
                        com.pyassist.trigger.agenttask.AgentTaskDispatcher
                            .fire(ctx, t, TriggerManager.TYPE_PY_EVENT, extras))
                } else if (t.targetType == "WORKFLOW") {
                    triggerManager.fireWorkflow(ctx, t.scriptId, TriggerManager.TYPE_PY_EVENT, extras)
                } else {
                    triggerManager.fire(ctx, t.scriptId, TriggerManager.TYPE_PY_EVENT, extras)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "内部事件触发失败: target=${t.scriptId} type=${t.targetType}", e)
            }
        }
    }

    companion object {
        private const val TAG = "PyEventDispatcher"

        /** pybus.Bus.emit 的输出行协议前缀（Python 侧契约，改动需同步 python/pybus.py）。 */
        const val PREFIX = "[PY_EVENT]"

        /** extras["trigger"] 取值。 */
        const val TRIGGER_VALUE = "py_event"
    }
}
