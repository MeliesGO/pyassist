package com.pyassist.webide

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * stdio 行分帧 JSON-RPC 会话（MCP stdio 传输，P2 Ubuntu 托管服务代理的核心）：
 * 请求写一行到 stdin，reader 线程从 stdout 按行读消息、按 id 回配给挂起等待方；
 * 服务端通知（含 method）与迟到响应（超时后无人认领）一律丢弃——代理只透传不解释。
 * 流 EOF/异常标记死亡并失败全部挂起请求。纯 JVM 无 Android 依赖，单测用 PipedStreams 直测。
 */
class StdioMcpSession(
    stdin: OutputStream,
    stdout: InputStream,
    stderr: InputStream? = null,
    private val onDead: () -> Unit = {}
) {
    private val writer = BufferedWriter(OutputStreamWriter(stdin, Charsets.UTF_8))
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val deadFlag = AtomicBoolean(false)

    /** 会话存活（stdout 未 EOF/未异常）；死亡后 request 立即返回 null。 */
    val alive: Boolean get() = !deadFlag.get()

    @Volatile
    var deathInfo: String? = null
        private set

    init {
        Thread {
            try {
                stdout.bufferedReader().use { r ->
                    while (true) dispatch(r.readLine() ?: break)
                }
            } catch (e: Exception) {
                if (!deadFlag.get()) deathInfo = e.message ?: e.javaClass.simpleName
            } finally {
                markDead("stdout 关闭")
            }
        }.apply { isDaemon = true; name = "mcp-stdio-reader" }.start()
        // stderr 必须排空（缓冲满会堵死被托管进程）；内容仅丢弃（噪声日志不进 JSON-RPC 通道）
        if (stderr != null) {
            Thread {
                runCatching { stderr.bufferedReader().forEachLine { } }
            }.apply { isDaemon = true; name = "mcp-stdio-stderr" }.start()
        }
    }

    /**
     * 请求-响应：写一行，等匹配 [id] 的响应行；超时/死亡/写失败返回 null。
     * 并发安全（写串行化 + 按 id 回配）；超时后迟到的响应无人认领自动丢弃。
     */
    suspend fun request(line: String, id: String, timeoutMs: Long): String? {
        if (!alive) return null
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        try {
            write(line)
        } catch (e: Exception) {
            pending.remove(id)
            markDead(e.message)
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            runCatching { deferred.await() }.getOrNull()
        }.also { if (it == null) pending.remove(id) }
    }

    /** 通知（无 id，不等响应；写失败静默——死亡检测由 reader/下次 request 发现）。 */
    fun notify(line: String) {
        if (alive) runCatching { write(line) }
    }

    /** 关闭会话：标记死亡、失败挂起请求、关 stdin（进程随之收 EOF）。 */
    fun close() {
        markDead("closed")
        runCatching { writer.close() }
    }

    private fun write(line: String) {
        synchronized(writeLock) {
            writer.write(line)
            writer.newLine()
            writer.flush()
        }
    }

    /** 一行 JSON-RPC：响应（有 id 无 method）按 id 回配；其余（通知/服务端请求/非 JSON 噪声行）丢弃。 */
    private fun dispatch(line: String) {
        val o = runCatching { JSONObject(line) }.getOrNull() ?: return
        if (o.has("id") && !o.has("method")) {
            val id = o.opt("id")?.toString() ?: return
            pending.remove(id)?.complete(line)
        }
    }

    private fun markDead(info: String?) {
        if (deadFlag.compareAndSet(false, true)) {
            if (deathInfo == null) deathInfo = info
            pending.values.forEach { it.cancel() }
            pending.clear()
            runCatching { onDead() }
        }
    }
}
