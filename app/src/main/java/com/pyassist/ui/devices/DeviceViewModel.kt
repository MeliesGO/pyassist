package com.pyassist.ui.devices

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.DeviceRepository
import com.pyassist.data.NetTokenStore
import com.pyassist.data.db.DeviceEntity
import com.pyassist.trigger.http.HttpTriggerServer
import com.pyassist.trigger.http.NsdLan
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject

/** 设备实时状态（/status 拉取，内存态不落库）。 */
data class DeviceStatus(
    val device: String,
    val battery: Int,
    val running: String?,
    val time: Long,
    // 健康详情（/api/health/detail 返回）
    val batteryPlugged: Boolean = false,
    val cpuCount: Int = 0,
    val cpuPercent: Float = 0f,
    val memTotal: Long = 0,
    val memUsed: Long = 0,
    val memPercent: Float = 0f,
    val diskTotal: Long = 0,
    val diskUsed: Long = 0,
    val diskPercent: Float = 0f,
    val uptimeSeconds: Long = 0,
    val processCount: Int = 0,
    val sdkInt: Int = 0
)

/** 对端已暴露的脚本能力（/api/capabilities 单项，Step 34）。Step 44：+params 参数表单 schema（可无）。 */
data class CapabilityItem(
    val exposeName: String,
    val uuid: String,
    val name: String,
    val description: String,
    val params: List<com.pyassist.data.ParamSpec> = emptyList()
)

/** 能力清单加载状态（null = 未打开能力面板）。 */
sealed interface CapabilitiesState {
    data object Loading : CapabilitiesState
    data class Loaded(val items: List<CapabilityItem>) : CapabilitiesState
    data class Error(val msg: String) : CapabilitiesState
}

/** 配对结果（Step 38「配对添加」）：成功带对方设备名与 /status 回验结果。 */
sealed interface PairResult {
    data class Success(val peerName: String, val verified: Boolean) : PairResult
    data class Error(val msg: String) : PairResult
}

/** 一次能力调用的结果（Step 42）：展示文案 + 已落盘到收件箱的产物文件。 */
data class CallOutcome(val text: String, val artifacts: List<java.io.File>)

