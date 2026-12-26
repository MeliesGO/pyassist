package com.pyassist.webide

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.pyassist.data.LogRepository
import com.pyassist.data.NetTokenStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.request.receive
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Web IDE 服务（主进程，Ktor CIO，端口 8766）：局域网浏览器里的 Monaco 编辑器，
 * 闭环 = 浏览器读写脚本 → WS 发 run → TriggerManager.fire 在 :py 进程执行 →
 * ExecutionBus 共享流把输出/终态实时推回浏览器终端。
 *
 * 接口契约：
 * - `GET /` → assets/webide/index.html；`GET /vs/...` → assets/webide/vs/ 静态文件
 *   （Monaco 由 <script>/<link> 标签加载，无法带 Authorization 头，故静态资源不鉴权）。
 * - `GET /api/scripts` → [{"id","name"}]；`GET /api/scripts/{id}/content` → {"content":"..."}；
 *   `PUT /api/scripts/{id}/content`（body {"content":"..."}）保存。/api 全部走 token 鉴权。
 * - WebApp 容器编辑：`GET /api/webapps` → 容器列表；`GET /api/webapps/{id}/files` → 容器内文本文件清单
 *   （跳 logs/、限文本扩展名与 2MB）；`GET /api/webapps/{id}/file?path=<rel>` 读、`POST /api/webapps/{id}/file`
 *   （body {"path","content"}）写——appId/相对路径双消毒 + canonical 容器内校验，防目录穿越。
 * - `WS /ws`：客户端发 {"type":"run","scriptId":N} → 立即回 {"type":"status","status":"RUNNING"}，
 *   随后按 ExecutionBus 共享流推 {"type":"output","tag":"OUT|ERR","text":...}，
 *   终态推 {"type":"status","status":"SUCCESS|FAILED|KILLED|TIMEOUT"} 后结束本次推送
 *   （WS 连接保持，可再次 run；同一连接同时只允许一个运行）。消息均附带 logId 字段。
 * - 鉴权（分权多 token，凭证事实源 = data/NetTokenStore）：/api 与 /ws 用 webide 键位 token，
 *   /mcp 用 mcp 键位 token；校验顺序 = 本口 token 优先，落空再试旧共用 token（HttpTriggerServer
 *   prefs 的 token 键，兼容存量客户端）；本口与旧共用皆空 = 不校验。静态资源不鉴权。
 *   ⚠️ 文档外决策：浏览器 WebSocket 不能自定义请求头，/ws 与 /mcp 额外接受 `?token=<token>` 查询参数。
 *
 * 运行在主进程：主进程被杀服务即下线。Web IDE 绑定地址可在 API Key 管理页切换（默认 0.0.0.0；
 * MCP 与之同 socket，其「仅本机」开关在 /mcp 路由层收口非回环来源）。仅供局域网使用，勿在公网环境暴露端口。
 */
object WebIdeServer {

    /** 监听端口（固定；8765 已被 HTTP 触发占用）。 */
    const val PORT = 8766

    private const val TAG = "WebIdeServer"
    private const val PREFS_NAME = "webide"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_FILE_SERVICE = "file_service"
    private const val KEY_MCP_MANAGE = "mcp_manage"

    /** 允许回源的静态文件扩展名 → Content-Type（白名单之外的扩展名一律 404）。 */
    private val STATIC_CONTENT_TYPES = mapOf(
        "js" to ContentType.Text.JavaScript.withCharset(Charsets.UTF_8),
        "css" to ContentType.Text.CSS.withCharset(Charsets.UTF_8),
        "html" to ContentType.Text.Html.withCharset(Charsets.UTF_8),
        "json" to ContentType.Application.Json,
        "map" to ContentType.Application.Json,
        "ttf" to ContentType("font", "ttf"),
        "wasm" to ContentType("application", "wasm")
    )

    @Volatile
    private var server: ApplicationEngine? = null

    /** 服务是否在运行（UI 状态展示用）。 */
    @Volatile
    var running = false
        private set

