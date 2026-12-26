package com.pyassist.api

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * WebSocket 客户端：与 PyAssist-Desktop 建立双向实时通道。
 *
 * 协议（JSON 帧）：
 *  客户端→服务端:
 *    {type:"run", key:"expose_name", params:{...}}
 *    {type:"input", logId:42, text:"..."}
 *    {type:"cancel", logId:42}
 *  服务端→客户端:
 *    {type:"auth_ok"}
 *    {type:"status", logId:42, status:"RUNNING|SUCCESS|FAILED|KILLED|TIMEOUT"}
 *    {type:"output", logId:42, tag:"OUT|ERR", text:"..."}
 *    {type:"input_request", logId:42, prompt:"..."}
 *    {type:"data", logId:42, key:"k", value:...}
 *    {type:"done", logId:42, status:"SUCCESS", output:"...", artifacts:[...], result_text:"..."}
 *    {type:"error", message:"..."}
 */
class WsRemoteClient {

    companion object {
        private const val TAG = "WsRemoteClient"
        private const val DEFAULT_WS_PORT = 8767

        /** 全局共享实例（跨进程使用时每个进程各有一份）。 */
        @Volatile
        private var instance: WsRemoteClient? = null

        fun getInstance(): WsRemoteClient =
            instance ?: synchronized(this) {
                instance ?: WsRemoteClient().also { instance = it }
            }
    }

    // ---------- 连接状态 ----------

    enum class State { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

    private val _state = MutableStateFlow(State.DISCONNECTED)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _errorMessage = MutableStateFlow("")
    val errorMessage: StateFlow<String> = _errorMessage.asStateFlow()

    // ---------- 事件流 ----------

    data class OutputEvent(val logId: Long, val tag: String, val text: String)
    data class StatusEvent(val logId: Long, val status: String)
    data class DoneEvent(
        val logId: Long, val status: String, val output: String,
        val resultText: String, val artifacts: String  // JSON array string
    )
    data class InputRequestEvent(val logId: Long, val prompt: String)
    data class DataEvent(val logId: Long, val key: String, val value: Any?)

    private val _outputEvents = MutableSharedFlow<OutputEvent>(extraBufferCapacity = 256)
    val outputEvents: SharedFlow<OutputEvent> = _outputEvents.asSharedFlow()

    private val _statusEvents = MutableSharedFlow<StatusEvent>(extraBufferCapacity = 256)
    val statusEvents: SharedFlow<StatusEvent> = _statusEvents.asSharedFlow()

    private val _doneEvents = MutableSharedFlow<DoneEvent>(extraBufferCapacity = 8)
    val doneEvents: SharedFlow<DoneEvent> = _doneEvents.asSharedFlow()

    private val _inputRequestEvents = MutableSharedFlow<InputRequestEvent>(extraBufferCapacity = 16)
    val inputRequestEvents: SharedFlow<InputRequestEvent> = _inputRequestEvents.asSharedFlow()

    private val _dataEvents = MutableSharedFlow<DataEvent>(extraBufferCapacity = 64)
    val dataEvents: SharedFlow<DataEvent> = _dataEvents.asSharedFlow()

    // ---------- 连接管理 ----------

    private var session: WebSocketSession? = null
    private var scope: CoroutineScope? = null
    private val client = HttpClient(CIO) {
        install(WebSockets) {
            pingInterval = 20_000
        }
    }

