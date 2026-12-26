package com.pyassist.trigger

import android.content.Context
import android.util.Log
import com.pyassist.data.db.TriggerDao
import com.pyassist.engine.ExecutionBus
import com.pyassist.workflow.WorkflowRunner
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 触发器统一入口：所有触发源（编辑器运行/快捷方式/小组件/磁贴/分享/定时/系统事件）
 * 汇聚到这里，再经 ExecutionBus 的 Messenger 通道送到 :py 进程 PythonService 执行。
 *
 * ⚠️ 文档外决策：文档签名是 `object TriggerManager` 调 `PythonService.startExecution`，
 * 但 Step 4 实际落地的执行通道是 Hilt 注入的 @Singleton ExecutionBus（挂起函数），
 * 因此 TriggerManager 实现为 @Singleton 注入类并委托 ExecutionBus；fire 仍保留文档的
 * (ctx, scriptId, triggerType, extras) 签名，ctx 预留给需要上下文的触发源（本 Step 未使用）。
 */
@Singleton
class TriggerManager @Inject constructor(
    private val executionBus: ExecutionBus,
    private val triggerDao: TriggerDao,
    private val workflowRunner: WorkflowRunner
) {

    /**
     * 发起一次触发。extras 缺省时按 triggerType 自动补 `trigger` 字段
     * （shortcut/widget/tile/share/manual_run），保证 Python 侧 intent_extra() 总能读到来源。
     * fire 成功后按 scriptId+triggerType 回写 triggers.lastFiredAt（无匹配行时为空操作，
     * 如编辑器手动运行 TYPE_MANUAL_RUN / HTTP 触发 TYPE_HTTP 没有对应触发器记录）。
     * @return 本次运行的 logId（run_logs 主键，HTTP 触发响应体回传给调用方）。
     */
    suspend fun fire(ctx: Context, scriptId: Long, triggerType: String, extras: Map<String, String> = emptyMap()): Long {
        val full = if (extras.containsKey(KEY_TRIGGER)) extras
        else extras + (KEY_TRIGGER to defaultTriggerValue(triggerType))
        val logId = executionBus.startExecution(scriptId, triggerType, full)
        triggerDao.updateLastFiredAt(scriptId, triggerType, System.currentTimeMillis())
        return logId
    }

    /** 以 TriggerEvent 形式发起触发。 */
    suspend fun fire(ctx: Context, event: TriggerEvent): Long = fire(ctx, event.scriptId, event.triggerType, event.extras)

    /**
     * 触发工作流执行。
     * @param workflowId 工作流 ID
     * @param triggerType 触发来源
     * @param extras 额外参数（通知内容等）
     * @return 工作流运行日志 ID
     */
    suspend fun fireWorkflow(ctx: Context, workflowId: Long, triggerType: String, extras: Map<String, String> = emptyMap()): Long {
        Log.i(TAG, "触发工作流 workflowId=$workflowId triggerType=$triggerType")
        return workflowRunner.run(workflowId, triggerType, extras)
    }

    /**
     * 触发 WebApp 容器脚本（targetType=WEBAPP）：路径为容器相对路径（webapps/<appId>/<relPath>），
     * 即席执行（scriptId=0），注入容器状态上下文（panel.set 写回该应用状态，页面实时上屏）。
     * .js 由 ExecutionBus 按后缀分流无头引擎，.py 进 :py 进程——与页面桥同一套语义。
     */
    suspend fun fireWebapp(ctx: Context, targetPath: String, triggerType: String, extras: Map<String, String> = emptyMap()): Long {
        val full = (if (extras.containsKey(KEY_TRIGGER)) extras
        else extras + (KEY_TRIGGER to defaultTriggerValue(triggerType))).toMutableMap()
        val rel = targetPath.removePrefix("webapps/")
        val appId = rel.substringBefore('/')
        val appDir = com.pyassist.webapp.WebAppStore.appDir(ctx, appId)
        full["__panel_id"] = "webapp_$appId"
        full["__panel_state_dir"] = java.io.File(ctx.filesDir, "panel_state").absolutePath
        full["__webapp_dir"] = appDir.absolutePath
        val file = java.io.File(appDir, rel.substringAfter('/'))
        Log.i(TAG, "触发 WebApp 脚本 $targetPath triggerType=$triggerType")
        return executionBus.startExecutionWithPath(
            0L, file.absolutePath, "应用:$appId/${rel.substringAfter('/')}", triggerType, full
        )
    }

    /**
     * 触发 Webhook 目标（targetType=WEBHOOK，P2 n8n 配方①）：POST configJson 里的 url，
     * body 模板经 [com.pyassist.data.WebhookCore] 展开（ts/trigger/extras.*）。
     * 不落 run_logs（无脚本执行体）；成败以返回值与 logcat 为准，lastFiredAt 仍回写。
     * @param configJson `{"url":"http://...","body":"{...}"}` 形态
     * @return true=HTTP 2xx
     */
    suspend fun fireWebhook(ctx: Context, triggerId: Long, configJson: String, triggerType: String, extras: Map<String, String> = emptyMap()): Boolean {
        val o = runCatching { org.json.JSONObject(configJson) }.getOrNull()
        val url = o?.optString("url").orEmpty()
        val bodyTpl = o?.optString("body").orEmpty()
        if (com.pyassist.data.WebhookCore.validateUrl(url) != null) {
            Log.w(TAG, "webhook URL 非法 triggerId=$triggerId url=$url")
            return false
        }
        val vars = com.pyassist.data.WebhookCore.buildVars(
            System.currentTimeMillis(),
            trigger = if (extras.containsKey(KEY_TRIGGER)) extras[KEY_TRIGGER].orEmpty() else defaultTriggerValue(triggerType),
            name = "trigger:$triggerId"
        )
        val body = com.pyassist.data.WebhookCore.expandTemplate(bodyTpl, vars, extras)
        Log.i(TAG, "触发 Webhook triggerId=$triggerId triggerType=$triggerType url=$url")
        val ok = try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "webhook 发射失败 triggerId=$triggerId：${t.message}")
            false
        }
        if (ok) triggerDao.updateLastFiredAtById(triggerId, System.currentTimeMillis())
        return ok
    }

    companion object {
        private const val TAG = "TriggerManager"
        const val KEY_TRIGGER = "trigger"

        // run_logs.triggerType / triggers.type 取值
        const val TYPE_MANUAL_RUN = "MANUAL_RUN"
        const val TYPE_MANUAL_SHORTCUT = "MANUAL_SHORTCUT"
        const val TYPE_MANUAL_WIDGET = "MANUAL_WIDGET"
        const val TYPE_MANUAL_TILE = "MANUAL_TILE"
        const val TYPE_MANUAL_SHARE = "MANUAL_SHARE"
        const val TYPE_MANUAL_FLOATING = "MANUAL_FLOATING"
        const val TYPE_SCHEDULE = "SCHEDULE"
        const val TYPE_EVENT = "EVENT"
        const val TYPE_NOTIFICATION = "NOTIFICATION"
        // Step 20：内部事件（pybus.Bus.emit 脚本联动），triggers 表落 {"topic":"..."}
        const val TYPE_PY_EVENT = "PY_EVENT"
        // ⚠️ 文档外决策：HTTP 局域网触发不落 triggers 表（按 scriptId 直接 fire），
        // 该类型只用于 run_logs.triggerType 记录来源
        const val TYPE_HTTP = "HTTP"
        // Step 36：pyassist:// 深链跳板（超级小爱训练计划/NFC/其他 App 共用落点），
        // 不落 triggers 表，该类型只用于 run_logs.triggerType 记录来源
        const val TYPE_MANUAL_INTENT = "MANUAL_INTENT"
        // 场景模式：场景内 script 动作的来源标记（不落 triggers 表；extras["trigger"] 经 else 分支落 "scene"）
        const val TYPE_SCENE = "SCENE"

        // extras["trigger"] 取值
        const val TRIGGER_MANUAL_RUN = "manual_run"
        const val TRIGGER_SHORTCUT = "shortcut"
        const val TRIGGER_WIDGET = "widget"
        const val TRIGGER_TILE = "tile"
        const val TRIGGER_SHARE = "share"
        const val TRIGGER_FLOATING = "floating"
        const val TRIGGER_SCHEDULE = "schedule"
        const val TRIGGER_EVENT = "event"
        const val TRIGGER_NOTIFICATION = "notification"
        const val TRIGGER_HTTP = "http"
        // Web IDE 浏览器里点运行的来源标记（triggerType 仍记 MANUAL_RUN）
        const val TRIGGER_WEBIDE = "webide"
        // Step 36：pyassist:// 深链来源标记；shortcut 由小爱触发的 "xiaoai" 在 VoiceIntentHelper
        const val TRIGGER_INTENT = "intent"

        /** triggerType → extras["trigger"] 默认映射。 */
        fun defaultTriggerValue(triggerType: String): String = when (triggerType) {
            TYPE_MANUAL_RUN -> TRIGGER_MANUAL_RUN
            TYPE_MANUAL_SHORTCUT -> TRIGGER_SHORTCUT
            TYPE_MANUAL_WIDGET -> TRIGGER_WIDGET
            TYPE_MANUAL_TILE -> TRIGGER_TILE
            TYPE_MANUAL_SHARE -> TRIGGER_SHARE
            TYPE_MANUAL_FLOATING -> TRIGGER_FLOATING
            TYPE_SCHEDULE -> TRIGGER_SCHEDULE
            TYPE_EVENT -> TRIGGER_EVENT
            TYPE_NOTIFICATION -> TRIGGER_NOTIFICATION
            TYPE_HTTP -> TRIGGER_HTTP
            else -> triggerType.lowercase()
        }
    }
}
