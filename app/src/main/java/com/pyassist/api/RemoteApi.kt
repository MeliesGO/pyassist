package com.pyassist.api

import android.content.Context
import com.pyassist.data.db.DeviceDao
import com.pyassist.data.db.DeviceEntity
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Python→Kotlin：设备注册表远程联动。在 :py 进程执行线程跑（可阻塞），
 * 经 EntryPointAccessors 拿 DeviceDao（suspend 函数统一 runBlocking 包裹，
 * 参照 PopupApi.runAction 的现成做法）。全部方法 try-catch 不抛异常。
 */
class RemoteApi(private val ctx: Context) {
    /** P1 权限沙箱：全部公开方法首行闸 `remote`（拒绝抛 PermissionDeniedException）。 */
    private fun gate() {
        PermissionGate.check("remote")
    }

    private inline fun <T> gatedRemote(block: () -> T): T {
        gate()
        return block()
    }


    private val dao: DeviceDao
        get() = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java).deviceDao()

    /** Python→Kotlin：所有设备的 JSON 数组（字段全带），失败返回 "[]"。 */
    fun listJson(): String = gatedRemote { try {
        val list = runBlocking { dao.getAll() }
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        arr.toString()
    } catch (t: Throwable) {
        "[]"
    }
    }

    /** Python→Kotlin：按名字精确找设备，找不到/失败返回 ""。 */
    fun findJson(name: String): String = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        dev?.let { toJson(it).toString() } ?: ""
    } catch (t: Throwable) {
        ""
    }
    }

    /**
     * Python→Kotlin：在指定 HTTP 设备上运行脚本。
     * POST http://{address}(:8765)/run/{scriptId}，头 Authorization: Bearer {token}，
     * body 为 paramsJson 原样透传（Content-Type application/json），5 秒超时。
     * @return 对方响应体；异常/找不到设备/非 HTTP 返回 {"ok":false,"err":"..."}
     */
    fun runOn(name: String, scriptId: Int, paramsJson: String): String = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        when {
            dev == null -> errJson("设备不存在：$name")
            dev.channel != "HTTP" -> errJson("设备 $name 不是 HTTP 通道")
            else -> {
                val conn = URL("http://${hostWithPort(dev.address)}/run/$scriptId").openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    if (dev.token.isNotEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer ${dev.token}")
                    }
                    conn.outputStream.use { it.write(paramsJson.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText() } ?: ""
                    if (code in 200..299) body else errJson("HTTP $code: $body")
                } finally {
                    conn.disconnect()
                }
            }
        }
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }
    }

    /** Python→Kotlin：GET http://{address}/health，2 秒超时，200 则 true 并回写 lastSeenAt。 */
    fun ping(name: String): Boolean = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        if (dev == null || dev.channel != "HTTP") {
            false
        } else {
            val conn = URL("http://${hostWithPort(dev.address)}/health").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 2000
                conn.readTimeout = 2000
                val ok = conn.responseCode == 200
                if (ok) runBlocking { dao.touchSeen(dev.id, System.currentTimeMillis()) }
                ok
            } finally {
                conn.disconnect()
            }
        }
    } catch (t: Throwable) {
        false
    }
    }

    /** Python→Kotlin：GET 对方 /status（带 token），返回响应体；失败/非 HTTP 设备返回 ""。 */
    fun statusJson(name: String): String = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        if (dev == null || dev.channel != "HTTP") {
            ""
        } else {
            val conn = URL("http://${hostWithPort(dev.address)}/status").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                if (dev.token.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer ${dev.token}")
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 200) {
                    runBlocking { dao.touchSeen(dev.id, System.currentTimeMillis()) }
                    body
                } else {
                    ""
                }
            } finally {
                conn.disconnect()
            }
        }
    } catch (t: Throwable) {
        ""
    }
    }

    /**
     * Python→Kotlin：按暴露别名/uuid 调用指定 HTTP 设备的脚本（Step 34 能力暴露）。
     * POST http://{address}(:8765)/call/{key}（wait 时带 ?wait=1&timeout=N），
     * 头 Authorization: Bearer {token}，body 为 paramsJson 原样透传。
     * wait=true 时读超时放宽到 timeoutSec+10 秒，等对方同步返回执行结果。
     * @return 对方响应体；异常/找不到设备/非 HTTP 返回 {"ok":false,"err":"..."}
     */
    fun call(name: String, key: String, paramsJson: String, wait: Boolean, timeoutSec: Int): String = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        when {
            dev == null -> errJson("设备不存在：$name")
            dev.channel != "HTTP" -> errJson("设备 $name 不是 HTTP 通道")
            else -> {
                val encoded = java.net.URLEncoder.encode(key, Charsets.UTF_8.name())
                val suffix = if (wait) "?wait=1&timeout=$timeoutSec" else ""
                val conn = URL("http://${hostWithPort(dev.address)}/call/$encoded$suffix")
                    .openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 5000
                    conn.readTimeout = if (wait) (timeoutSec + 10) * 1000 else 5000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    if (dev.token.isNotEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer ${dev.token}")
                    }
                    conn.outputStream.use { it.write(paramsJson.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText() } ?: ""
                    if (code in 200..299) {
                        runBlocking { dao.touchSeen(dev.id, System.currentTimeMillis()) }
                        body
                    } else {
                        errJson("HTTP $code: $body")
                    }
                } finally {
                    conn.disconnect()
                }
            }
        }
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }
    }

    /**
     * Python→Kotlin：向指定 HTTP 设备注入事件（Step 32 跨设备事件总线）。
     * POST /event/{topic}，body {"data":<任意 JSON>}，返回是否成功。
     */
    fun emitTo(name: String, topic: String, dataJson: String): Boolean = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        if (dev == null || dev.channel != "HTTP") {
            false
        } else {
            val encoded = java.net.URLEncoder.encode(topic, Charsets.UTF_8.name())
            val conn = URL("http://${hostWithPort(dev.address)}/event/$encoded").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                if (dev.token.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer ${dev.token}")
                }
                val body = """{"data":$dataJson}"""
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }
    } catch (t: Throwable) {
        false
    }
    }

    // ========== WebSocket 实时通道 ==========

    private val wsClient = WsRemoteClient.getInstance()

    /**
     * 从桌面端 /status 接口获取 WS 端口。失败返回默认 8767。
     */
    fun fetchWsPort(address: String, token: String): Int = gatedRemote { try {
        val conn = URL("http://${hostWithPort(address)}/status").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optInt("wsPort", 8767)
            } else 8767
        } finally { conn.disconnect() }
    } catch (_: Throwable) { 8767 }
    }

    /**
     * 通过 WebSocket 调用远程脚本（实时流）。
     * 建立 WS 连接 → 发送 run 请求 → 返回 "ok"。
     * 后续输出/状态通过 WsRemoteClient 的事件流接收。
     */
    fun wsCall(name: String, key: String, paramsJson: String): String = gatedRemote { try {
        val dev = runBlocking { dao.getByName(name) }
        when {
            dev == null -> errJson("Device not found: $name")
            dev.channel != "HTTP" -> errJson("Device $name is not HTTP channel")
            else -> {
                val host = dev.address.substringBefore(':')
                val wsPort = fetchWsPort(dev.address, dev.token)
                if (!wsClient.isConnected) {
                    wsClient.connect(host, wsPort, dev.token)
                    var waited = 0
                    while (!wsClient.isConnected && waited < 5000) {
                        Thread.sleep(100); waited += 100
                    }
                }
                if (!wsClient.isConnected) {
                    errJson("WebSocket 连接超时")
                } else {
                    val params = try { JSONObject(paramsJson) } catch (_: Exception) { JSONObject() }
                    runBlocking { wsClient.run(key, params) }
                    """{"ok":true}"""
                }
            }
        }
    } catch (t: Throwable) { errJson(t.message ?: t.javaClass.simpleName) }
    }

    /** 通过 WebSocket 向运行中的脚本发送输入。 */
    fun wsSendInput(logId: Long, text: String): String = gatedRemote { try {
        runBlocking { wsClient.sendInput(logId, text) }; """{"ok":true}"""
    } catch (t: Throwable) { errJson(t.message ?: t.javaClass.simpleName) }
    }

    /** 通过 WebSocket 取消执行。 */
    fun wsCancel(logId: Long): String = gatedRemote { try {
        runBlocking { wsClient.cancel(logId) }; """{"ok":true}"""
    } catch (t: Throwable) { errJson(t.message ?: t.javaClass.simpleName) }
    }

    fun wsDisconnect() {
        gate()
        wsClient.disconnect()
    }
    fun wsIsConnected(): Boolean = gatedRemote { wsClient.isConnected }

    // ========== 工具方法 ==========

    /** address 没带端口时补默认 8765。 */
    private fun hostWithPort(address: String): String =
        if (address.substringAfterLast(':', "").all { it.isDigit() } && ':' in address) address else "$address:8765"

    private fun toJson(d: DeviceEntity): JSONObject = JSONObject().apply {
        put("id", d.id)
        put("name", d.name)
        put("channel", d.channel)
        put("address", d.address)
        put("token", d.token)
        put("configJson", d.configJson)
        put("note", d.note)
        put("createdAt", d.createdAt)
        put("updatedAt", d.updatedAt)
        put("lastSeenAt", d.lastSeenAt)
    }

    private fun errJson(msg: String): String =
        JSONObject().apply { put("ok", false); put("err", msg) }.toString()
}
