package com.pyassist.trigger.http

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import com.pyassist.data.NetTokenStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLConnection
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.UUID

/**
 * HTTP 局域网触发服务（⚠️ 文档外新增触发源）：主进程内嵌的极简 HTTP 服务
 * （手写 ServerSocket，不引第三方库），供局域网内其他设备经 HTTP 直接按 scriptId 唤起脚本
 * （不落 triggers 表，run_logs.triggerType=HTTP）。
 *
 * 接口契约：
 * - `POST /run/<scriptId>`：立即执行该脚本。body（可选 JSON 对象）与 query 参数并入 extras，
 *   脚本内 intent_extra() 读到 {"trigger":"http", ...传入参数}（trigger=http 固定不可覆盖）。
 *   成功 200 {"ok":true,"logId":N}；脚本不存在 404 {"ok":false}。
 * - `GET /api/capabilities`（Step 34）：已暴露脚本清单
 *   {"ok":true,"device":"...","items":[{"exposeName","uuid","name","description"}]}。
 *   Step 44：items 逐项可追加 `params`（参数表单 schema，无参数脚本不出现）。
 * - `POST /call/<exposeName或uuid>`（Step 34）：按别名/uuid 调用**已暴露**脚本，
 *   参数合并规则同 /run，extras 另带 call=<调用时用的 key>；未暴露/不存在 404 {"ok":false,"error":"not_exposed"}。
 *   query 带 `wait=1&timeout=N`（秒，默认 30，上限 120）时同步等待执行落定，
 *   响应升级为 {"ok":true,"logId":N,"status":"SUCCESS|...","finishedAt":N,"output":"尾部截断"}。
 * - `GET /api/runlog/<logId>`（Step 34）：查询一次运行的状态与输出尾部，404 = 日志不存在。
 *   Step 41：响应尾部追加产物回传字段——`result_text`（≤4KB）与 `artifacts`（name/mime/size/path，
 *   ≤256KB 内联 data_base64，超限只给元数据走 /api/files/download 自取）；无产物两字段均不出现。
 * - `GET /api/scenes`（场景模式）：场景清单 {"ok":true,"items":[{"id","name","icon","actionCount"}]}。
 * - `POST /api/scenes/<id>/run`：同步执行场景（动作顺序执行、单动作失败不中断，整体上限 120s），
 *   返回 {"ok":全部动作成功,"scene":"<name>","results":[{"type","ok","detail"}...],"durationMs":N}；
 *   id 不存在 404 {"ok":false,"error":"scene_not_found"}。
 * - `GET /api/files/download?path=<相对workspace>`（Step 41）：带路径围栏的文件下载（大产物二次拉取通道），
 *   403 bad_path 穿越 / 404 not_found。
 * - `GET /backup/latest`（P2 备份导出到电脑）：最近一份全量备份（.pabackup）文件流，
 *   Content-Disposition 带文件名；支持 ?token= 兜底（浏览器带不了 Authorization 头）；
 *   404 no_backup / 503 no_storage_permission。
 * - `GET /health`：探活，固定 200 {"ok":true}（不要求鉴权，方便局域网工具探活）。
 * - `POST /pair`（Step 38，docs/设备双向绑定方案.md）：设备双向配对，**除 /health 外唯一免 token 接口**，
 *   配对码本身就是凭证。body {"pin":"6位数字","device":{name,host,port,token}}；
 *   校验通过则对方设备信息幂等落库（按 host:port）并 200 回包本机设备信息，一次往返双向注册完成。
 *   配对码由 UI「我显示配对码」主动生成：5 分钟有效、一次性（成功即作废）、连错 5 次作废；
 *   错误码 403 码错误 / 410 码过期或已使用 / 429 尝试超限 / 503 未在配对 / 400 请求体非法。
 * - token 鉴权（分权多 token，凭证事实源 = data/NetTokenStore）：请求必须带 `Authorization: Bearer <token>`，
 *   本口 token 优先，落空再试旧共用 token（兼容存量客户端）；两路皆空 = 拒绝（fail-closed）。
 *   /health、/pair 免鉴权。
 *
 * 运行在主进程：主进程被杀服务即下线（HyperOS 后台限制明显，需保活措施缓解）。
 * 绑定地址可在 API Key 管理页切换（默认 0.0.0.0 局域网全网卡；仅本机 = 127.0.0.1），仅供局域网使用，
 * 勿在公网环境暴露端口。
 */
object HttpTriggerServer {

    /** 监听端口（固定；UI 展示与 curl 示例用）。 */
    const val PORT = 8765

    private const val TAG = "HttpTriggerServer"
    private const val PREFS_NAME = "http_trigger"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TOKEN = "token"

    /** 文件共享根目录 prefs 键（互联设置「远程文件访问」可配；空=默认共享存储根）。 */
    const val KEY_FS_ROOT = "fs_root"

