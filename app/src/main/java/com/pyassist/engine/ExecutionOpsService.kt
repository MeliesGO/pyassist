package com.pyassist.engine

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import androidx.core.os.bundleOf
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 执行操作面（B1 评审修复：agent stop_execution 工具桥）：主进程 Messenger 服务，
 * 把 ExecutionBus 的停止语义暴露给 :py 进程（一次性 bind→send→等应答→unbind，同 NotifyOpsService 模式）。
 *
 * 为什么不能 :py 本地直连：ExecutionBus 是进程级 @Singleton，:py 侧新建实例的 init 兜底会把
 * 在跑 RUNNING 日志误置 KILLED，且其 runningLogs 为空停不到任何任务——停止必须回到主进程总线执行。
 */
class ExecutionOpsService : Service() {

    private val thread = HandlerThread("ExecutionOps").apply { start() }

    private val messenger = Messenger(Handler(thread.looper) { msg ->
        val reply = when (msg.what) {
            MSG_STOP_EXECUTION -> handleStop(msg.data.getLong(KEY_LOG_ID, -1L))
            // :py 侧组件（RecordGeneralizer 等 api.accessibility）发起执行必须回到主进程总线：
            // :py 自建 ExecutionBus 实例会抢输出路由/误杀 RUNNING（2026-09-29 事故），故提供此转发
            MSG_START_PATH -> handleStartPath(msg.data)
            else -> errJson("未知操作 what=${msg.what}")
        }
        runCatching {
            msg.replyTo?.send(Message.obtain(null, MSG_RESULT).apply {
                data = bundleOf(KEY_RESULT_JSON to reply)
            })
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }

    /** 停止指定运行中执行：logId 须在 run_logs RUNNING 行内；已结束/不存在幂等返回 ok（不瞎停）。 */
    private fun handleStop(logId: Long): String {
        if (logId <= 0) return errJson("缺 logId")
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val running = runBlocking { ep.logRepository().getRunning() }.map { it.id }.toSet()
        if (logId !in running) return """{"ok":true,"logId":$logId,"alreadyStopped":true}"""
        ep.executionBus().stopExecution(logId)
        return """{"ok":true,"logId":$logId}"""
    }

    /** 代发起一次执行（:py 侧组件用）：extrasJson 解析回 map，走主进程总线统一调度。 */
    private fun handleStartPath(d: Bundle): String = runCatching {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val extrasJson = d.getString(KEY_EXTRAS_JSON).orEmpty()
        val extras = mutableMapOf<String, String>()
        if (extrasJson.isNotEmpty()) {
            val obj = org.json.JSONObject(extrasJson)
            obj.keys().forEach { k -> extras[k] = obj.optString(k) }
        }
        runBlocking {
            ep.executionBus().startExecutionWithPath(
                scriptId = d.getLong(KEY_SCRIPT_ID, 0L),
                customScriptPath = d.getString(KEY_PATH).orEmpty(),
                displayName = d.getString(KEY_NAME).orEmpty(),
                triggerType = d.getString(KEY_TRIGGER_TYPE).orEmpty(),
                extras = extras,
                timeoutMs = d.getLong(KEY_TIMEOUT_MS, 0L)
            )
        }
        """{"ok":true}"""
    }.getOrElse { errJson(it.message ?: it.javaClass.simpleName) }

    companion object {
        // 消息协议（服务私有）
        const val MSG_STOP_EXECUTION = 1
        private const val MSG_RESULT = 2
        const val MSG_START_PATH = 3
        private const val KEY_LOG_ID = "logId"
        private const val KEY_RESULT_JSON = "resultJson"
        const val KEY_SCRIPT_ID = "scriptId"
        const val KEY_PATH = "path"
        const val KEY_NAME = "name"
        const val KEY_TRIGGER_TYPE = "triggerType"
        const val KEY_EXTRAS_JSON = "extrasJson"
        const val KEY_TIMEOUT_MS = "timeoutMs"

        /** 单次调用超时（本地实例调用，秒级足够）。 */
        private const val CALL_TIMEOUT_MS = 10_000L

        /**
         * 客户端一次性调用（:py 进程 AgentApi 用）：bind → send → 等应答 → unbind。
         * 失败（绑定异常/超时/服务断开）返回 {"ok":false,"error":...} JSON 字符串，不抛异常。
         */
        suspend fun call(ctx: Context, what: Int, data: Bundle = Bundle()): String {
            val appCtx = ctx.applicationContext
            val reply = CompletableDeferred<String>()
            val clientMessenger = Messenger(Handler(android.os.Looper.getMainLooper()) { msg ->
                if (msg.what == MSG_RESULT) {
                    reply.complete(msg.data.getString(KEY_RESULT_JSON).orEmpty())
                }
                true
            })
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    try {
                        Messenger(binder).send(Message.obtain(null, what).apply {
                            this.data = data
                            replyTo = clientMessenger
                        })
                    } catch (t: Throwable) {
                        reply.complete(errJson(t.message ?: t.javaClass.simpleName))
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    reply.complete(errJson("服务断开"))
                }
            }
            try {
                val bound = appCtx.bindService(
                    Intent(appCtx, ExecutionOpsService::class.java), conn, Context.BIND_AUTO_CREATE
                )
                if (!bound) return errJson("绑定执行操作服务失败")
                return withTimeoutOrNull(CALL_TIMEOUT_MS) { reply.await() }
                    ?: errJson("调用超时（${CALL_TIMEOUT_MS / 1000}s）")
            } catch (t: Throwable) {
                return errJson(t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    appCtx.unbindService(conn)
                } catch (_: Throwable) {
                }
            }
        }

        /** 便捷参数组装（logId）。 */
        fun argsOf(logId: Long): Bundle = bundleOf(KEY_LOG_ID to logId)

        /** 错误 JSON（#L7：裸字符串插值遇引号/反斜杠产出非法 JSON，真实错误被「不可解析」掩盖——走 JSONObject）。 */
        private fun errJson(msg: String): String =
            org.json.JSONObject().put("ok", false).put("error", msg).toString()
    }
}