/** 设备管理页 ViewModel：观察设备列表，承载保存/删除/测试连通/状态看板刷新/配对添加。 */
@HiltViewModel
class DeviceViewModel @Inject constructor(
    private val repository: DeviceRepository,
    @ApplicationContext private val appContext: Context,
    private val inboxStore: com.pyassist.data.InboxStore
) : ViewModel() {

    val devices: StateFlow<List<DeviceEntity>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** HTTP 设备的最近一次 /status 结果（deviceId → 状态），进入页面时自动拉一轮。 */
    private val _statuses = MutableStateFlow<Map<Long, DeviceStatus>>(emptyMap())
    val statuses: StateFlow<Map<Long, DeviceStatus>> = _statuses.asStateFlow()

    /** 能力面板的状态（Step 34）：当前查看设备的能力清单；null = 面板未打开。 */
    private val _capabilities = MutableStateFlow<CapabilitiesState?>(null)
    val capabilities: StateFlow<CapabilitiesState?> = _capabilities.asStateFlow()

    /** 拉取对端已暴露的能力清单（GET /api/capabilities）。 */
    fun loadCapabilities(device: DeviceEntity) {
        _capabilities.value = CapabilitiesState.Loading
        viewModelScope.launch { _capabilities.value = fetchCapabilities(device) }
    }

    /** 关闭能力面板时清空状态。 */
    fun clearCapabilities() {
        _capabilities.value = null
    }

    /**
     * 调用对端能力（POST /call/<别名>，Step 34）。paramsJson 空串按 {} 处理；
     * wait=true 时同步等执行结果（读超时放宽到 timeout+10s）。
     * Step 42：响应里的产物自动落盘到收件箱（inbox/<设备名>/），结果与文件一起经 onResult 回调（主线程）。
     */
    fun callCapability(device: DeviceEntity, key: String, paramsJson: String, wait: Boolean, onResult: (CallOutcome) -> Unit) {
        viewModelScope.launch {
            onResult(postCall(device, key, paramsJson, wait, 30))
        }
    }

    /** 新增（id=0）或更新设备。 */
    fun save(device: DeviceEntity) {
        if (device.name.isBlank() || device.address.isBlank()) return
        viewModelScope.launch { repository.upsert(device.copy(name = device.name.trim(), address = device.address.trim())) }
    }

    fun delete(id: Long) {
        viewModelScope.launch { repository.delete(id) }
    }

    /**
     * 配对添加（Step 38，作输入方）：POST /pair 到对端（免 token，配对码即凭证），
     * 成功则对方信息按 host:port 幂等落库，再用换来的 token 回验 /status 确认双向连通。
     * 结果经 onResult 回调（主线程）。
     */
    fun pairWith(address: String, pin: String, onResult: (PairResult) -> Unit) {
        viewModelScope.launch {
            onResult(doPair(address, pin))
        }
    }

    /** POST /pair 实现：发本机四元组（name/host/port/token），收对方四元组落库并回验。 */
    private suspend fun doPair(address: String, pin: String): PairResult = withContext(Dispatchers.IO) {
        val target = hostWithPort(address)
        val reqBody = org.json.JSONObject()
            .put("pin", pin.trim())
            .put(
                "device",
                org.json.JSONObject()
                    .put("name", android.os.Build.MODEL ?: "unknown")
                    .put("host", HttpTriggerServer.localIpAddress())
                    .put("port", HttpTriggerServer.PORT)
                    .put("token", NetTokenStore.tokenFor(appContext, NetTokenStore.NetPort.HTTP_TRIGGER))
            )
            .toString()
        try {
            val conn = URL("http://$target/pair").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(reqBody.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code != 200) {
                    return@withContext PairResult.Error(pairErrorMessage(code, body))
                }
                val dev = try {
                    org.json.JSONObject(body).optJSONObject("device")
                } catch (t: Throwable) {
                    null
                } ?: return@withContext PairResult.Error("对方响应格式异常")
                val peerName = dev.optString("name").trim().ifEmpty { "未知设备" }
                val peerHost = dev.optString("host").trim().ifEmpty { target.substringBeforeLast(':') }
                val peerPort = dev.optInt("port", 8765).let { if (it in 1..65535) it else 8765 }
                val peerToken = dev.optString("token")
                val newId = repository.upsertPaired(peerName, peerHost, peerPort, peerToken)
                // 回验 /status（用刚换来的 token），确认双向连通并刷新状态看板
                val probe = DeviceEntity(
                    id = newId, name = peerName, channel = "HTTP", address = "$peerHost:$peerPort",
                    token = peerToken, createdAt = 0, updatedAt = 0
                )
                val st = fetchStatus(probe)
                if (st != null) {
                    _statuses.value = _statuses.value + (newId to st)
                    repository.touchSeen(newId)
                }
                PairResult.Success(peerName, verified = st != null)
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            PairResult.Error("连接失败：${t.message ?: t.javaClass.simpleName}（检查地址与对方服务是否开启）")
        }
    }

    /** /pair 错误码 → 中文文案（与 docs/设备双向绑定方案.md 的错误模型一致）。 */
    private fun pairErrorMessage(code: Int, body: String): String {
        val err = try {
            org.json.JSONObject(body).optString("error")
        } catch (t: Throwable) {
            ""
        }
        return when (code) {
            403 -> "配对码错误，请核对后重试"
            410 -> if (err == "pin_used") "配对码已被使用，请对方重新生成" else "配对码已过期，请对方重新生成"
            429 -> "错误次数过多，对方配对码已作废，请对方重新生成"
            503 -> "对方未进入配对模式（请对方先在设备管理里点「我显示配对码」）"
            400 -> "请求被对方拒绝（格式错误）"
            else -> "配对失败（HTTP $code）：${body.take(120)}"
        }
    }

    /**
     * 刷新设备：HTTP 设备先试 /status（拿到看板数据并存入 statuses），失败回退 /health；
     * BLE 设备无可拉状态，直接 false。结果经 onResult 回调给 UI toast（主线程）。
     */
    fun refresh(device: DeviceEntity, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = if (device.channel == "HTTP") {
                val s = fetchStatus(device)
                if (s != null) {
                    _statuses.value = _statuses.value + (device.id to s)
                    repository.touchSeen(device.id)
                    true
                } else {
                    val ok2 = pingHttp(device)
                    if (ok2) repository.touchSeen(device.id)
                    ok2
                }
            } else {
                false
            }
            onResult(ok)
        }
    }

    /** 页面打开时自动拉一轮全部 HTTP 设备状态（静默，不 toast）。
     *  Step 43：拉不到的设备从 statuses 摘除——状态行的在/不在即在线指示（周期轮询会补回）。 */
    fun refreshAllQuietly(list: List<DeviceEntity>) {
        list.filter { it.channel == "HTTP" }.forEach { dev ->
            viewModelScope.launch {
                val s = fetchStatus(dev)
                if (s != null) {
                    _statuses.value = _statuses.value + (dev.id to s)
                    repository.touchSeen(dev.id)
                } else if (_statuses.value.containsKey(dev.id)) {
                    _statuses.value = _statuses.value - dev.id
                }
            }
        }
    }

    // ─── Step 43：局域网 mDNS 自动发现（NsdLan 的薄封装，供 UI 订阅/操作） ───

    /** 当前发现的局域网对端（未含本机）。 */
    val discovered: StateFlow<List<com.pyassist.trigger.http.DiscoveredPeer>> = NsdLan.peers

    /** 发现是否进行中（扫描动画用）。 */
    val discovering: StateFlow<Boolean> = NsdLan.discovering

    /** 开启发现（页面进入且权限已授予时调用；幂等）。 */
    fun startDiscovery() = NsdLan.startDiscovery(appContext)

    /** 停止发现（页面离开时调用；幂等）。 */
    fun stopDiscovery() = NsdLan.stopDiscovery()

    /** 重新扫描（发现列表过期/疑似漏设备时手动触发）。 */
    fun rescanDiscovery() = NsdLan.rescan(appContext)

    /** address 没带端口时补默认 8765。 */
    private fun hostWithPort(address: String): String {
        val a = address.trim()
        return if (':' in a && a.substringAfterLast(':').all { it.isDigit() }) a else "$a:8765"
    }

    /** GET /api/capabilities 并解析；任何失败降级为 Error(msg)。 */
    private suspend fun fetchCapabilities(device: DeviceEntity): CapabilitiesState = withContext(Dispatchers.IO) {
        try {
            val conn = URL("http://${hostWithPort(device.address)}/api/capabilities").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                if (device.token.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer ${device.token}")
                }
                val body = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (conn.responseCode != 200) {
                    return@withContext CapabilitiesState.Error("HTTP ${conn.responseCode}：${body.take(120)}")
                }
                val arr = org.json.JSONObject(body).optJSONArray("items")
                    ?: return@withContext CapabilitiesState.Error("响应格式异常")
                val items = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val paramsArr = o.optJSONArray("params")
                    CapabilityItem(
                        exposeName = o.optString("exposeName"),
                        uuid = o.optString("uuid"),
                        name = o.optString("name"),
                        description = o.optString("description"),
                        params = if (paramsArr == null) emptyList()
                        else (0 until paramsArr.length()).map { j ->
                            com.pyassist.data.ParamSpec.fromJson(paramsArr.getJSONObject(j))
                        }
                    )
                }
                if (items.isNotEmpty()) repository.touchSeen(device.id)
                CapabilitiesState.Loaded(items)
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            CapabilitiesState.Error(t.message ?: t.javaClass.simpleName)
        }
    }

    /** POST /call/<key>；wait 时带 ?wait=1&timeout=N 同步等结果；成功响应里的产物落盘收件箱（Step 42）。 */
    private suspend fun postCall(
        device: DeviceEntity, key: String, paramsJson: String, wait: Boolean, timeoutSec: Int
    ): CallOutcome = withContext(Dispatchers.IO) {
        val bodyJson = paramsJson.trim().ifBlank { "{}" }
        try {
            org.json.JSONObject(bodyJson) // 本地先验一遍，非法 JSON 不发请求
        } catch (t: Throwable) {
            return@withContext CallOutcome("参数不是合法 JSON 对象", emptyList())
        }
        try {
            val encoded = java.net.URLEncoder.encode(key, Charsets.UTF_8.name())
            val suffix = if (wait) "?wait=1&timeout=$timeoutSec" else ""
            val conn = URL("http://${hostWithPort(device.address)}/call/$encoded$suffix")
                .openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 5000
                conn.readTimeout = if (wait) (timeoutSec + 10) * 1000 else 5000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                if (device.token.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer ${device.token}")
                }
                conn.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code in 200..299) repository.touchSeen(device.id)
                // Step 42：仅调用成功（ok=true）时落盘产物；产物清单追加进展示文案
                val files = if (code in 200..299) persistArtifacts(device, body) else emptyList()
                val text = formatCallResult(code, body) +
                    if (files.isNotEmpty()) "\n\n📦 ${files.size} 个产物已存收件箱（设备管理 → 收件箱）" else ""
                CallOutcome(text, files)
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            CallOutcome("调用失败：${t.message ?: t.javaClass.simpleName}", emptyList())
        }
    }

    /**
     * 解析 /call 响应的 artifacts 并落盘收件箱（Step 42）：≤256KB 的内联 data_base64 直接解码；
     * 超限产物只带元数据，按 path 走 /api/files/download 二次拉取（上限 32MB 防呆）。失败单项跳过。
     */
    private fun persistArtifacts(device: DeviceEntity, body: String): List<java.io.File> {
        val obj = try {
            org.json.JSONObject(body)
        } catch (t: Throwable) {
            return emptyList()
        }
        if (!obj.optBoolean("ok")) return emptyList()
        val arr = obj.optJSONArray("artifacts") ?: return emptyList()
        val out = mutableListOf<java.io.File>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.optString("name").substringAfterLast('/')
            if (name.isBlank()) continue
            try {
                val b64 = a.optString("data_base64")
                val bytes = when {
                    b64.isNotEmpty() -> android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    a.optString("path").isNotBlank() && a.optLong("size") <= 32 * 1024 * 1024 ->
                        fetchFile(device, a.getString("path"))
                    else -> null
                }
                if (bytes != null) out += inboxStore.save(device.name, name, bytes)
            } catch (t: Throwable) {
                // 单项失败不影响其余产物
            }
        }
        return out
    }

    /** GET /api/files/download 二次拉取（Step 42，大产物）；失败返回 null。 */
    private fun fetchFile(device: DeviceEntity, path: String): ByteArray? = try {
        val url = "http://${hostWithPort(device.address)}/api/files/download?path=" +
            java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 30_000
            if (device.token.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer ${device.token}")
            }
            if (conn.responseCode != 200) null else conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    } catch (t: Throwable) {
        null
    }

    /** 把 /call 响应渲染成展示文案：成功带 status/output；受理只有 logId；失败给 HTTP 码与错误。 */
    private fun formatCallResult(code: Int, body: String): String = try {
        val obj = org.json.JSONObject(body)
        when {
            code !in 200..299 -> "调用失败（HTTP $code）：${obj.optString("error", body.take(120))}"
            !obj.optBoolean("ok") -> "调用失败：${obj.optString("error", body.take(120))}"
            obj.has("status") -> buildString {
                append("状态：").append(obj.optString("status"))
                val out = obj.optString("output").trim()
                if (out.isNotEmpty()) append("\n\n输出：\n").append(out)
            }
            else -> "已受理，logId=${obj.optLong("logId")}（未等结果）"
        }
    } catch (t: Throwable) {
        "HTTP $code：${body.take(200)}"
    }

    private suspend fun fetchStatus(device: DeviceEntity): DeviceStatus? = withContext(Dispatchers.IO) {
        try {
            // 1. 基础状态
            val conn = URL("http://${hostWithPort(device.address)}/status").openConnection() as HttpURLConnection
            val base = try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 3000; conn.readTimeout = 3000
                if (device.token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer ${device.token}")
                if (conn.responseCode != 200) return@withContext null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                org.json.JSONObject(body)
            } finally { conn.disconnect() }

            var status = DeviceStatus(
                device = base.optString("device"),
                battery = base.optInt("battery", -1),
                running = if (base.isNull("running")) null else base.optString("running"),
                time = base.optLong("time")
            )

            // 2. 详细健康信息（免鉴权，失败不影响基础状态）
            try {
                val hConn = URL("http://${hostWithPort(device.address)}/api/health/detail").openConnection() as HttpURLConnection
                try {
                    hConn.requestMethod = "GET"; hConn.connectTimeout = 3000; hConn.readTimeout = 3000
                    if (hConn.responseCode == 200) {
                        val h = org.json.JSONObject(hConn.inputStream.bufferedReader().use { it.readText() })
                        status = status.copy(
                            batteryPlugged = h.optBoolean("battery_plugged", false),
                            cpuCount = h.optInt("cpu_count", 0),
                            cpuPercent = h.optDouble("cpu_percent", 0.0).toFloat(),
                            memTotal = h.optLong("mem_total", 0),
                            memUsed = h.optLong("mem_used", 0),
                            memPercent = h.optDouble("mem_percent", 0.0).toFloat(),
                            diskTotal = h.optLong("disk_total", 0),
                            diskUsed = h.optLong("disk_used", 0),
                            diskPercent = h.optDouble("disk_percent", 0.0).toFloat(),
                            uptimeSeconds = h.optLong("uptime_seconds", 0),
                            processCount = h.optInt("process_count", 0),
                            sdkInt = h.optInt("sdk_int", 0)
                        )
                    }
                } finally { hConn.disconnect() }
            } catch (_: Throwable) {}

            status
        } catch (t: Throwable) {
            null
        }
    }

    private suspend fun pingHttp(device: DeviceEntity): Boolean = withContext(Dispatchers.IO) {
        if (device.channel != "HTTP") return@withContext false
        try {
            val conn = URL("http://${hostWithPort(device.address)}/health").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 2000
                conn.readTimeout = 2000
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            false
        }
    }
}
