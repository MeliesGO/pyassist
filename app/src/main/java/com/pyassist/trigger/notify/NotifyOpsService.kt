package com.pyassist.trigger.notify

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
import android.util.Log
import androidx.core.os.bundleOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 通知操作面服务（主进程，non-exported）：通知内联回复/按钮动作/清除的跨进程桥。
 *
 * 为什么需要它：NotifyActions 依赖 NotifyListenerService 的活体实例（getActiveNotifications 是
 * 实例方法），监听服务跑主进程，而 agent 桥（AgentApi）在 :py 进程被 Python 直调——
 * 本服务用 Messenger 请求/应答把 4 个操作暴露给 :py（一次性 bind→send→等应答→unbind）。
 *
 * 协议（本服务私有，非对外契约）：what=LIST/REPLY/ACTION/DISMISS，data 带 key/actionIndex/text；
 * 应答 MSG_RESULT 的 data["resultJson"] = NotifyActions 的 JSON 结果（含 ok/error）。
 */
class NotifyOpsService : Service() {

    private val thread = HandlerThread("notify-ops").apply { start() }

    private val messenger = Messenger(Handler(thread.looper) { msg ->
        val data = msg.data
        val result = try {
            when (msg.what) {
                MSG_LIST -> NotifyActions.listActive()
                MSG_REPLY -> NotifyActions.reply(
                    this, data.getString(KEY_N_KEY).orEmpty(),
                    data.getInt(KEY_N_ACTION_INDEX, -1), data.getString(KEY_N_TEXT).orEmpty()
                )
                MSG_ACTION -> NotifyActions.triggerAction(
                    this, data.getString(KEY_N_KEY).orEmpty(), data.getInt(KEY_N_ACTION_INDEX, -1)
                )
                MSG_DISMISS -> NotifyActions.dismiss(data.getString(KEY_N_KEY).orEmpty())
                else -> """{"ok":false,"error":"未知操作 what=${msg.what}"}"""
            }
        } catch (t: Throwable) {
            """{"ok":false,"error":"操作异常：${t.message ?: t.javaClass.simpleName}"}"""
        }
        try {
            msg.replyTo?.send(Message.obtain(null, MSG_RESULT).apply {
                this.data = bundleOf(KEY_RESULT_JSON to result)
            })
        } catch (t: Throwable) {
            Log.w(TAG, "应答失败", t)
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NotifyOpsService"

        // 消息协议（服务私有）
        const val MSG_LIST = 1
        const val MSG_REPLY = 2
        const val MSG_ACTION = 3
        const val MSG_DISMISS = 4
        private const val MSG_RESULT = 5
        private const val KEY_N_KEY = "key"
        private const val KEY_N_ACTION_INDEX = "actionIndex"
        private const val KEY_N_TEXT = "text"
        private const val KEY_RESULT_JSON = "resultJson"

        /** 单次调用超时（服务操作都是本地实例调用，秒级足够）。 */
        private const val CALL_TIMEOUT_MS = 10_000L

        /**
         * 客户端一次性调用（:py 进程 AgentApi 用）：bind → send → 等应答 → unbind。
         * 失败（绑定异常/超时/服务未连监听）返回 {"ok":false,"error":...} JSON 字符串，不抛异常。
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
                    Intent(appCtx, NotifyOpsService::class.java), conn, Context.BIND_AUTO_CREATE
                )
                if (!bound) return errJson("绑定通知操作服务失败")
                val r = withTimeoutOrNull(CALL_TIMEOUT_MS) { reply.await() }
                    ?: errJson("调用超时（${CALL_TIMEOUT_MS / 1000}s）")
                return r
            } catch (t: Throwable) {
                return errJson(t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    appCtx.unbindService(conn)
                } catch (_: Throwable) {
                }
            }
        }

        /** 便捷参数组装（key/actionIndex/text）。 */
        fun argsOf(key: String = "", actionIndex: Int = -1, text: String = ""): Bundle =
            bundleOf(KEY_N_KEY to key, KEY_N_ACTION_INDEX to actionIndex, KEY_N_TEXT to text)

        private fun errJson(msg: String): String =
            """{"ok":false,"error":"$msg"}"""
    }
}