    /** 防御性上限：请求头行数 / 请求行长度 / body 字节数（局域网自用，足够且防呆）。 */
    private const val MAX_HEADER_LINES = 64
    private const val MAX_LINE_CHARS = 8192
    private const val MAX_BODY_BYTES = 64 * 1024
    private const val SOCKET_TIMEOUT_MS = 10_000

    /** /api/runlog 与 /call wait 模式回传的 output 尾部最大字符数。 */
    private const val MAX_OUTPUT_RETURN_CHARS = 8192

    /** /api/scenes/<id>/run 整体时间预算（同步执行上限；单动作上限见 SceneExecutor）。 */
    private const val SCENE_RUN_BUDGET_MS = 120_000L

    /** Step 41 产物回传：≤256KB 内联 data_base64；result_text 上限 4KB；下载端点单文件流式上限 64MB（防呆）。 */
    private const val MAX_ARTIFACT_INLINE_BYTES = 256 * 1024L
    private const val MAX_RESULT_TEXT_CHARS = 4096
    private const val MAX_DOWNLOAD_BYTES = 64 * 1024 * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** 服务是否在运行（UI 状态展示用）。 */
    @Volatile
    var running = false
        private set

    /** 最近一次启动失败原因（如端口被占用）；null 表示无异常。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 服务配置 SharedPreferences（enabled/token）。 */
    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 服务开关（默认开：随主进程启动即提供服务）。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    /** 开关服务：写 prefs 并立即启动/停止。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context.applicationContext) else stop()
    }

    /**
     * 旧共用 token（历史唯一凭证，现为 NetTokenStore 的全口兜底键）：空串 = 不设防。
     * 首次读取（键从未写过）时自动生成并持久化一个随机 token——默认安全，不再裸奔；
     * 用户显式「清除」后写入空串，含「明确不设防」语义，不再自动生成。
     * 分权后新代码请用 NetTokenStore.tokenFor(port)；本访问器保留给兼容兜底与配对回包。
     */
    fun token(context: Context): String {
        val p = prefs(context.applicationContext)
        if (!p.contains(KEY_TOKEN)) {
            val generated = generateToken()
            p.edit().putString(KEY_TOKEN, generated).apply()
            return generated
        }
        return p.getString(KEY_TOKEN, "").orEmpty()
    }