    /** 最近一次启动失败原因（如端口被占用）；null 表示无异常。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 服务配置 SharedPreferences（enabled；token 复用 HTTP 触发的，不在这里存）。 */
    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 服务开关（默认开：随主进程启动即提供服务）。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    /** 开关服务：写 prefs 并立即启动/停止。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context.applicationContext) else stop()
    }

    /** MCP 管理权限（默认关）：开启后 /mcp 才暴露 write_script/run_script/触发器增删等管理工具。
     *  只读与执行级工具不受影响（白名单模型不变）；tools/list 按开关动态过滤，调用侧再强制一次。 */
    fun isMcpManageEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_MCP_MANAGE, false)

    /** 开关 MCP 管理权限（即时生效，无需重启服务——逐请求读 prefs）。 */
    fun setMcpManageEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MCP_MANAGE, enabled).apply()
    }

    /** 启动服务（幂等）。主进程 Application.onCreate 与设置页开关调用。绑定地址启动时读 NetTokenStore（改开关需重启生效）。 */
    @Synchronized
    fun start(context: Context) {
        if (running) return
        val appCtx = context.applicationContext
        val bindHost = NetTokenStore.bindFor(appCtx, NetTokenStore.NetPort.WEBIDE).host
        // CIO 的 start(wait=false) 异步入监听，端口冲突不会同步抛出；先预绑定探测保证 UI 状态正确
        try {
            ServerSocket().use { it.bind(InetSocketAddress(bindHost, PORT)) }
        } catch (t: Throwable) {
            Log.e(TAG, "Web IDE 服务启动失败（端口 $PORT 被占用？）", t)
            lastError = t.message ?: t.javaClass.simpleName
            return
        }
        val srv = try {
            embeddedServer(CIO, host = bindHost, port = PORT) { module(appCtx) }.start(wait = false)
        } catch (t: Throwable) {
            Log.e(TAG, "Web IDE 服务启动失败", t)
            lastError = t.message ?: t.javaClass.simpleName
            return
        }
        server = srv
        running = true
        lastError = null
        Log.i(TAG, "Web IDE 服务已启动，监听 $bindHost:$PORT")
    }

    /** 停止服务（幂等）。 */
    @Synchronized
    fun stop() {
        try {
            server?.stop(500, 1000)
        } catch (_: Throwable) {
        }
        server = null
        running = false
        Log.i(TAG, "Web IDE 服务已停止")
    }

    private fun Application.module(appCtx: Context) {
        install(WebSockets) {
            pingPeriodMillis = 20_000
            timeoutMillis = 60_000
        }
        routing {
            // 静态资源：浏览器 <script>/<link> 无法带 Authorization 头，不鉴权
            get("/") { serveAsset(appCtx, call, "webide/index.html") }
            get("/canvas") { serveAsset(appCtx, call, "webide/canvas.html") }
            get("/vs/{path...}") {
                val segments = call.parameters.getAll("path").orEmpty()
                if (segments.isEmpty() || segments.any { it.isEmpty() || it.contains("..") }) {
                    call.respondText("not found", status = HttpStatusCode.NotFound)
                    return@get
                }
                serveAsset(appCtx, call, "webide/vs/" + segments.joinToString("/"))
            }

            get("/api/scripts") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val arr = JSONArray()
                ep.scriptRepository().observeAll().first().forEach {
                    arr.put(JSONObject().put("id", it.id).put("name", it.name))
                }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            // ─── MCP（Model Context Protocol）：手写 JSON-RPC 子集（B 方案，协议层见 McpServer.kt） ───
            // 已暴露脚本 = 动态工具；Streamable HTTP 无状态模式，POST 单端点，GET 回 405。
            post("/mcp") {
                // Origin 校验在鉴权之前：传输层防护，对非法来源一律 403（2025-11-25 spec MUST）
                if (!mcpOriginAllowed(call)) {
                    call.respondText(
                        """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Forbidden: Origin 不被允许"}}""",
                        ContentType.Application.Json, HttpStatusCode.Forbidden
                    )
                    return@post
                }
                // MCP 绑定地址「仅本机」开关：与 Web IDE 同 socket 无法独立 bind，路由层收口非回环来源
                if (!mcpRemoteAllowed(appCtx, call)) {
                    call.respondText(
                        """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Forbidden: MCP 仅本机访问"}}""",
                        ContentType.Application.Json, HttpStatusCode.Forbidden
                    )
                    return@post
                }
                if (!mcpAuthorized(appCtx, call)) return@post
                val (status, body) = mcpServer(appCtx).handle(call.receiveText())
                if (body == null) {
                    call.respondText("", status = HttpStatusCode.Accepted)
                } else {
                    call.respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(status))
                }
            }
            get("/mcp") {
                // 无状态模式不开 SSE 流（规范允许 405）
                call.respondText(
                    """{"jsonrpc":"2.0","error":{"code":-32600,"message":"GET 不支持（无状态模式，请用 POST）"}}""",
                    ContentType.Application.Json, HttpStatusCode.MethodNotAllowed
                )
            }

            get("/api/scripts/{id}/content") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null || ep.scriptRepository().getById(id) == null) {
                    call.respondText("""{"ok":false,"error":"脚本不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                val content = ep.scriptRepository().readContent(id)
                call.respondText(JSONObject().put("content", content).toString(), ContentType.Application.Json)
            }

            put("/api/scripts/{id}/content") {
                if (!requireAuth(appCtx, call)) return@put
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null || ep.scriptRepository().getById(id) == null) {
                    call.respondText("""{"ok":false,"error":"脚本不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@put
                }
                val content = try {
                    JSONObject(call.receiveText()).getString("content")
                } catch (t: Throwable) {
                    call.respondText("""{"ok":false,"error":"body 需为 {"content":"..."}"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@put
                }
                ep.scriptRepository().saveContent(id, content)
                Log.i(TAG, "Web IDE 保存脚本 id=$id（${content.length} 字符）")
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            // ===== 面板 API（面板2.0 P3：WebIDE 编辑 panel.json，保存后手机端轮询 lastModified 自动刷新）=====

            get("/api/panels") {
                if (!requireAuth(appCtx, call)) return@get
                val arr = JSONArray()
                com.pyassist.ui.panel.PanelDirs.scan(appCtx)
                    .forEach { (name, icon, file) ->
                        arr.put(JSONObject()
                            .put("name", name)
                            .put("icon", icon)
                            .put("path", file.absolutePath)
                            .put("isJson", file.extension == "json"))
                    }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            get("/api/panel/content") {
                if (!requireAuth(appCtx, call)) return@get
                // 安装目录白名单：新根 `<ws>/panels` + 旧根 filesDir/scripts（未迁存量只读兼容），防目录穿越
                val roots = listOf(
                    com.pyassist.ui.panel.PanelDirs.root(appCtx).canonicalFile,
                    com.pyassist.ui.panel.PanelDirs.legacyRoot(appCtx).canonicalFile
                )
                val file = call.request.queryParameters["path"]?.let { java.io.File(it) }
                val inside = file != null && roots.any { r -> file.canonicalFile.path.startsWith(r.path + java.io.File.separator) }
                if (file == null || !file.name.endsWith(".json") && !file.name.endsWith(".yaml") ||
                    !inside || !file.isFile
                ) {
                    call.respondText(
                        """{"ok":false,"error":"非法面板路径"}""",
                        ContentType.Application.Json, HttpStatusCode.BadRequest
                    )
                    return@get
                }
                call.respondText(JSONObject().put("content", file.readText()).toString(), ContentType.Application.Json)
            }

            post("/api/panel/content") {
                if (!requireAuth(appCtx, call)) return@post
                // 仅允许写新根 `<ws>/panels` 下的 panel.json（yaml 是迁移源，改了会被 json 遮蔽）
                val panelsRoot = com.pyassist.ui.panel.PanelDirs.root(appCtx).canonicalFile
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val path = body.optString("path")
                val content = body.optString("content")
                val file = if (path.isNotBlank()) java.io.File(path) else null
                if (file == null || file.name != "panel.json" ||
                    !file.canonicalFile.path.startsWith(panelsRoot.path + java.io.File.separator)
                ) {
                    call.respondText(
                        """{"ok":false,"error":"仅支持写 panels 目录下的 panel.json"}""",
                        ContentType.Application.Json, HttpStatusCode.BadRequest
                    )
                    return@post
                }
                // 写前校验：JSON 可解析才落盘（坏定义不进手机）
                val tmp = java.io.File(file.parentFile, file.name + ".webide.tmp")
                try {
                    tmp.writeText(content)
                    com.pyassist.ui.panel.PanelStore.load(tmp)
                } catch (t: Throwable) {
                    tmp.delete()
                    call.respondText(
                        """{"ok":false,"error":"JSON 不合法：${t.message}"}""",
                        ContentType.Application.Json, HttpStatusCode.BadRequest
                    )
                    return@post
                }
                if (!tmp.renameTo(file)) {
                    file.writeText(content)
                    tmp.delete()
                }
                Log.i(TAG, "Web IDE 保存面板 ${file.name}（${content.length} 字符）")
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            // ===== WebApp 容器 API（WebApp 2.0 多文件架构的电脑端编辑面；消毒纯函数见文件尾，单测覆盖）=====

            get("/api/webapps") {
                if (!requireAuth(appCtx, call)) return@get
                val arr = JSONArray()
                com.pyassist.webapp.WebAppStore.scan(appCtx).forEach { info ->
                    val entry = try {
                        com.pyassist.webapp.WebAppStore.readManifest(info.dir).entry
                    } catch (_: Exception) {
                        "index.js"
                    }
                    arr.put(JSONObject()
                        .put("id", info.appId).put("name", info.name)
                        .put("icon", info.icon).put("entry", entry))
                }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            get("/api/webapps/{id}/files") {
                if (!requireAuth(appCtx, call)) return@get
                val dir = resolveWebAppDir(appCtx, call.parameters["id"])
                if (dir == null) {
                    call.respondText("""{"ok":false,"error":"容器不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                val arr = JSONArray()
                listWebAppTextFiles(dir).forEach { (rel, size) ->
                    arr.put(JSONObject().put("path", rel).put("size", size))
                }
                call.respondText(JSONObject().put("ok", true).put("files", arr).toString(), ContentType.Application.Json)
            }

            get("/api/webapps/{id}/file") {
                if (!requireAuth(appCtx, call)) return@get
                val f = resolveWebAppDir(appCtx, call.parameters["id"])
                    ?.let { webAppFileIn(it, call.request.queryParameters["path"]) }
                if (f == null || !f.isFile) {
                    call.respondText("""{"ok":false,"error":"非法或不存在的文件路径"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@get
                }
                call.respondText(JSONObject().put("ok", true).put("content", f.readText()).toString(), ContentType.Application.Json)
            }

            post("/api/webapps/{id}/file") {
                if (!requireAuth(appCtx, call)) return@post
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                if (!body.has("path") || !body.has("content")) {
                    call.respondText("""{"ok":false,"error":"body 需为 {"path":"...","content":"..."}"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                val content = body.getString("content")
                if (content.toByteArray(Charsets.UTF_8).size > WEBAPP_FILE_MAX) {
                    call.respondText("""{"ok":false,"error":"单文件超 2MB，拒绝写入"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                // 目标解析：appId/路径双消毒 + canonical 容器内校验（防目录穿越）
                val dir = resolveWebAppDir(appCtx, call.parameters["id"])
                val f = dir?.let { webAppFileIn(it, body.getString("path")) }
                if (dir == null) {
                    call.respondText("""{"ok":false,"error":"容器不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@post
                }
                if (f == null) {
                    call.respondText("""{"ok":false,"error":"非法文件路径（限容器内 ${WEBAPP_TEXT_EXTS.sorted()} 文本文件）"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                // tmp + rename 原子落盘（同面板保存），坏写不留残件
                f.parentFile?.mkdirs()
                val tmp = java.io.File(f.parentFile, f.name + ".webide.tmp")
                tmp.writeText(content)
                if (!tmp.renameTo(f)) {
                    f.writeText(content)
                    tmp.delete()
                }
                Log.i(TAG, "Web IDE 保存 WebApp 文件 ${call.parameters["id"]}/${f.relativeTo(dir).path}（${content.length} 字符）")
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            // ===== 画布 API：节点 / 工作流 =====

            get("/api/nodes") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val arr = JSONArray()
                ep.nodeRepository().observeAll().first().forEach { node ->
                    val manifest = try { JSONObject(node.manifestJson) } catch (_: Exception) { JSONObject() }
                    arr.put(JSONObject()
                        .put("id", node.id)
                        .put("name", node.name)
                        .put("category", node.category)
                        .put("description", node.description)
                        .put("nodeType", node.nodeType)
                        .put("ports", manifest.optJSONObject("ports") ?: JSONObject())
                        .put("config", manifest.optJSONObject("config") ?: JSONObject())
                    )
                }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            get("/api/workflows") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val arr = JSONArray()
                ep.workflowRepository().observeAll().first().forEach { wf ->
                    arr.put(JSONObject().put("id", wf.id).put("name", wf.name).put("description", wf.description))
                }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            post("/api/workflows") {
                if (!requireAuth(appCtx, call)) return@post
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val name = body.optString("name", "未命名工作流")
                val desc = body.optString("description", "")
                val graphJson = body.optString("graphJson", "{}")
                val id = ep.workflowRepository().create(name, desc, graphJson)
                call.respondText(JSONObject().put("ok", true).put("id", id).toString(), ContentType.Application.Json)
            }

            get("/api/workflows/{id}") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                val wf = if (id != null) ep.workflowRepository().getById(id) else null
                if (wf == null) {
                    call.respondText("""{"ok":false,"error":"工作流不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                call.respondText(JSONObject()
                    .put("id", wf.id).put("name", wf.name).put("description", wf.description)
                    .put("graphJson", ep.workflowRepository().readGraph(wf)).put("enabled", wf.enabled)
                    .toString(), ContentType.Application.Json)
            }

            put("/api/workflows/{id}") {
                if (!requireAuth(appCtx, call)) return@put
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                val wf = if (id != null) ep.workflowRepository().getById(id) else null
                if (wf == null) {
                    call.respondText("""{"ok":false,"error":"工作流不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@put
                }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val graphJson = body.optString("graphJson", ep.workflowRepository().readGraph(wf))
                ep.workflowRepository().saveGraph(id!!, graphJson)
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            delete("/api/workflows/{id}") {
                if (!requireAuth(appCtx, call)) return@delete
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id != null) ep.workflowRepository().delete(id)
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            post("/api/workflows/{id}/run") {
                if (!requireAuth(appCtx, call)) return@post
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null || ep.workflowRepository().getById(id) == null) {
                    call.respondText("""{"ok":false,"error":"工作流不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@post
                }
                // 解析请求体中的 extras
                val extras = mutableMapOf<String, String>()
                try {
                    val body = call.receiveText()
                    if (body.isNotBlank()) {
                        val json = JSONObject(body)
                        json.optJSONObject("extras")?.let { obj ->
                            obj.keys().forEach { key -> extras[key] = obj.optString(key, "") }
                        }
                    }
                } catch (_: Exception) {}
                // 经 WorkflowRunner 执行
                try {
                    val runner = ep.workflowRunner()
                    val runId = runner.run(id, "MANUAL_WEB", extras)
                    call.respondText(JSONObject().put("ok", true).put("runId", runId).toString(), ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText(JSONObject().put("ok", false).put("error", e.message).toString(), ContentType.Application.Json, HttpStatusCode.InternalServerError)
                }
            }

            // ===== 工作流触发器 API =====

            get("/api/workflows/{id}/triggers") {
                if (!requireAuth(appCtx, call)) return@get
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respondText("""{"ok":false,"error":"缺少工作流ID"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@get
                }
                val triggers = ep.workflowRepository().getTriggers(id)
                val arr = JSONArray()
                triggers.forEach { t ->
                    arr.put(JSONObject()
                        .put("id", t.id)
                        .put("type", t.type)
                        .put("configJson", t.configJson)
                        .put("conditionsJson", t.conditionsJson)
                        .put("enabled", t.enabled)
                    )
                }
                call.respondText(arr.toString(), ContentType.Application.Json)
            }

            post("/api/workflows/{id}/triggers") {
                if (!requireAuth(appCtx, call)) return@post
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null || ep.workflowRepository().getById(id) == null) {
                    call.respondText("""{"ok":false,"error":"工作流不存在"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@post
                }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val type = body.optString("type", "NOTIFICATION")
                val configJson = body.optString("configJson", "{}")
                val conditionsJson = body.optString("conditionsJson", "")
                val triggerId = ep.workflowRepository().createTrigger(id, type, configJson, conditionsJson)
                call.respondText(JSONObject().put("ok", true).put("id", triggerId).toString(), ContentType.Application.Json)
            }

            delete("/api/workflows/triggers/{triggerId}") {
                if (!requireAuth(appCtx, call)) return@delete
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val triggerId = call.parameters["triggerId"]?.toLongOrNull()
                if (triggerId != null) ep.workflowRepository().deleteTrigger(triggerId)
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            put("/api/workflows/triggers/{triggerId}/enabled") {
                if (!requireAuth(appCtx, call)) return@put
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val triggerId = call.parameters["triggerId"]?.toLongOrNull()
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val enabled = body.optBoolean("enabled", true)
                if (triggerId != null) ep.workflowRepository().setTriggerEnabled(triggerId, enabled)
                call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }

            // ===== 远程文件访问 API =====

            get("/api/fs/list") {
                if (!requireAuth(appCtx, call)) return@get
                if (!isFileServiceEnabled(appCtx)) {
                    call.respondText("""{"ok":false,"error":"file_service_disabled"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@get
                }
                if (!hasStoragePermission(appCtx)) {
                    call.respondText("""{"ok":false,"error":"no_storage_permission","hint":"请在本机 设置→权限 中授予「所有文件访问」权限"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@get
                }
                val rawPath = call.request.queryParameters["path"] ?: "/"
                val target = resolvePath(appCtx, rawPath)
                if (target == null || !target.isDirectory) {
                    call.respondText("""{"ok":false,"error":"not_a_directory"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                val arr = try {
                    target.listFiles()?.sortedBy { it.name }?.map { f ->
                        JSONObject()
                            .put("name", f.name)
                            .put("size", f.length())
                            .put("is_dir", f.isDirectory)
                            .put("mtime", f.lastModified())
                            .put("mode", if (f.canRead()) "755" else "000")
                    } ?: emptyList()
                } catch (e: SecurityException) {
                    call.respondText("""{"ok":false,"error":"permission_denied"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@get
                }
                call.respondText(
                    JSONObject().put("ok", true).put("path", target.absolutePath).put("files", JSONArray(arr)).toString(),
                    ContentType.Application.Json
                )
            }

            get("/api/fs/download") {
                if (!requireAuth(appCtx, call)) return@get
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) {
                    call.respondText("""{"ok":false,"error":"file_service_disabled"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@get
                }
                val rawPath = call.request.queryParameters["path"] ?: ""
                if (rawPath.isEmpty()) {
                    call.respondText("""{"ok":false,"error":"missing_path"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@get
                }
                val target = resolvePath(appCtx, rawPath)
                if (target == null || !target.isFile) {
                    call.respondText("""{"ok":false,"error":"not_found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                try {
                    val fsize = target.length()
                    val mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(target.extension.lowercase()) ?: "application/octet-stream"
                    val rangeHeader = call.request.headers["Range"]

                    if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                        val rangeSpec = rangeHeader.removePrefix("bytes=")
                        val parts = rangeSpec.split("-")
                        val start = parts[0].toLongOrNull()?.coerceIn(0, fsize - 1) ?: 0
                        val end = if (parts.size > 1 && parts[1].isNotEmpty()) {
                            parts[1].toLongOrNull()?.coerceIn(start, fsize - 1) ?: (fsize - 1)
                        } else fsize - 1
                        val chunkSize = (end - start + 1).toInt()
                        val bytes = target.inputStream().use { s ->
                            s.skip(start); s.readNBytes(chunkSize)
                        }
                        call.response.headers.apply {
                            append("Content-Type", mime)
                            append("Content-Range", "bytes $start-$end/$fsize")
                            append("Content-Length", bytes.size.toString())
                            append("Accept-Ranges", "bytes")
                        }
                        call.respondBytes(bytes, ContentType.parse(mime), HttpStatusCode.PartialContent)
                    } else {
                        call.response.headers.append("Accept-Ranges", "bytes")
                        call.respondBytes(target.readBytes(), ContentType.parse(mime), HttpStatusCode.OK)
                    }
                } catch (e: Exception) {
                    call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError)
                }
            }

            get("/api/fs/info") {
                if (!requireAuth(appCtx, call)) return@get
                if (!isFileServiceEnabled(appCtx)) {
                    call.respondText("""{"ok":false,"error":"file_service_disabled"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@get
                }
                val rawPath = call.request.queryParameters["path"] ?: ""
                val target = resolvePath(appCtx, rawPath)
                if (target == null || !target.exists()) {
                    call.respondText("""{"ok":false,"error":"not_found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    return@get
                }
                call.respondText(
                    JSONObject()
                        .put("ok", true)
                        .put("path", target.absolutePath)
                        .put("name", target.name)
                        .put("size", target.length())
                        .put("is_dir", target.isDirectory)
                        .put("mtime", target.lastModified())
                        .put("readable", target.canRead())
                        .toString(),
                    ContentType.Application.Json
                )
            }

            // ===== 远程文件写操作 API =====

            post("/api/fs/delete") {
                if (!requireAuth(appCtx, call)) return@post
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) { call.respondText("""{"ok":false,"error":"forbidden"}""", ContentType.Application.Json, HttpStatusCode.Forbidden); return@post }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val target = resolvePath(appCtx, body.optString("path", ""))
                if (target == null || !target.exists()) { call.respondText("""{"ok":false,"error":"not_found"}""", ContentType.Application.Json, HttpStatusCode.NotFound); return@post }
                try {
                    if (target.isDirectory) target.deleteRecursively() else target.delete()
                    call.respondText("""{"ok":true,"deleted":"${target.absolutePath}"}""", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError) }
            }

            post("/api/fs/rename") {
                if (!requireAuth(appCtx, call)) return@post
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) { call.respondText("""{"ok":false,"error":"forbidden"}""", ContentType.Application.Json, HttpStatusCode.Forbidden); return@post }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val target = resolvePath(appCtx, body.optString("path", ""))
                val newName = body.optString("new_name", "").trim()
                if (target == null || !target.exists() || newName.isEmpty()) { call.respondText("""{"ok":false,"error":"bad_params"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post }
                if (newName.contains('/') || newName.contains('\\') || newName == "." || newName == "..") {
                    call.respondText("""{"ok":false,"error":"bad_params"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post
                }
                val root = com.pyassist.trigger.http.HttpTriggerServer.fsRoot(appCtx).canonicalFile
                val newFile = try { java.io.File(target.parentFile, newName).canonicalFile } catch (_: Exception) { null }
                if (newFile == null || !isWithinFsRoot(root, newFile)) {
                    call.respondText("""{"ok":false,"error":"bad_path"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post
                }
                if (newFile.exists()) { call.respondText("""{"ok":false,"error":"already_exists"}""", ContentType.Application.Json, HttpStatusCode.Conflict); return@post }
                try {
                    target.renameTo(newFile)
                    call.respondText("""{"ok":true,"old":"${target.absolutePath}","new":"${newFile.absolutePath}"}""", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError) }
            }

            post("/api/fs/mkdir") {
                if (!requireAuth(appCtx, call)) return@post
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) { call.respondText("""{"ok":false,"error":"forbidden"}""", ContentType.Application.Json, HttpStatusCode.Forbidden); return@post }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val target = resolvePath(appCtx, body.optString("path", ""))
                if (target == null) { call.respondText("""{"ok":false,"error":"bad_path"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post }
                if (target.exists()) { call.respondText("""{"ok":false,"error":"already_exists"}""", ContentType.Application.Json, HttpStatusCode.Conflict); return@post }
                try {
                    target.mkdirs()
                    call.respondText("""{"ok":true,"created":"${target.absolutePath}"}""", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError) }
            }

            post("/api/fs/move") {
                if (!requireAuth(appCtx, call)) return@post
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) { call.respondText("""{"ok":false,"error":"forbidden"}""", ContentType.Application.Json, HttpStatusCode.Forbidden); return@post }
                val body = try { JSONObject(call.receiveText()) } catch (_: Exception) { JSONObject() }
                val src = resolvePath(appCtx, body.optString("src", ""))
                val dst = resolvePath(appCtx, body.optString("dst", ""))
                val isCopy = body.optBoolean("copy", false)
                if (src == null || !src.exists() || dst == null) { call.respondText("""{"ok":false,"error":"bad_params"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post }
                if (dst.exists()) { call.respondText("""{"ok":false,"error":"already_exists"}""", ContentType.Application.Json, HttpStatusCode.Conflict); return@post }
                try {
                    if (isCopy) { if (src.isDirectory) src.copyRecursively(dst) else src.copyTo(dst) }
                    else src.renameTo(dst)
                    call.respondText("""{"ok":true,"src":"${src.absolutePath}","dst":"${dst.absolutePath}","copy":$isCopy}""", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError) }
            }

            post("/api/fs/upload") {
                if (!requireAuth(appCtx, call)) return@post
                if (!isFileServiceEnabled(appCtx) || !hasStoragePermission(appCtx)) { call.respondText("""{"ok":false,"error":"forbidden"}""", ContentType.Application.Json, HttpStatusCode.Forbidden); return@post }
                val rawPath = call.request.queryParameters["path"] ?: ""
                if (rawPath.isEmpty()) { call.respondText("""{"ok":false,"error":"missing_path"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post }
                val target = resolvePath(appCtx, rawPath)
                if (target == null) { call.respondText("""{"ok":false,"error":"bad_path"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return@post }
                try {
                    val bytes = call.receive<ByteArray>()
                    // Android 10+：写公共 Download 目录用 MediaStore
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.absolutePath.startsWith("/storage/emulated/0/Download")) {
                        val fileName = target.name
                        val relativePath = target.parent?.removePrefix("/storage/emulated/0/") ?: "Download"
                        val values = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, relativePath)
                        }
                        val uri = appCtx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            appCtx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        }
                    } else {
                        target.parentFile?.mkdirs()
                        target.writeBytes(bytes)
                    }
                    call.respondText("""{"ok":true,"path":"${target.absolutePath}","size":${bytes.size}}""", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("""{"ok":false,"error":"${e.message}"}""", ContentType.Application.Json, HttpStatusCode.InternalServerError) }
            }

            // ===== WebSocket =====

            webSocket("/ws") {
                if (!wsAuthorized(appCtx, call)) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                    return@webSocket
                }
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val bus = ep.executionBus()
                val sendMutex = Mutex()
                var runJob: Job? = null
                // 输出/状态收集与 WS 发送全部收敛到单线程：保证同一 logId 的事件
                // 按 ExecutionBus（主线程 Handler）tryEmit 的先后顺序推到浏览器
                val wsDispatcher = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "webide-ws-send")
                }.asCoroutineDispatcher()

                suspend fun sendJson(obj: JSONObject) {
                    sendMutex.withLock { send(Frame.Text(obj.toString())) }
                }

                try {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val msg = try {
                            JSONObject(frame.readText())
                        } catch (t: Throwable) {
                            sendJson(JSONObject().put("type", "error").put("message", "无法解析的消息"))
                            continue
                        }
                        when (msg.optString("type")) {
                            "run" -> {
                                if (runJob?.isActive == true) {
                                    sendJson(JSONObject().put("type", "error").put("message", "已有脚本运行中，等它结束再试"))
                                    continue
                                }
                                val scriptId = msg.optLong("scriptId", -1L)
                                if (scriptId <= 0 || ep.scriptRepository().getById(scriptId) == null) {
                                    sendJson(JSONObject().put("type", "error").put("message", "脚本不存在"))
                                    continue
                                }
                                // Web IDE 手动运行：triggerType=MANUAL_RUN，extras trigger=webide
                                val logId = ep.triggerManager().fire(
                                    appCtx, scriptId, TriggerManager.TYPE_MANUAL_RUN,
                                    mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_WEBIDE)
                                )
                                Log.i(TAG, "Web IDE 运行 scriptId=$scriptId logId=$logId")
                                sendJson(
                                    JSONObject().put("type", "status").put("logId", logId)
                                        .put("status", LogRepository.STATUS_RUNNING)
                                )
                                runJob = launch(wsDispatcher) { collectRun(bus, logId) { sendJson(it) } }
                            }
                            else ->
                                sendJson(JSONObject().put("type", "error").put("message", "未知消息类型"))
                        }
                    }
                } finally {
                    runJob?.cancelAndJoin()
                    wsDispatcher.close()
                }
            }
        }
    }

    /** 收集某次运行的实时输出与终态并推给 WS；收到终态后结束收集（连接保持）。 */
    private suspend fun collectRun(bus: ExecutionBus, logId: Long, sendJson: suspend (JSONObject) -> Unit) =
        coroutineScope {
            val outJob = launch {
                bus.outputEvents.filter { it.logId == logId }.collect { ev ->
                    sendJson(
                        JSONObject().put("type", "output").put("logId", ev.logId)
                            .put("tag", ev.tag).put("text", ev.text)
                    )
                }
            }
            // MSG_STATUS 只在执行结束时回报（SUCCESS/FAILED），兜底通道也只有 KILLED/TIMEOUT，
            // first() 等到的第一个状态事件即终态：推完结束本次推送
            val terminal = bus.statusEvents.filter { it.logId == logId }.first()
            sendJson(
                JSONObject().put("type", "status").put("logId", terminal.logId)
                    .put("status", terminal.status)
            )
            outJob.cancel()
        }

    /** /api 鉴权：webide 键位 token（本口优先，旧共用兜底，皆空不设防）；失败直接回 401。 */
    private suspend fun requireAuth(context: Context, call: ApplicationCall): Boolean {
        if (httpAuthorized(context, call)) return true
        call.respondText(
            """{"ok":false,"error":"unauthorized"}""",
            ContentType.Application.Json,
            HttpStatusCode.Unauthorized
        )
        return false
    }

    /** Bearer 头鉴权（webide 键位）：仅认 "Bearer " 前缀。 */
    private fun httpAuthorized(context: Context, call: ApplicationCall): Boolean {
        val header = call.request.headers[HttpHeaders.Authorization]
        val presented = if (header != null && header.startsWith("Bearer ")) header.removePrefix("Bearer ") else null
        return NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.WEBIDE, presented)
    }

    /** /ws 鉴权：除 Authorization 头外额外接受 ?token= 查询参数（浏览器 WS 无法自定义头）。 */
    private fun wsAuthorized(context: Context, call: ApplicationCall): Boolean {
        if (httpAuthorized(context, call)) return true
        return NetTokenStore.isAuthorized(
            context, NetTokenStore.NetPort.WEBIDE, call.request.queryParameters["token"]
        )
    }

    /** 检查是否拥有所有文件访问权限。 */
    private fun hasStoragePermission(context: Context): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.os.Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    /** 文件服务开关（默认关，需用户手动开启）。 */
    fun isFileServiceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FILE_SERVICE, false)

    fun setFileServiceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FILE_SERVICE, enabled).apply()
    }

    /** 文件系统围栏解析（纯函数，单测直调）：空 / `/` / `~` 映射共享根；~ 前缀与相对路径基于根；
     *  绝对路径 canonical 后必须等于根或位于根内，`..`/符号链接逃逸一律 null。 */
    internal fun resolveFsPath(raw: String, root: java.io.File): java.io.File? {
        val trimmed = raw.trim()
        val rootCanon = try { root.canonicalFile } catch (_: Exception) { return null }
        val candidate = when {
            trimmed.isEmpty() || trimmed == "/" || trimmed == "~" -> rootCanon
            trimmed.startsWith("~/") -> java.io.File(rootCanon, trimmed.substring(2))
            trimmed.startsWith("~") -> java.io.File(rootCanon, trimmed.substring(1))
            trimmed.startsWith("/") -> java.io.File(trimmed)
            else -> java.io.File(rootCanon, trimmed)
        }
        val canon = try { candidate.canonicalFile } catch (_: Exception) { return null }
        return if (isWithinFsRoot(rootCanon, canon)) canon else null
    }

    /** target 是否位于 root 内（含 root 自身；两者均应按 canonical 比对）。 */
    internal fun isWithinFsRoot(root: java.io.File, target: java.io.File): Boolean {
        val rp = root.path
        val tp = target.path
        if (rp == java.io.File.separator || tp == rp) return true
        return tp.startsWith(rp + java.io.File.separator)
    }

    /** 解析路径：受共享文件根围栏约束（~ / 空 / 均映射共享根，越界 canonical 一律 null）。 */
    private fun resolvePath(ctx: Context, raw: String): java.io.File? =
        resolveFsPath(raw, com.pyassist.trigger.http.HttpTriggerServer.fsRoot(ctx))

    /**
     * /mcp Origin 校验（MCP 2025-11-25 spec MUST，防 DNS rebinding）：
     * 非浏览器客户端不发 Origin → 放行；浏览器来源仅放行与请求 Host 同源或本机回环来源
     * （localhost/127.0.0.1/::1，覆盖 MCP Inspector 等本机 Web 客户端），其余一律 403。
     */
    private fun mcpOriginAllowed(call: ApplicationCall): Boolean {
        val origin = call.request.headers[HttpHeaders.Origin] ?: return true
        val originHost = runCatching { java.net.URI(origin).host }
            .getOrNull()?.lowercase()?.removePrefix("[").orEmpty().removeSuffix("]")
        if (originHost.isEmpty()) return false
        val reqHost = call.request.headers[HttpHeaders.Host]
            ?.substringBefore(':')?.lowercase()?.removePrefix("[")?.removeSuffix("]")
        return originHost == reqHost || originHost == "localhost" ||
            originHost == "127.0.0.1" || originHost == "::1"
    }

    /** /mcp 绑定地址收口：MCP 与 Web IDE 同 socket 无法独立 bind，「仅本机」时在路由层拒非回环来源。 */
    private fun mcpRemoteAllowed(context: Context, call: ApplicationCall): Boolean {
        if (NetTokenStore.bindFor(context, NetTokenStore.NetPort.MCP) != NetTokenStore.BindAddr.LOOPBACK) {
            return true
        }
        val remote = call.request.local.remoteHost.lowercase().removePrefix("[").removeSuffix("]")
        return remote == "127.0.0.1" || remote == "::1" || remote == "localhost"
    }

    /** /mcp 鉴权：mcp 键位 token（header 优先，?token= 兜底——部分 MCP 客户端不能自定义请求头）。 */
    private suspend fun mcpAuthorized(context: Context, call: ApplicationCall): Boolean {
        val header = call.request.headers[HttpHeaders.Authorization]
        val presented = if (header != null && header.startsWith("Bearer ")) header.removePrefix("Bearer ") else null
        if (NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.MCP, presented)) return true
        if (NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.MCP, call.request.queryParameters["token"])) {
            return true
        }
        call.respondText(
            """{"ok":false,"error":"unauthorized"}""",
            ContentType.Application.Json,
            HttpStatusCode.Unauthorized
        )
        return false
    }

    /** 协议层实例：无状态逐请求构造（工具清单/执行均现取，构造本身零成本）。 */
    private fun mcpServer(appCtx: Context) = McpServer(
        listTools = { McpTools.listTools(appCtx) },
        callTool = { name, args -> McpTools.executeTool(appCtx, name, args) },
        listResources = { McpTools.listResources(appCtx) },
        readResource = { uri -> McpTools.readResource(appCtx, uri) },
        listPrompts = { McpTools.listPrompts() },
        getPrompt = { name, args -> McpTools.getPrompt(name, args) },
        listResourceTemplates = { McpTools.listResourceTemplates() }
    )

    /** 从 assets 读静态文件回源；扩展名白名单之外、读不到或空内容（目录 open 的怪癖）一律 404。 */
    private suspend fun serveAsset(context: Context, call: ApplicationCall, assetPath: String) {
        val ext = assetPath.substringAfterLast('.', "").lowercase()
        val contentType = STATIC_CONTENT_TYPES[ext]
        if (contentType == null) {
            call.respondText("not found", status = HttpStatusCode.NotFound)
            return
        }
        val bytes = try {
            withContext(Dispatchers.IO) {
                context.assets.open(assetPath).use { it.readBytes() }
            }
        } catch (e: IOException) {
            null
        }
        if (bytes == null || bytes.isEmpty()) {
            call.respondText("not found", status = HttpStatusCode.NotFound)
            return
        }
        // Monaco 静态树按版本固定，加一天缓存避免重复拉 3.6MB 的 editor.main.js
        call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=86400")
        call.respondBytes(bytes, contentType)
    }

    // ─── WebApp 容器编辑消毒（纯函数，单测直调） ───

    /** 容器内文本文件扩展名白名单（与 pyext agent._WEBAPP_TEXT_EXTS 同词表，双向改动需同步）。 */
    internal val WEBAPP_TEXT_EXTS = setOf("js", "jsx", "mjs", "py", "json", "html", "css", "md", "txt")

    /** 单文件大小上限（与 WebAppStore 导出/导入同纪律：2MB）。 */
    internal const val WEBAPP_FILE_MAX = 2 * 1024 * 1024

    /** 容器目录解析：appId 必须是 webapps/ 的直接子目录名（禁 / \ .. 空），不存在 → null。 */
    internal fun webAppDir(filesDir: java.io.File, appId: String?): java.io.File? =
        webAppDirIn(java.io.File(filesDir, "webapps"), appId)

    /** webAppDir 的根目录参数化版（路由层双根解析：先工作区根再旧位置，见 resolveWebAppDir）。 */
    internal fun webAppDirIn(root: java.io.File, appId: String?): java.io.File? {
        val id = (appId ?: "").trim()
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        val r = root.canonicalFile
        val dir = java.io.File(r, id).canonicalFile
        return if (dir.parentFile == r && dir.isDirectory) dir else null
    }

    /** 路由层容器目录解析（产物归工作区 P1：工作区根/旧位置双根；appId 消毒同 webAppDirIn）。 */
    private fun resolveWebAppDir(appCtx: android.content.Context, appId: String?): java.io.File? {
        val id = (appId ?: "").trim()
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        val dir = com.pyassist.webapp.WebAppStore.appDir(appCtx, id)
        return if (dir.isDirectory) dir.canonicalFile else null
    }

    /** 容器内相对路径消毒：禁绝对/反斜杠/../空段/点段，限文本扩展名；合法返回规范相对路径，否则 null。 */
    internal fun sanitizeWebAppRel(path: String?): String? {
        val p = (path ?: "").trim().replace('\\', '/').trimStart('/')
        if (p.isEmpty()) return null
        val segs = p.split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." }) return null
        val ext = p.substringAfterLast('.', "").lowercase()
        if (ext !in WEBAPP_TEXT_EXTS) return null
        return segs.joinToString("/")
    }

    /** 读/写目标解析：双消毒 + canonical 容器内前缀校验（双保险防逃逸）；容器/路径非法 → null。 */
    internal fun webAppFile(filesDir: java.io.File, appId: String?, relPath: String?): java.io.File? {
        val dir = webAppDir(filesDir, appId) ?: return null
        return webAppFileIn(dir, relPath)
    }

    /** webAppFile 的容器目录参数化版（路由层配合 resolveWebAppDir 用）。 */
    internal fun webAppFileIn(dir: java.io.File, relPath: String?): java.io.File? {
        val rel = sanitizeWebAppRel(relPath) ?: return null
        val f = java.io.File(dir, rel).canonicalFile
        return if (f.path.startsWith(dir.path + java.io.File.separator)) f else null
    }

    /** 容器内可编辑文本文件清单（相对路径 + 大小）：跳过 logs/（运行时日志非源码）、非法扩展名与超大文件。 */
    internal fun listWebAppTextFiles(dir: java.io.File): List<Pair<String, Long>> =
        dir.walkTopDown().filter { it.isFile }
            .mapNotNull { f ->
                val rel = f.relativeTo(dir).path.replace('\\', '/')
                when {
                    rel.startsWith("logs/") -> null
                    sanitizeWebAppRel(rel) == null -> null
                    f.length() > WEBAPP_FILE_MAX -> null
                    else -> rel to f.length()
                }
            }
            .sortedBy { it.first }
            .toList()
}
