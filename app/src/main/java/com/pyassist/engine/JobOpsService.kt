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
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 任务队列操作面（B3：agent job_enqueue/job_cancel/job_list 工具桥）：主进程 Messenger 服务，
 * 把 JobQueue 的入队/取消/查询暴露给 :py 进程（一次性 bind→send→等应答→unbind，同 ExecutionOpsService 模式）。
 *
 * 为什么不能 :py 本地直连：JobQueue 的调度循环/派发/终态观察必须在主进程（ExecutionBus 是进程级
 * @Singleton，:py 自建实例既停不到主进程的执行、还会双跑调度）；:py 侧只经此桥发指令。
 */
class JobOpsService : Service() {

    private val thread = HandlerThread("JobOps").apply { start() }

    private val messenger = Messenger(Handler(thread.looper) { msg ->
        val reply = when (msg.what) {
            MSG_ENQUEUE -> handleEnqueue(msg.data)
            MSG_CANCEL -> handleCancel(msg.data.getLong(KEY_JOB_ID, -1L))
            MSG_LIST -> handleList(msg.data.getString(KEY_STATUS).orEmpty())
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

    /** 入队（幂等键防重，同键存活任务返回既有 id）。 */
    private fun handleEnqueue(d: Bundle): String = runCatching {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val kind = d.getString(KEY_KIND).orEmpty()
        if (kind != "script" && kind != "task") return errJson("kind 只支持 script|task")
        val target = d.getString(KEY_TARGET_KEY).orEmpty()
        if (target.isBlank()) return errJson("缺 targetKey")
        if (kind == "script" && target.toLongOrNull() == null) return errJson("kind=script 时 targetKey 必须是脚本 id（数字）")
        var extrasJson = d.getString(KEY_EXTRAS_JSON).orEmpty()
        if (kind == "task" && target.startsWith("internal:")) {
            // 无头引擎配置纪律（P0-5 同源，在桥上收口）：agent 经本桥入队的 internal:* 任务
            // （目标日推进/MCP run_task 等）Python 侧无法构造 VoiceWakeService.assistantConfigJson——
            // 裸传/漏传 voice_config 会回落已失效的内置缺省端点（401），任务到点必败。
            // 服务端统一注入并覆盖，守卫见 tools/tests/test_goal_daily_loop.py。
            extrasJson = injectHeadlessExtras(
                extrasJson,
                VoiceWakeService.assistantConfigJson(applicationContext, silent = true)
            )
        }
        val idem = d.getString(KEY_IDEM_KEY).orEmpty().ifBlank { null }
        if (idem != null) {
            // 幂等快路径：同键存活任务直接返回既有 id（enqueue 内本来也有此查，这里省一次插入竞争）
            val existing = runBlocking { ep.jobDao().getByIdempotency(idem) }
            if (existing != null) return """{"ok":true,"id":${existing.id},"deduped":true}"""
        }
        val id = runBlocking {
            ep.jobQueue().enqueue(
                kind = kind,
                targetKey = target,
                displayName = d.getString(KEY_DISPLAY_NAME).orEmpty(),
                extrasJson = extrasJson,
                delaySec = d.getLong(KEY_DELAY_SEC, 0L),
                windowStartMin = d.getInt(KEY_WINDOW_START, -1),
                windowEndMin = d.getInt(KEY_WINDOW_END, -1),
                retryMax = d.getInt(KEY_RETRY_MAX, 0),
                backoffSec = d.getLong(KEY_BACKOFF_SEC, 60L),
                idemKey = idem,
                chainJson = d.getString(KEY_CHAIN_JSON).orEmpty()
            )
        }
        """{"ok":true,"id":$id}"""
    }.getOrElse { errJson(it.message ?: it.javaClass.simpleName) }

    /** 取消：PENDING/RUNNING→CANCELLED（RUNNING 先停主进程总线执行）；终态任务如实报错。 */
    private fun handleCancel(jobId: Long): String {
        if (jobId <= 0) return errJson("缺 jobId")
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val ok = runBlocking { ep.jobQueue().cancel(jobId) }
        return if (ok) """{"ok":true,"id":$jobId}""" else errJson("任务不存在或已终态 id=$jobId")
    }

    /** 清单：status 空=全部（PENDING/RUNNING 在前），否则按状态过滤。 */
    private fun handleList(status: String): String = runCatching {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val jobs = runBlocking { ep.jobQueue().list(status) }
        val arr = JSONArray()
        jobs.forEach { e ->
            arr.put(JSONObject()
                .put("id", e.id).put("kind", e.kind).put("targetKey", e.targetKey)
                .put("displayName", e.displayName).put("status", e.status)
                .put("runAt", e.runAt).put("retryCount", e.retryCount).put("retryMax", e.retryMax)
                .put("runLogId", e.runLogId).put("lastError", e.lastError)
                .put("chainJson", e.chainJson).put("idempotencyKey", e.idempotencyKey ?: JSONObject.NULL))
        }
        JSONObject().put("ok", true).put("jobs", arr).toString()
    }.getOrElse { errJson(it.message ?: it.javaClass.simpleName) }

    companion object {
        // 消息协议（服务私有）
        const val MSG_ENQUEUE = 1
        const val MSG_CANCEL = 2
        const val MSG_LIST = 3
        private const val MSG_RESULT = 100
        const val KEY_JOB_ID = "jobId"
        private const val KEY_RESULT_JSON = "resultJson"
        const val KEY_KIND = "kind"
        const val KEY_TARGET_KEY = "targetKey"
        const val KEY_DISPLAY_NAME = "displayName"
        const val KEY_EXTRAS_JSON = "extrasJson"
        const val KEY_DELAY_SEC = "delaySec"
        const val KEY_WINDOW_START = "windowStartMin"
        const val KEY_WINDOW_END = "windowEndMin"
        const val KEY_RETRY_MAX = "retryMax"
        const val KEY_BACKOFF_SEC = "backoffSec"
        const val KEY_IDEM_KEY = "idemKey"
        const val KEY_CHAIN_JSON = "chainJson"
        const val KEY_STATUS = "status"

        /** extras 键名（与 assistant.py 消费的 extras 契约一致）。 */
        const val EXTRA_VOICE_CONFIG = "voice_config"

        /**
         * 无头 extras 注入（纯函数，单测见 JobOpsServiceInjectTest）：internal:* 任务 extras
         * 统一写 voice_config——**恒覆盖**（无头通道引擎配置 = assistantConfigJson 唯一合法构造器，
         * 调用方自带的任何值一律弃用，防「裸传 silent 回落失效端点」类缺陷）。
         * 空 extras 视为空对象；非法 JSON 原样透传（派发侧 parseExtras 本就按空 map 兜底）。
         */
        fun injectHeadlessExtras(extrasJson: String, voiceConfig: String): String {
            val obj = runCatching { JSONObject(extrasJson.ifBlank { "{}" }) }.getOrNull()
                ?: return extrasJson
            return obj.put(EXTRA_VOICE_CONFIG, voiceConfig).toString()
        }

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
                    Intent(appCtx, JobOpsService::class.java), conn, Context.BIND_AUTO_CREATE
                )
                if (!bound) return errJson("绑定任务队列操作服务失败")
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

        /** 错误 JSON（与 ExecutionOpsService 同口径：裸字符串插值遇引号产出非法 JSON，走 JSONObject）。 */
        private fun errJson(msg: String): String =
            org.json.JSONObject().put("ok", false).put("error", msg).toString()
    }
}
