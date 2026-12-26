package com.pyassist.webide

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
import org.json.JSONObject

/**
 * MCP 托管操作面（agent mcp_install/mcp_remove 链路）：主进程 Messenger 服务，把 UbuntuMcpProxy
 * 的自定义安装/卸载/停止/托管状态暴露给 :py 进程（一次性 bind→send→等应答→unbind，ExecutionOpsService 同款模式）。
 *
 * 为什么不能 :py 本地直连：端点（Ktor 端口绑定）与 spawn 的 proot 进程都归主进程代理单例托管——
 * :py 侧自建实例会双绑端口、双起进程，且 :py 死后端点无人复活。
 * MSG_INSTALL_FULL 的装包本体（最长 900s）在独立单线程执行器异步应答（2026-09 普查 #10：
 * 曾与秒回操作共用串行 HandlerThread——装包期间其余调用排队到 30s 客户端超时，
 * 报「超时失败」但服务端照样执行，调用方被谎报）；装包之间仍互斥（单线程执行器）。
 */
class McpOpsService : Service() {

    private val thread = HandlerThread("McpOps").apply { start() }

    /** 装包专用单线程执行器（安装互斥，不堵 Handler 上的秒回操作）。 */
    private val installExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val messenger = Messenger(Handler(thread.looper) { msg ->
        // 装包：异步执行器处理 + 完成后回 replyTo（Handler 保持秒回——见类头注释 #10）
        if (msg.what == MSG_INSTALL_FULL) {
            val name = msg.data.getString(KEY_NAME).orEmpty()
            val replyTo = msg.replyTo
            installExecutor.execute {
                val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
                val err = runBlocking { ep.ubuntuMcpProxy().installCustomFull(name) }
                val reply = if (err != null) errJson(err)
                else {
                    val cfg = ep.ubuntuMcpProxy().serviceOf(name)
                    JSONObject().put("ok", true)
                        .put("url", cfg?.let { "http://127.0.0.1:${it.port}/mcp" } ?: "")
                        .put("service", UbuntuMcpPresets.registerName(name))
                        .toString()
                }
                runCatching {
                    replyTo?.send(Message.obtain(null, MSG_RESULT).apply {
                        data = bundleOf(KEY_RESULT_JSON to reply)
                    })
                }
            }
            return@Handler true
        }
        val ep = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        val proxy = ep.ubuntuMcpProxy()
        val reply = when (msg.what) {
            MSG_PREPARE_INSTALL -> {
                val d = msg.data
                val r = proxy.prepareCustomInstall(
                    d.getString(KEY_NAME).orEmpty(), d.getString(KEY_CHANNEL).orEmpty(),
                    d.getString(KEY_PACKAGE).orEmpty(), d.getString(KEY_START_CMD).orEmpty(),
                    d.getInt(KEY_PORT, 0)
                )
                if (r.error != null) errJson(r.error)
                else JSONObject().put("ok", true)
                    .put("name", r.cfg!!.name).put("port", r.cfg.port)
                    .put("startCmd", r.cfg.startCmd).put("installCmd", r.installCmd)
                    .toString()
            }
            MSG_FINISH_INSTALL -> {
                val name = msg.data.getString(KEY_NAME).orEmpty()
                val err = runBlocking { proxy.finishCustomInstall(name) }
                if (err != null) errJson(err)
                else {
                    val cfg = proxy.serviceOf(name)
                    JSONObject().put("ok", true)
                        .put("url", cfg?.let { "http://127.0.0.1:${it.port}/mcp" } ?: "")
                        .put("service", UbuntuMcpPresets.registerName(name))
                        .toString()
                }
            }
            MSG_UNINSTALL -> {
                val name = msg.data.getString(KEY_NAME).orEmpty()
                val err = runBlocking { proxy.uninstallCustom(name) }
                if (err != null) errJson(err) else """{"ok":true}"""
            }
            MSG_STOP -> {
                val name = msg.data.getString(KEY_NAME).orEmpty()
                if (proxy.serviceOf(name) == null) errJson("未知托管服务 $name")
                else {
                    runBlocking { proxy.stopService(name) }
                    """{"ok":true}"""
                }
            }
            MSG_MANAGED -> JSONObject().put("ok", true)
                .put("states", JSONObject(proxy.managedStates() as Map<*, *>))
                .toString()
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
        installExecutor.shutdown()
        thread.quitSafely()
        super.onDestroy()
    }

    companion object {
        // 消息协议（服务私有）
        const val MSG_PREPARE_INSTALL = 1
        const val MSG_FINISH_INSTALL = 2
        const val MSG_UNINSTALL = 3
        const val MSG_STOP = 4
        const val MSG_MANAGED = 5
        const val MSG_INSTALL_FULL = 7
        private const val MSG_RESULT = 6
        private const val KEY_NAME = "name"
        private const val KEY_CHANNEL = "channel"
        private const val KEY_PACKAGE = "package"
        private const val KEY_START_CMD = "startCmd"
        private const val KEY_PORT = "port"
        private const val KEY_RESULT_JSON = "resultJson"

        /** 单次调用默认超时（本服务多数操作秒回：校验/落盘/端点/登记/卸载，不跑装包）。 */
        private const val CALL_TIMEOUT_MS = 30_000L

        /**
         * 客户端一次性调用（:py 进程 McpAdminApi 用）：bind → send → 等应答 → unbind。
         * 失败（绑定异常/超时/服务断开）返回 {"ok":false,"error":...} JSON 字符串，不抛异常。
         * [timeoutMs]：MSG_INSTALL_FULL 这类装包操作调用侧显式放宽（主进程 900s 装包预算之上）。
         */
        suspend fun call(ctx: Context, what: Int, data: Bundle = Bundle(), timeoutMs: Long = CALL_TIMEOUT_MS): String {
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
                    Intent(appCtx, McpOpsService::class.java), conn, Context.BIND_AUTO_CREATE
                )
                if (!bound) return errJson("绑定 MCP 托管服务失败")
                return withTimeoutOrNull(timeoutMs) { reply.await() }
                    ?: errJson("调用超时（${timeoutMs / 1000}s）")
            } catch (t: Throwable) {
                return errJson(t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    appCtx.unbindService(conn)
                } catch (_: Throwable) {
                }
            }
        }

        /** 便捷参数组装（服务名）。 */
        fun argsOf(name: String): Bundle = bundleOf(KEY_NAME to name)

        /** 便捷参数组装（自定义安装第一步）。 */
        fun installArgs(name: String, channel: String, pkg: String, startCmd: String, port: Int): Bundle =
            bundleOf(
                KEY_NAME to name, KEY_CHANNEL to channel, KEY_PACKAGE to pkg,
                KEY_START_CMD to startCmd, KEY_PORT to port
            )

        private fun errJson(msg: String): String =
            JSONObject().put("ok", false).put("error", msg).toString()
    }
}