    /**
     * 连接到桌面端 WebSocket 服务。
     * @param host 桌面端 IP 或主机名
     * @param port WebSocket 端口（默认 8767）
     * @param token 鉴权 token
     */
    fun connect(host: String, port: Int = DEFAULT_WS_PORT, token: String = "") {
        if (scope != null) return  // 已连接
        _state.value = State.CONNECTING
        _errorMessage.value = ""

        val wsScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = wsScope

        wsScope.launch {
            try {
                val url = buildString {
                    append("ws://")
                    append(host)
                    append(":")
                    append(port)
                    append("/ws")
                    if (token.isNotEmpty()) {
                        append("?token=")
                        append(token)
                    }
                }
                Log.i(TAG, "Connecting to $url")
                val ws = withTimeout(8_000) {
                    client.webSocketSession(url)
                }
                session = ws

                _state.value = State.CONNECTED
                Log.i(TAG, "Connected to $url")

                // 监听消息
                for (frame in ws.incoming) {
                    if (frame is Frame.Text) {
                        handleMessage(frame.readText())
                    }
                }

                // 连接关闭
                Log.i(TAG, "Connection closed")
                _state.value = State.DISCONNECTED
                session = null
            } catch (e: Exception) {
                val msg = when {
                    e is kotlinx.coroutines.TimeoutCancellationException -> "连接超时 ($host:$port)"
                    e.message?.contains("refused", true) == true -> "连接被拒绝 ($host:$port)"
                    e.message?.contains("unreachable", true) == true -> "网络不可达 ($host:$port)"
                    else -> "${e.javaClass.simpleName}: ${e.message}"
                }
                Log.e(TAG, "Connection error: $msg", e)
                _state.value = State.ERROR
                _errorMessage.value = msg
                session = null
            }
        }
    }

    /** 断开连接。 */
    fun disconnect() {
        scope?.launch {
            try {
                session?.close()
            } catch (_: Exception) {}
        }
        scope?.cancel()
        scope = null
        session = null
        _state.value = State.DISCONNECTED
    }

    val isConnected: Boolean get() = _state.value == State.CONNECTED

    // ---------- 发送消息 ----------

    /** 请求远程执行脚本。返回 logId（-1 表示失败）。 */
    suspend fun run(key: String, params: JSONObject = JSONObject()): Long {
        val ws = session ?: return -1
        val msg = JSONObject().apply {
            put("type", "run")
            put("key", key)
            put("params", params)
        }
        ws.send(Frame.Text(msg.toString()))
        // logId 由服务端通过 status 事件返回
        return 0  // 实际 logId 在 statusEvents 中获取
    }

    /** 向运行中的脚本发送输入。 */
    suspend fun sendInput(logId: Long, text: String) {
        val ws = session ?: return
        val msg = JSONObject().apply {
            put("type", "input")
            put("logId", logId)
            put("text", text)
        }
        ws.send(Frame.Text(msg.toString()))
    }

    /** 取消执行。 */
    suspend fun cancel(logId: Long) {
        val ws = session ?: return
        val msg = JSONObject().apply {
            put("type", "cancel")
            put("logId", logId)
        }
        ws.send(Frame.Text(msg.toString()))
    }

    // ---------- 消息解析 ----------

    private fun handleMessage(raw: String) {
        try {
            val msg = JSONObject(raw)
            when (msg.optString("type")) {
                "auth_ok" -> {
                    Log.d(TAG, "Auth OK")
                }
                "output" -> {
                    _outputEvents.tryEmit(
                        OutputEvent(
                            logId = msg.optLong("logId"),
                            tag = msg.optString("tag", "OUT"),
                            text = msg.optString("text", "")
                        )
                    )
                }
                "status" -> {
                    _statusEvents.tryEmit(
                        StatusEvent(
                            logId = msg.optLong("logId"),
                            status = msg.optString("status", "")
                        )
                    )
                }
                "done" -> {
                    _doneEvents.tryEmit(
                        DoneEvent(
                            logId = msg.optLong("logId"),
                            status = msg.optString("status", ""),
                            output = msg.optString("output", ""),
                            resultText = msg.optString("result_text", ""),
                            artifacts = msg.optJSONArray("artifacts")?.toString() ?: "[]"
                        )
                    )
                }
                "input_request" -> {
                    _inputRequestEvents.tryEmit(
                        InputRequestEvent(
                            logId = msg.optLong("logId"),
                            prompt = msg.optString("prompt", "")
                        )
                    )
                }
                "data" -> {
                    _dataEvents.tryEmit(
                        DataEvent(
                            logId = msg.optLong("logId"),
                            key = msg.optString("key", ""),
                            value = msg.opt("value")
                        )
                    )
                }
                "error" -> {
                    _errorMessage.value = msg.optString("message", "未知错误")
                    Log.w(TAG, "Server error: ${_errorMessage.value}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse message: $raw", e)
        }
    }
}