    /** 设置/清除旧共用 token（传空串 = 清除）。改动对后续请求立即生效（逐请求读 prefs）。 */
    fun setToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_TOKEN, token).apply()
    }

    /** 生成随机 token（UUID 去横线，32 位十六进制）。 */
    fun generateToken(): String = UUID.randomUUID().toString().replace("-", "")

    /** 从 Authorization 头取呈上的 token（仅认 "Bearer " 前缀；空头/非 Bearer = null）。 */
    private fun presentedBearer(authorization: String): String? =
        if (authorization.startsWith("Bearer ")) authorization.removePrefix("Bearer ") else null

    // ─── Step 38：设备双向绑定（配对码生命周期） ───

    /** 配对窗口状态（Step 38）：null = 未在配对。配对码 5 分钟有效、一次性、连错 5 次作废。 */
    data class PairingState(
        val pin: String,
        val expiresAt: Long,
        val attemptsLeft: Int,
        val status: PairStatus,
        val peerName: String = "" // SUCCESS 时填入对方设备名，供展示方弹窗显示
    )

    /** 配对窗口状态机：等待输入 → 成功 / 过期 / 作废（终态保持到弹窗关闭或重新生成）。 */
    enum class PairStatus { WAITING, SUCCESS, EXPIRED, EXHAUSTED }

    private const val PIN_TTL_MS = 5 * 60 * 1000L
    private const val PIN_MAX_ATTEMPTS = 5

    private val pinRandom = SecureRandom()

    private val _pairingState = MutableStateFlow<PairingState?>(null)

    /** 配对窗口状态流（设备管理页「我显示配对码」弹窗观察用；与 /pair 请求路径共用同一份状态）。 */
    val pairingState: StateFlow<PairingState?> = _pairingState.asStateFlow()

    /** 发起配对：生成 6 位配对码并开启 5 分钟窗口。重复调用 = 作废旧码换新码。 */
    fun startPairing() {
        _pairingState.value = PairingState(
            pin = "%06d".format(pinRandom.nextInt(1_000_000)),
            expiresAt = System.currentTimeMillis() + PIN_TTL_MS,
            attemptsLeft = PIN_MAX_ATTEMPTS,
            status = PairStatus.WAITING
        )
        Log.i(TAG, "配对窗口已开启（5 分钟有效）")
    }

    /** 关闭配对窗口（弹窗关闭时调用）；此后 /pair 一律 503。 */
    fun cancelPairing() {
        _pairingState.value = null
    }

    /** 到时翻转（展示方弹窗倒计时每秒调用一次；/pair 请求路径上也会惰性判过期）。 */
    fun expirePairingIfDue() {
        val s = _pairingState.value ?: return
        if (s.status == PairStatus.WAITING && System.currentTimeMillis() > s.expiresAt) {
            _pairingState.value = s.copy(status = PairStatus.EXPIRED)
        }
    }

    /** 本机局域网 IPv4（取第一个非回环 IPv4；取不到回退 127.0.0.1）。 */
    fun localIpAddress(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            for (iface in ifaces.toList()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "获取本机 IP 失败", t)
        }
        return "127.0.0.1"
    }

    /** 启动服务（幂等）。主进程 Application.onCreate 与 UI 开关调用。绑定地址启动时读 NetTokenStore（改开关需重启生效）。 */
    @Synchronized
    fun start(context: Context) {
        if (running) return
        val appCtx = context.applicationContext
        val bindHost = NetTokenStore.bindFor(appCtx, NetTokenStore.NetPort.HTTP_TRIGGER).host
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindHost, PORT))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "HTTP 触发服务启动失败（端口 $PORT 被占用？）", t)
            lastError = t.message ?: t.javaClass.simpleName
            return
        }
        serverSocket = ss
        running = true
        lastError = null
        // Step 43：HTTP 服务上线即向局域网广播自己（mDNS）；仅本机绑定时不广播（局域网本就到不了）
        if (bindHost == NetTokenStore.BindAddr.LAN.host) NsdLan.registerService(appCtx)
        Log.i(TAG, "HTTP 触发服务已启动，监听 $bindHost:$PORT")
        scope.launch {
            while (isActive) {
                val socket = try {
                    ss.accept()
                } catch (e: SocketException) {
                    break // stop() 关闭了 ServerSocket，正常退出
                } catch (t: Throwable) {
                    if (isActive) Log.e(TAG, "accept 失败", t)
                    break
                }
                launch { handleConnection(appCtx, socket) }
            }
            // 仅当当前循环仍持有最新 ServerSocket 时才更新状态：
            // stop→start 快速连打时旧循环退出不得把新服务的运行标记清掉
            if (serverSocket === ss) running = false
            Log.i(TAG, "HTTP 触发服务已停止")
        }
    }

    /** 停止服务（幂等）。 */
    @Synchronized
    fun stop() {
        NsdLan.unregisterService() // Step 43：HTTP 服务下线同步撤下 mDNS 广播
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        running = false
    }

    /** 处理一个连接：读请求行 + 请求头 + body（按 Content-Length），路由后响应并关闭。 */
    private suspend fun handleConnection(context: Context, socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.use { s ->
                val input = s.getInputStream()
                val output = s.getOutputStream()

                val requestLine = readLine(input)
                val parts = requestLine?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
                if (parts.size < 2) {
                    respond(output, 400, """{"ok":false}""")
                    return@use
                }
                val method = parts[0].uppercase()
                val target = parts[1]

                var contentLength = 0
                var authorization = ""
                var rangeHeader: String? = null
                var headerLines = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (++headerLines > MAX_HEADER_LINES) break
                    val idx = line.indexOf(':')
                    if (idx <= 0) continue
                    when (line.substring(0, idx).trim().lowercase()) {
                        "content-length" -> contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                        "authorization" -> authorization = line.substring(idx + 1).trim()
                        "range" -> rangeHeader = line.substring(idx + 1).trim()
                    }
                }

                var body = ""
                if (contentLength > 0) {
                    if (contentLength > MAX_BODY_BYTES) {
                        respond(output, 413, """{"ok":false}""")
                        return@use
                    }
                    body = readFully(input, contentLength)
                }

                route(context, method, target, authorization, body, output, rangeHeader)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "连接处理异常: $t")
        }
    }

    /** 路由：GET /health 探活；POST /pair 设备配对（免 token）；GET /status 状态看板；GET /api/health/detail 设备详情（均需 token）；POST /event/<topic> 跨设备事件注入；POST /run/<id> 鉴权后 fire；其余 404。 */
    private suspend fun route(
        context: Context,
        method: String,
        target: String,
        authorization: String,
        body: String,
        output: OutputStream,
        rangeHeader: String? = null
    ) {
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")

        // 分权多 token：本口（http_trigger）优先，落空再试旧共用 token（NetTokenStore.accept 语义）
        // /health 探活与 /pair 配对在下方各自处理，其余端点一律过 authed
        val presented = presentedBearer(authorization)
        val authed = NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.HTTP_TRIGGER, presented)

        if (method == "GET" && path == "/health") {
            respond(output, 200, """{"ok":true}""")
            return
        }
        if (method == "GET" && path == "/api/health/detail") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val bm2 = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            val bat2 = bm2?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val plugged = bm2?.isCharging ?: false
            val running2 = try { EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java).executionBus().runningScriptName.value } catch (_: Throwable) { null }
            val stat2 = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val dTotal = stat2.totalBytes; val dUsed = dTotal - stat2.availableBytes; val dPct = if (dTotal > 0) (dUsed * 100.0 / dTotal) else 0.0
            val am2 = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val mi2 = android.app.ActivityManager.MemoryInfo(); am2?.getMemoryInfo(mi2)
            val mTotal = mi2.totalMem; val mAvail = mi2.availMem; val mPct = if (mTotal > 0) ((mTotal - mAvail) * 100.0 / mTotal) else 0.0
            respond(output, 200, JSONObject()
                .put("ok", true).put("device", android.os.Build.MODEL ?: "unknown").put("time", System.currentTimeMillis())
                .put("battery", bat2).put("battery_plugged", plugged).put("running", running2 ?: JSONObject.NULL)
                .put("cpu_count", Runtime.getRuntime().availableProcessors())
                .put("mem_total", mTotal).put("mem_used", mTotal - mAvail).put("mem_percent", String.format("%.1f", mPct).toDouble())
                .put("disk_total", dTotal).put("disk_used", dUsed).put("disk_percent", String.format("%.1f", dPct).toDouble())
                .put("sdk_int", android.os.Build.VERSION.SDK_INT).toString())
            return
        }

        // Step 38：设备配对（除 /health 外唯一免 token 接口，配对码即凭证）
        if (method == "POST" && path == "/pair") {
            handlePair(context, body, output)
            return
        }

        // Step 32：/status（状态看板）与 /event（跨设备事件总线）均需 token（authed 已在上方统一计算）

        if (method == "GET" && path == "/status") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            respond(output, 200, statusJson(context))
            return
        }

        val eventMatch = Regex("^/event/([A-Za-z0-9_.\\-一-鿿]+)$").matchEntire(path)
        if (method == "POST" && eventMatch != null) {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val topic = urlDecode(eventMatch.groupValues[1])
            // data 取 body JSON 的 "data" 字段，否则退到 query 的 data= 参数
            var data: Any? = null
            if (body.isNotBlank()) {
                try {
                    val obj = JSONObject(body)
                    if (obj.has("data")) data = obj.opt("data")
                } catch (t: Throwable) {
                    Log.w(TAG, "event body 非 JSON，按纯文本 data: $t")
                    data = body
                }
            }
            if (data == null) {
                // query 已剥掉前导 ?，data 可能在首位，故用 (?:^|&) 而非 [?&]
                val q = Regex("(?:^|&)data=([^&]*)").find(query)
                if (q != null) data = urlDecode(q.groupValues[1])
            }
            EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
                .pyEventDispatcher().fireExternal(topic, data, "http_remote")
            Log.i(TAG, "HTTP 事件注入 topic=$topic data=$data")
            respond(output, 200, """{"ok":true}""")
            return
        }

        // ─── Step 34：脚本能力暴露（白名单模型，仅已暴露脚本可见） ───

        if (method == "GET" && path == "/api/capabilities") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            respond(output, 200, capabilitiesJson(context))
            return
        }

        // 文件下载：路径围栏防目录穿越。根目录可配（互联设置 fs_root，默认共享存储根；
        // 产物回传通道兼容：outbox/ 前缀仍解析到 workspace 根）
        if (method == "GET" && path == "/api/files/download") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            // query 已剥掉前导 ?，path 可能在首位，故用 (?:^|&) 而非 [?&]
            val rel = Regex("(?:^|&)path=([^&]*)").find(query)?.let { urlDecode(it.groupValues[1]) }.orEmpty()
            serveSharedFile(context, rel, output, rangeHeader)
            return
        }

        // 目录浏览：列出可配根下的目录内容（远程文件功能的数据源）
        if (method == "GET" && path == "/api/files/list") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val rel = Regex("(?:^|&)path=([^&]*)").find(query)?.let { urlDecode(it.groupValues[1]) }.orEmpty()
            serveSharedList(context, rel, output)
            return
        }

        // P2 备份导出到电脑：最近一份全量备份文件流。
        // 鉴权沿用 Bearer；浏览器/下载工具带不了头时用 ?token= 兜底（与互联设置的既有约定一致）。
        if (method == "GET" && path == "/backup/latest") {
            val qToken = Regex("(?:^|&)token=([^&]*)").find(query)?.let { urlDecode(it.groupValues[1]) }
            if (!authed && !NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.HTTP_TRIGGER, qToken)) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            serveLatestBackup(output)
            return
        }

        val runlogMatch = Regex("^/api/runlog/(\\d+)$").matchEntire(path)
        if (method == "GET" && runlogMatch != null) {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val logId = runlogMatch.groupValues[1].toLong()
            val log = EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
                .runLogDao().getById(logId)
            if (log == null) {
                respond(output, 404, """{"ok":false,"error":"log_not_found"}""")
            } else {
                respond(output, 200, runlogJson(context, log))
            }
            return
        }

        // ─── 场景模式：命名动作组合的列表与同步执行（SceneExecutor：顺序执行、单动作失败不中断） ───

        if (method == "GET" && path == "/api/scenes") {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            respond(output, 200, scenesJson(context))
            return
        }

        val sceneRunMatch = Regex("^/api/scenes/(\\d+)/run$").matchEntire(path)
        if (method == "POST" && sceneRunMatch != null) {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val sceneId = sceneRunMatch.groupValues[1].toLong()
            val result = EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
                .sceneExecutor().runScene(sceneId, SCENE_RUN_BUDGET_MS)
            if (result == null) {
                respond(output, 404, """{"ok":false,"error":"scene_not_found"}""")
            } else {
                Log.i(TAG, "HTTP 场景执行 id=$sceneId ok=${result.ok} 动作数=${result.results.size}")
                respond(output, 200, sceneRunJson(result))
            }
            return
        }

        val callMatch = Regex("^/call/([A-Za-z0-9_.\\-]+)$").matchEntire(path)
        if (method == "POST" && callMatch != null) {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val key = urlDecode(callMatch.groupValues[1])
            val entryPoint = EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
            val script = entryPoint.scriptDao().findExposedByKey(key)
            if (script == null) {
                respond(output, 404, """{"ok":false,"error":"not_exposed"}""")
                return
            }
            // query 参数先入，body JSON 键值覆盖同名 query；trigger=http 固定最后写入不可覆盖
            val extras = LinkedHashMap<String, String>()
            mergeQuery(query, extras)
            mergeJsonBody(body, extras)
            extras["call"] = key
            extras[TriggerManager.KEY_TRIGGER] = TriggerManager.TRIGGER_HTTP
            val logId = entryPoint.triggerManager().fire(context, script.id, TriggerManager.TYPE_HTTP, extras)
            Log.i(TAG, "HTTP 能力调用 key=$key scriptId=${script.id} logId=$logId extras=$extras")

            // wait=1 时同步轮询 run_logs 直到落定（每连接一协程，挂起无压力）
            // 注意 query 已剥掉前导 ?，参数可能在首位——正则用 (?:^|&) 而非 [?&]
            val wait = Regex("(?:^|&)wait=([^&]*)").find(query)?.let { urlDecode(it.groupValues[1]) }
            if (wait == "1" || wait == "true") {
                val timeoutSec = (Regex("(?:^|&)timeout=(\\d+)").find(query)?.groupValues?.get(1)?.toIntOrNull() ?: 30)
                    .coerceIn(1, 120)
                val deadline = System.currentTimeMillis() + timeoutSec * 1000L
                var log = entryPoint.runLogDao().getById(logId)
                while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(400)
                    log = entryPoint.runLogDao().getById(logId)
                }
                if (log == null) {
                    respond(output, 200, """{"ok":true,"logId":$logId,"status":"UNKNOWN"}""")
                } else {
                    respond(output, 200, runlogJson(context, log))
                }
            } else {
                respond(output, 200, """{"ok":true,"logId":$logId}""")
            }
            return
        }

        val runMatch = Regex("^/run/(\\d+)$").matchEntire(path)
        if (method == "POST" && runMatch != null) {
            if (!authed) {
                respond(output, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }
            val scriptId = runMatch.groupValues[1].toLong()
            val entryPoint = EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
            if (entryPoint.scriptRepository().getById(scriptId) == null) {
                respond(output, 404, """{"ok":false}""")
                return
            }
            // query 参数先入，body JSON 键值覆盖同名 query；trigger=http 固定最后写入不可覆盖
            val extras = LinkedHashMap<String, String>()
            mergeQuery(query, extras)
            mergeJsonBody(body, extras)
            extras[TriggerManager.KEY_TRIGGER] = TriggerManager.TRIGGER_HTTP
            val logId = entryPoint.triggerManager().fire(context, scriptId, TriggerManager.TYPE_HTTP, extras)
            Log.i(TAG, "HTTP 触发 scriptId=$scriptId logId=$logId extras=$extras")
            respond(output, 200, """{"ok":true,"logId":$logId}""")
            return
        }

        respond(output, 404, """{"ok":false}""")
    }

    /**
     * 处理 POST /pair（Step 38，免 token）：校验配对码 → 对方设备信息幂等落库 → 回包本机信息。
     * 状态读改写全部收在 synchronized 块内（一次性作废与错码计数的并发安全）；DB 落库放锁外。
     * 请求体非法直接 400，不消耗错码次数。
     */
    private suspend fun handlePair(context: Context, body: String, output: OutputStream) {
        val req = try {
            JSONObject(body)
        } catch (_: Throwable) {
            null
        }
        val dev = req?.optJSONObject("device")
        val pin = req?.optString("pin")?.trim().orEmpty()
        val peerHost = dev?.optString("host")?.trim().orEmpty()
        if (req == null || dev == null || !pin.matches(Regex("\\d{6}")) || peerHost.isEmpty()) {
            respond(output, 400, """{"ok":false,"error":"bad_request"}""")
            return
        }

        val result: Pair<Int, String?> = synchronized(this) {
            val s = _pairingState.value
            when {
                s == null -> 503 to "pairing_not_active"
                s.status == PairStatus.SUCCESS -> 410 to "pin_used"
                s.status == PairStatus.EXPIRED -> 410 to "pin_expired"
                s.status == PairStatus.EXHAUSTED -> 429 to "attempts_exceeded"
                System.currentTimeMillis() > s.expiresAt -> {
                    _pairingState.value = s.copy(status = PairStatus.EXPIRED)
                    410 to "pin_expired"
                }
                pin != s.pin -> {
                    val left = s.attemptsLeft - 1
                    _pairingState.value = s.copy(
                        attemptsLeft = left,
                        status = if (left <= 0) PairStatus.EXHAUSTED else PairStatus.WAITING
                    )
                    if (left <= 0) 429 to "attempts_exceeded" else 403 to "pin_invalid"
                }
                else -> {
                    _pairingState.value = s.copy(
                        status = PairStatus.SUCCESS,
                        peerName = dev.optString("name").trim()
                    )
                    200 to null
                }
            }
        }
        if (result.first != 200) {
            Log.w(TAG, "/pair 拒绝：${result.first} ${result.second}（from $peerHost）")
            respond(output, result.first, """{"ok":false,"error":"${result.second}"}""")
            return
        }

        val peerName = dev.optString("name").trim().ifEmpty { "未知设备" }
        val peerPort = dev.optInt("port", PORT).let { if (it in 1..65535) it else PORT }
        val peerToken = dev.optString("token")
        EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java)
            .deviceRepository().upsertPaired(peerName, peerHost, peerPort, peerToken)
        Log.i(TAG, "配对成功：$peerName（$peerHost:$peerPort）已写入设备注册表")
        respond(output, 200, ownDeviceJson(context))
    }

    /** 本机设备信息 JSON（/pair 成功响应体）：name/host/port/token 四元组，对方凭此回调本机。
     *  token 发本口（http_trigger）分权 token——对方后续只调本服务（/status、/call 等），无需给兜底凭证。 */
    private fun ownDeviceJson(context: Context): String =
        JSONObject()
            .put("ok", true)
            .put(
                "device",
                JSONObject()
                    .put("name", android.os.Build.MODEL ?: "unknown")
                    .put("host", localIpAddress())
                    .put("port", PORT)
                    .put("token", NetTokenStore.tokenFor(context, NetTokenStore.NetPort.HTTP_TRIGGER))
            )
            .toString()

    /** 状态看板 JSON（Step 32）：设备名/电量/正在运行的脚本/时间戳，供其他设备拉取。 */
    private fun statusJson(context: Context): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        val battery = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val running = try {
            EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
                .executionBus().runningScriptName.value
        } catch (t: Throwable) {
            null
        }
        return JSONObject()
            .put("ok", true)
            .put("device", android.os.Build.MODEL ?: "unknown")
            .put("battery", battery)
            .put("running", running ?: JSONObject.NULL)
            .put("time", System.currentTimeMillis())
            .put("wsPort", com.pyassist.webide.WebIdeServer.PORT)
            .put("fileService", com.pyassist.webide.WebIdeServer.isFileServiceEnabled(context))
            .toString()
    }

    /** 能力清单 JSON（Step 34）：已暴露脚本的别名/uuid/显示名/描述。
     *  Step 44：逐项追加 `params`（参数表单 schema，docs/参数表单化方案.md）——现扫脚本源码现算，
     *  无参数脚本该字段不出现；老调用方忽略未知字段，协议向后兼容。 */
    private suspend fun capabilitiesJson(context: Context): String {
        val entryPoint = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
        val exposed = entryPoint.scriptDao().getExposed()
        val repo = entryPoint.scriptRepository()
        val items = org.json.JSONArray()
        exposed.forEach { s ->
            val item = JSONObject()
                .put("exposeName", s.exposeName)
                .put("uuid", s.uuid)
                .put("name", s.name)
                .put("description", s.description)
            val params = com.pyassist.data.ScriptParamExtractor.extract(repo.readContent(s.id))
            if (params.isNotEmpty()) {
                item.put("params", org.json.JSONArray().also { arr -> params.forEach { arr.put(it.toJson()) } })
            }
            items.put(item)
        }
        return JSONObject()
            .put("ok", true)
            .put("device", android.os.Build.MODEL ?: "unknown")
            .put("items", items)
            .toString()
    }

    /** 运行日志 JSON（Step 34）：/api/runlog 与 /call wait 模式共用；output 只回尾部防爆响应体。
     *  Step 41：尾部追加产物回传字段（result_text / artifacts，无产物时两字段均不出现，旧调用方零影响）。 */
    private fun runlogJson(context: Context, log: com.pyassist.data.db.RunLogEntity): String {
        val obj = JSONObject()
            .put("ok", true)
            .put("logId", log.id)
            .put("scriptId", log.scriptId)
            .put("status", log.status)
            .put("startedAt", log.startedAt)
            .put("finishedAt", log.finishedAt)
            .put("output", log.output.takeLast(MAX_OUTPUT_RETURN_CHARS))
        appendArtifacts(context, log.id, obj)
        return obj.toString()
    }

    /** 场景清单 JSON（GET /api/scenes）：id/name/icon/actionCount（动作数按 actionsJson 现解析）。 */
    private suspend fun scenesJson(context: Context): String {
        val dao = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
            .sceneDao()
        val items = JSONArray()
        dao.getAll().forEach { s ->
            items.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("icon", s.icon)
                    .put("actionCount", com.pyassist.scene.SceneAction.parseList(s.actionsJson).size)
            )
        }
        return JSONObject().put("ok", true).put("items", items).toString()
    }

    /** 场景执行结果 JSON（POST /api/scenes/<id>/run）：ok=全部动作成功，results 逐动作 {type,ok,detail}。 */
    private fun sceneRunJson(r: com.pyassist.scene.SceneExecutor.SceneRunResult): String {
        val arr = JSONArray()
        r.results.forEach { o ->
            arr.put(JSONObject().put("type", o.type).put("ok", o.ok).put("detail", o.detail))
        }
        return JSONObject()
            .put("ok", r.ok)
            .put("scene", r.sceneName)
            .put("results", arr)
            .put("durationMs", r.durationMs)
            .toString()
    }

    /**
     * Step 41 产物回传（P2 根解析走 ArtifactRoots：新 `<ws>/artifacts/outbox` + 旧根兜底）：
     * _result.txt → result_text（≤4KB），其余文件 → artifacts 数组（name/mime/size/path；
     * ≤256KB 内联 data_base64 一次往返拿到，超限只给元数据，调用方按 path 走 /api/files/download 自取）。
     */
    private fun appendArtifacts(context: Context, logId: Long, obj: JSONObject) {
        val appCtx = context.applicationContext
        val dir = com.pyassist.data.ArtifactRoots.resolveDir(
            appCtx.filesDir, com.pyassist.data.WorkspaceManager.rootOf(appCtx), logId
        ) ?: return
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) return
        val artifacts = JSONArray()
        files.forEach { f ->
            if (f.name == "_result.txt") {
                val text = f.readText(Charsets.UTF_8).take(MAX_RESULT_TEXT_CHARS).trimEnd()
                if (text.isNotEmpty()) obj.put("result_text", text)
            } else {
                val item = JSONObject()
                    .put("name", f.name)
                    .put("mime", URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream")
                    .put("size", f.length())
                    .put("path", "outbox/$logId/${f.name}")
                if (f.length() <= MAX_ARTIFACT_INLINE_BYTES) {
                    item.put("data_base64", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
                }
                artifacts.put(item)
            }
        }
        if (artifacts.length() > 0) obj.put("artifacts", artifacts)
    }

    /** 文件共享根目录（互联设置可配；默认共享存储根 /storage/emulated/0，与桌面端默认 ~ 对齐「整机可浏览」语义）。 */
    internal fun fsRoot(context: Context): File {
        val custom = prefs(context).getString(KEY_FS_ROOT, "")?.trim().orEmpty()
        return if (custom.isNotEmpty()) File(custom)
        else File(android.os.Environment.getExternalStorageDirectory().absolutePath)
    }

    /**
     * GET /api/files/download —— 以可配共享根为围栏的文件下载（断点续传见下）。
     * 403 bad_path（穿越/越界/目录） / 404 not_found / 200 原始字节流。
     * 产物回传兼容：outbox/ 前缀经 ArtifactRoots 解析（新 `<ws>/artifacts/outbox` + 旧根兜底，不受共享根配置影响）；
     * 其余工作区相对路径跟随当前工作区根（旧 filesDir/workspace 兜底）。
     */
    private fun serveSharedFile(context: Context, rel: String, output: OutputStream, rangeHeader: String? = null) {
        val appCtx = context.applicationContext
        val root = fsRoot(context).canonicalFile
        var target = File(root, rel).canonicalFile
        val wsRoot = com.pyassist.data.WorkspaceManager.rootOf(appCtx).canonicalFile
        val legacyWs = File(appCtx.filesDir, "workspace").canonicalFile
        if (rel.startsWith("outbox/")) {
            // 产物：outbox/<logId>/<name> 两段解析（新根优先旧根兜底）；非法形态不进链
            val parts = rel.removePrefix("outbox/").split("/")
            val logId = parts.getOrNull(0)?.toLongOrNull()
            val name = parts.getOrNull(1)
            if (logId != null && name != null && parts.size == 2) {
                com.pyassist.data.ArtifactRoots.resolveFile(appCtx.filesDir, wsRoot, logId, name)
                    ?.let { target = it.canonicalFile }
            }
        } else if (!target.exists() && rel.isNotBlank()) {
            // 工作区相对路径：当前根优先，旧 filesDir/workspace 兜底（只读兼容）
            for (base in listOf(wsRoot, legacyWs)) {
                val cand = File(base, rel).canonicalFile
                if (cand.path.startsWith(base.path + File.separator) && cand.exists()) {
                    target = cand
                    break
                }
            }
        }
        val insideRoot = target.path.startsWith(root.path + File.separator) ||
            target.path.startsWith(wsRoot.path + File.separator) ||
            target.path.startsWith(legacyWs.path + File.separator)
        if (rel.isBlank() || !insideRoot || target.isDirectory) {
            respond(output, 403, """{"ok":false,"error":"bad_path"}""")
            return
        }
        if (!target.isFile || target.length() > MAX_DOWNLOAD_BYTES) {
            respond(output, 404, """{"ok":false,"error":"not_found"}""")
            return
        }
        serveFileContent(target, output, rangeHeader)
    }

    /** 文件内容输出（200 全量 / 206 断点续传），原 serveWorkspaceFile 的传输部分拆出。 */
    private fun serveFileContent(target: File, output: OutputStream, rangeHeader: String? = null) {
        val mime = URLConnection.guessContentTypeFromName(target.name) ?: "application/octet-stream"
        val total = target.length()

        // 断点续传：解析 Range: bytes=start-end（end 可省=到末尾；suffix 形式 -N 不支持）
        var start = 0L
        var end = total - 1
        var partial = false
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").trim().substringBefore(',')
            val dash = spec.indexOf('-')
            if (dash > 0) {
                val s = spec.substring(0, dash).toLongOrNull()
                val e = spec.substring(dash + 1).toLongOrNull()
                if (s != null && s >= 0 && s < total) {
                    start = s
                    end = if (e != null) minOf(e, total - 1) else total - 1
                    partial = start > 0 || end < total - 1
                }
            }
        }
        val length = end - start + 1
        val head = (if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n") +
            "Content-Type: $mime\r\n" +
            "Content-Length: $length\r\n" +
            (if (partial) "Content-Range: bytes $start-$end/$total\r\n" else "") +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        target.inputStream().use { ins ->
            if (start > 0) ins.skip(start)
            val buf = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0) {
                val n = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) break
                output.write(buf, 0, n)
                remaining -= n
            }
        }
        output.flush()
    }

    /** GET /api/files/list —— 列可配共享根下的目录（远程文件浏览数据源）；围栏同 download。 */
    private fun serveSharedList(context: Context, rel: String, output: OutputStream) {
        val root = fsRoot(context).canonicalFile
        val target = if (rel.isBlank()) root else File(root, rel).canonicalFile
        val inside = target.path == root.path || target.path.startsWith(root.path + File.separator)
        if (!inside || !target.isDirectory) {
            respond(output, 403, """{"ok":false,"error":"bad_path"}""")
            return
        }
        val arr = JSONArray()
        target.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))?.forEach { f ->
            arr.put(JSONObject()
                .put("name", f.name)
                .put("is_dir", f.isDirectory)
                .put("size", if (f.isFile) f.length() else 0)
                .put("mtime", f.lastModified()))
        }
        respond(output, 200, JSONObject().put("ok", true).put("path", rel).put("files", arr).toString())
    }

    /**
     * GET /backup/latest —— 最近一份全量备份的原始字节流（Content-Disposition 带文件名）。
     * 503 no_storage_permission（未授权所有文件访问）/ 404 no_backup（还没做过备份）。
     */
    private fun serveLatestBackup(output: OutputStream) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
            respond(output, 503, """{"ok":false,"error":"no_storage_permission"}""")
            return
        }
        val f = com.pyassist.data.FullBackupHelper.latestBackupFile()
        if (f == null || !f.isFile) {
            respond(output, 404, """{"ok":false,"error":"no_backup"}""")
            return
        }
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: ${f.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"${f.name}\"\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    /** 合并 query 参数（k=v&k2=v2，URL 解码）到 extras。 */
    private fun mergeQuery(query: String, out: MutableMap<String, String>) {
        if (query.isBlank()) return
        query.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val key = urlDecode(pair.substringBefore('='))
            if (key.isNotEmpty()) out[key] = urlDecode(pair.substringAfter('=', ""))
        }
    }

    /** 合并 body JSON 对象到 extras：字符串原样，数字/布尔 toString，null 跳过，非法 JSON 整体忽略。 */
    private fun mergeJsonBody(body: String, out: MutableMap<String, String>) {
        if (body.isBlank()) return
        try {
            val obj = JSONObject(body)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.get(key)
                when (value) {
                    JSONObject.NULL -> Unit
                    is String -> out[key] = value
                    else -> out[key] = value.toString()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "body 不是合法 JSON 对象，忽略: $t")
        }
    }

    private fun urlDecode(s: String): String = try {
        URLDecoder.decode(s, Charsets.UTF_8.name())
    } catch (_: Exception) {
        s
    }

    /** 按 Content-Length 读满 body；连接提前关闭抛 EOFException 走外层异常日志。 */
    private fun readFully(input: InputStream, length: Int): String {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) throw EOFException("body 未读满连接已关闭")
            off += n
        }
        return String(buf, Charsets.UTF_8)
    }

    /** 读一行（CRLF/LF 均可），去掉行尾 \r；连接关闭且无残留返回 null；超长截断防呆。 */
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length >= MAX_LINE_CHARS) break
        }
        return sb.toString()
    }

    /** 写 JSON 响应并关闭连接（Connection: close，不支持 keep-alive）。 */
    private fun respond(output: OutputStream, code: Int, body: String) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            410 -> "Gone"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }
}
