package com.pyassist.webapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.widget.Toast
import com.pyassist.di.AppEntryPoint
import com.pyassist.api.NotifyApi
import com.pyassist.ui.panel.PanelStateMerge
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * WebApp JS 桥（页面 window.PyAssist 的原生侧）：@JavascriptInterface 单入口 invoke(reqId, method, paramsJson)，
 * 异步执行后回 evaluateJavascript("__pyassistResolve(...)")（Promise 化由壳 JS 完成）。
 *
 * 安全模型（不可简化）：
 * 1. 每次调用先查 isLocalPage()——JavascriptInterface 对 WebView 内所有源可见，页面一旦跳去远程站，桥必须整体失效
 * 2. 方法 → 权限映射（WebAppPerms.permFor），manifest 声明且用户批准过才放行，否则 reject
 * 3. run_script 只许容器目录内的 .py（拒绝 .. 逃逸/绝对路径），以 scriptId=0 即席执行（工作流同款通路）
 *
 * Python 脚本的状态回流零改动复用 pyassist.panel：extras 注入 __panel_id=webapp_<appId> 与
 * __panel_state_dir，脚本 panel.set() 写 panel_state/webapp_<appId>.json，页面经 FileObserver 实时收到推送。
 */
class WebAppBridge(
    private val context: Context,
    private val appId: String,
    private val manifest: WebAppStore.Manifest,
    private val isLocalPage: () -> Boolean,
    private val deliver: (String) -> Unit,
    private val bridgeToken: String,
    private val onLog: (String) -> Unit = {}
) {
    /** 文件选择回调（Screen 层注册 launcher 后注入）：调起系统文件管理器，返回 (文件名, 内容) 或 null。 */
    var filePicker: (suspend () -> Pair<String, String>?)? = null
    private val scope = CoroutineScope(Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val appDir: File get() = WebAppStore.appDir(context, appId)
    private val stateId: String get() = WebAppStore.stateId(appId)
    private val stateDir: File get() = WebAppStore.stateDir(context)

    /** 向量库门面（懒加载）；空间固定本应用私有（appId 消毒映射，见 VectorDbQuota.webappSpace）。 */
    private val vdbApi by lazy { com.pyassist.api.VectorDbApi(context) }
    private val vdbSpace: String get() = com.pyassist.data.VectorDbQuota.webappSpace(appId)

    /** vdb_* 前置检查：引擎降级（非 arm64/被强制 SQLite）时给页面明确错误而不是 native 崩溃。 */
    private fun vdbReady(reqId: String): Boolean {
        if (vdbApi.available()) return true
        respond(reqId, false, """{"error":"向量库不可用（zvec 引擎降级中）"}""")
        return false
    }

    /** JS→Kotlin：桥调用统一入口（运行在 WebView JavaBridge 线程）。
     *  isLocalPage() 读 webView.url 属 WebView 方法、只允许主线程调（否则 RuntimeException），
     *  故整个分发放到主线程执行；耗时操作内部再切协程。 */
    @JavascriptInterface
    fun invoke(token: String, reqId: String, method: String, paramsJson: String) {
        mainHandler.post {
            if (!tokenMatches(bridgeToken, token)) {
                respond(reqId, false, """{"error":"桥凭证无效"}""")
                return@post
            }
            if (!isLocalPage()) {
                respond(reqId, false, """{"error":"远程页面无桥权限"}""")
                return@post
            }
            dispatch(reqId, method, paramsJson)
        }
    }

    private fun dispatch(reqId: String, method: String, paramsJson: String) {
        // 诊断日志免权限（应用自己的运行日志，无能力面）：页面错误钩子/主动上报 → 调试抽屉 + logs/runtime.log
        if (method == "log") {
            val text = try {
                JSONObject(paramsJson).optString("text")
            } catch (_: Exception) {
                ""
            }
            if (text.isNotBlank()) {
                onLog(text)
                scope.launch { appendRuntimeLog(text) }
            }
            respond(reqId, true, "{}")
            return
        }
        // 读自己的 manifest（无能力面，免权限）：页面自查依赖/权限声明用
        if (method == "get_manifest") {
            val text = try {
                File(appDir, "manifest.json").readText()
            } catch (_: Exception) {
                "{}"
            }
            respond(reqId, true, text)
            return
        }
        val perm = WebAppPerms.permFor(method)
        if (perm == null) {
            respond(reqId, false, """{"error":"未知方法：$method"}""")
            return
        }
        if (perm !in manifest.permissions || perm !in WebAppStore.grantedPerms(context, appId)) {
            respond(reqId, false, """{"error":"权限未授予：$perm"}""")
            return
        }
        val params = try {
            JSONObject(paramsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        when (method) {
            "run_script" -> runScript(reqId, params)
            "get_state" -> getState(reqId, params)
            "set_state" -> setState(reqId, params)
            "toast" -> {
                val text = params.optString("text")
                mainHandler.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
                respond(reqId, true, "{}")
            }
            "notify" -> {
                val title = params.optString("title").ifBlank { "PyAssist" }
                NotifyApi(context).notify(title, params.optString("text"), appId.hashCode())
                respond(reqId, true, "{}")
            }
            "clipboard_get" -> scope.launch {
                val text = com.pyassist.api.ClipboardApi(context).get()
                respond(reqId, true, JSONObject().put("text", text).toString())
            }
            "clipboard_set" -> {
                com.pyassist.api.ClipboardApi(context).set(params.optString("text"))
                respond(reqId, true, "{}")
            }
            "vibrate" -> {
                com.pyassist.api.DeviceApi(context).vibrate(params.optInt("ms", 200))
                respond(reqId, true, "{}")
            }
            "popup_show" -> scope.launch {
                val okp = com.pyassist.api.PopupApi(context).show(
                    params.optString("title"), params.optString("text"),
                    params.optInt("timeout", 5), "[]"
                )
                respond(reqId, true, JSONObject().put("shown", okp).toString())
            }
            "pick_file" -> scope.launch {
                onLog("[bridge] pick_file 收到调用")
                val picker = filePicker
                if (picker == null) {
                    onLog("[bridge] pick_file 失败：filePicker 未注入")
                    respond(reqId, false, """{"error":"文件选择器未就绪"}""")
                    return@launch
                }
                val result = picker()
                if (result == null) {
                    onLog("[bridge] pick_file 用户取消或读取失败")
                    respond(reqId, true, """{"cancelled":true}""")
                } else {
                    onLog("[bridge] pick_file 成功：${result.first}（${result.second.length} 字）")
                    respond(reqId, true, JSONObject()
                        .put("name", result.first)
                        .put("content", result.second)
                        .toString())
                }
            }
            // confirm 阻塞等用户，切协程跑（dispatch 在主线程，直调会 ANR）；超时/无权限 → denied=null
            "popup_confirm" -> scope.launch {
                val r = com.pyassist.api.PopupApi(context).confirm(
                    params.optString("title"), params.optString("text"),
                    params.optInt("timeout", 30), "确定", "取消"
                )
                respond(reqId, true, JSONObject().put("result", r ?: JSONObject.NULL).toString())
            }
            // 向量记忆库：空间固定本应用私有（webapp:<appId> 消毒映射），页面无权指定空间——隔离红线。
            // 嵌入在 Kotlin 侧算（HashEmbed 与 memdb._embed 同算法），JS 只传文本。
            "vdb_remember" -> scope.launch {
                if (!vdbReady(reqId)) return@launch
                try {
                    val r = JSONObject(
                        vdbApi.rememberText(
                            vdbSpace, params.optString("kind", "knowledge"),
                            params.optString("content"), params.optJSONObject("meta")?.toString()
                        )
                    )
                    val status = r.optString("status")
                    respond(reqId, true, JSONObject()
                        .put("ok", status == "ok")
                        .put("pk", r.optString("pk"))
                        .put("rejected_quota", status == "rejected_quota").toString())
                } catch (e: Exception) {
                    respond(reqId, false, JSONObject().put("error", "vdb 写入失败：${e.message}").toString())
                }
            }
            "vdb_recall" -> scope.launch {
                if (!vdbReady(reqId)) return@launch
                try {
                    val arr = org.json.JSONArray(
                        vdbApi.recallText(
                            params.optString("query"), vdbSpace,
                            params.optInt("topk", 5), params.optDouble("minScore", 0.12)
                        )
                    )
                    respond(reqId, true, JSONObject().put("results", arr).toString())
                } catch (e: Exception) {
                    respond(reqId, false, JSONObject().put("error", "vdb 召回失败：${e.message}").toString())
                }
            }
            "vdb_forget" -> scope.launch {
                if (!vdbReady(reqId)) return@launch
                try {
                    val pks = mutableListOf<String>()
                    params.optJSONArray("pks")?.let { arr ->
                        for (i in 0 until arr.length()) pks += arr.optString(i)
                    }
                    params.optString("pk").takeIf { it.isNotBlank() }?.let { pks += it }
                    val n = vdbApi.forget(org.json.JSONArray(pks).toString(), vdbSpace)
                    respond(reqId, true, JSONObject().put("deleted", n).toString())
                } catch (e: Exception) {
                    respond(reqId, false, JSONObject().put("error", "vdb 删除失败：${e.message}").toString())
                }
            }
            "vdb_stats" -> scope.launch {
                if (!vdbReady(reqId)) return@launch
                try {
                    val o = JSONObject(vdbApi.stats()).put("space", vdbSpace)
                    respond(reqId, true, o.toString())
                } catch (e: Exception) {
                    respond(reqId, false, JSONObject().put("error", "vdb 统计失败：${e.message}").toString())
                }
            }
            // 全量扫描本空间条目（复习到期筛选/错题本等条件查询的基础；meta 解析为对象与 recall 同语义）
            "vdb_scan" -> scope.launch {
                if (!vdbReady(reqId)) return@launch
                try {
                    val arr = org.json.JSONArray(
                        vdbApi.scan(
                            vdbSpace, params.optString("kind").ifBlank { null },
                            null, params.optInt("limit", 500).coerceIn(1, 2000)
                        )
                    )
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val meta = o.optString("meta")
                        o.put("meta", if (meta.isBlank()) JSONObject() else
                            runCatching { org.json.JSONTokener(meta).nextValue() }.getOrDefault(meta))
                    }
                    respond(reqId, true, JSONObject().put("entries", arr).toString())
                } catch (e: Exception) {
                    respond(reqId, false, JSONObject().put("error", "vdb 扫描失败：${e.message}").toString())
                }
            }
            // 受控网络出口（JS→Kotlin）：manifest.net_hosts 白名单 + net 权限双重门（上面的权限检查已过），
            // 原生侧 HttpURLConnection 发请求（无 CORS）；逐跳重定向重新校验，体上限 10MB，见 WebAppFetch。
            "fetch" -> scope.launch { doFetch(reqId, params) }
        }
    }

    /** fetch：解析参数（body 文本或 bodyBase64 二选一）→ WebAppFetch.execute → {status, headers, body|bodyBase64, url}。 */
    private fun doFetch(reqId: String, params: JSONObject) {
        val url = params.optString("url")
        if (url.isBlank()) {
            respond(reqId, false, """{"error":"fetch 缺 url"}""")
            return
        }
        val method = params.optString("method").ifBlank { "GET" }
        val headers = LinkedHashMap<String, String>()
        params.optJSONObject("headers")?.let { h ->
            h.keys().forEach { k ->
                val v = h.optString(k)
                // 头数量/长度上限：防页面构造超大头撑爆请求（服务端一般也拒）
                if (headers.size < 32 && k.length in 1..128 && v.length <= 2048 && !k.contains(Regex("[^A-Za-z0-9-]"))) {
                    headers[k] = v
                }
            }
        }
        val bodyBytes: ByteArray? = try {
            val b64 = params.optString("bodyBase64")
            when {
                b64.isNotBlank() -> android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                params.has("body") && !params.isNull("body") ->
                    params.optString("body").toByteArray(Charsets.UTF_8)
                else -> null
            }
        } catch (_: Exception) {
            respond(reqId, false, """{"error":"bodyBase64 不是合法 base64"}""")
            return
        }
        if (bodyBytes != null && bodyBytes.size > WebAppFetch.MAX_BODY_BYTES) {
            respond(reqId, false, """{"error":"请求体超 10MB 上限"}""")
            return
        }
        val timeoutSec = params.optInt("timeout", WebAppFetch.DEFAULT_TIMEOUT_SEC)
        val binary = params.optBoolean("binary", false)
        try {
            val r = WebAppFetch.execute(url, method, headers, bodyBytes, timeoutSec, manifest.netHosts, binary)
            val resp = JSONObject()
                .put("status", r.status)
                .put("headers", JSONObject(r.headers))
                .put("url", r.url)
            if (r.bodyBase64 != null) resp.put("bodyBase64", r.bodyBase64) else resp.put("body", r.body ?: "")
            respond(reqId, true, resp.toString())
        } catch (e: WebAppFetch.FetchError) {
            respond(reqId, false, JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            respond(reqId, false, JSONObject().put("error", "fetch 异常：${e.message}").toString())
        }
    }

    /**
     * run_script：执行脚本并回传结果。
     * - 目标：容器内相对路径（.py/.js），或 `lib:<id|uuid|名称>` 调脚本库现成脚本（页面直用存量资产）
     * - stream=true 时输出行经 __pyassistOutput 实时推页面（长任务进度）
     * - 输出末行若为 {"result": ...} 则自动解析进响应 result 字段（结构化返回约定，沿用面板 {"panel":{}} 先例）
     * 即席执行（scriptId=0），130s 超时（同面板卡）。
     */
    private fun runScript(reqId: String, params: JSONObject) {
        val rel = params.optString("path")
        val args = params.optJSONObject("params")
        val stream = params.optBoolean("stream", false)
        scope.launch {
            val file = resolveTarget(rel)
                ?: return@launch respond(reqId, false, """{"error":"脚本不存在或非法（容器内 .py/.js 或 lib:<id|uuid|名称>）：$rel"}""")
            val extras = mutableMapOf(
                "trigger" to "webapp",
                "__panel_id" to stateId,
                "__panel_state_dir" to stateDir.absolutePath,
                "__webapp_dir" to appDir.absolutePath   // JS 逻辑层互调（pyassist.runScript）定位容器根用
            )
            args?.keys()?.forEach { k -> extras[k] = args.optString(k) }
            try {
                val bus = EntryPointAccessors.fromApplication(
                    context.applicationContext, AppEntryPoint::class.java
                ).executionBus()
                // 竞态修复：startExecutionWithPath 返回前 output/status 就可能到达，
                // 先订阅再赋值会把首个事件丢掉（logId==-1 不匹配）——statusDeferred 永不完成，
                // 外层超时后报"TIMEOUT 失败"，但脚本其实跑完了（整理类应用黑屏后重进可见的根因）。
                // 改为：先拿到 logId 再订阅（订阅者在协程里，起跑即刻收全量事件）。
                val myLogId = bus.startExecutionWithPath(
                    scriptId = 0L, customScriptPath = file.absolutePath,
                    displayName = "$appId/${file.name}", triggerType = "webapp", extras = extras
                )
                val outLines = java.util.Collections.synchronizedList(mutableListOf<String>())
                val statusDeferred = kotlinx.coroutines.CompletableDeferred<String>()
                val outJob = launch {
                    bus.outputEvents.collect {
                        if (it.logId == myLogId) {
                            outLines.add(it.text)
                            if (stream) {
                                val js = "__pyassistOutput(${JSONObject.quote(reqId)}, ${JSONObject.quote(it.text)})"
                                mainHandler.post { deliver(js) }
                            }
                        }
                    }
                }
                val stJob = launch {
                    bus.statusEvents.collect { if (it.logId == myLogId) statusDeferred.complete(it.status) }
                }
                // 长任务（AI 整理/抓取）会贴近 130s；流式通道存活期间超时放宽到 5 分钟，
                // 纯无流式脚本保持 130s（等待期间页面无反馈，太长没意义）。
                val timeoutMs = if (stream) 300_000L else RUN_TIMEOUT_MS
                val status = withTimeoutOrNull(timeoutMs) { statusDeferred.await() } ?: "TIMEOUT"
                outJob.cancel(); stJob.cancel()
                val tail = outLines.joinToString("").takeLast(4096)
                val ok = status == "SUCCESS"
                val resp = JSONObject().put("ok", ok).put("status", status).put("output", tail)
                parseResultLine(outLines)?.let { resp.put("result", toOrgJson(it)) }
                respond(reqId, true, resp.toString())
            } catch (e: Exception) {
                respond(reqId, false, JSONObject().put("error", "执行异常：${e.message}").toString())
            }
        }
    }

    /** 目标解析：lib: 前缀走脚本库（id→uuid→名称序），否则容器内相对路径。 */
    private suspend fun resolveTarget(rel: String): File? {
        if (rel.startsWith("lib:")) {
            val key = rel.removePrefix("lib:").trim()
            if (key.isBlank()) return null
            val repo = EntryPointAccessors.fromApplication(
                context.applicationContext, AppEntryPoint::class.java
            ).scriptRepository()
            val entity = key.toLongOrNull()?.let { repo.getById(it) }
                ?: repo.getByUuid(key) ?: repo.getByName(key)
            return entity?.let { repo.fileOf(it) }?.takeIf { it.isFile }
        }
        return resolveEntry(rel)
    }

    /** 路径消毒：拒绝绝对路径与 .. 逃逸，限 .py/.js（.js 由 ExecutionBus 分流无头引擎），必须真实存在。 */
    private fun resolveEntry(rel: String): File? {
        if (rel.isBlank() || rel.startsWith("/")) return null
        if (!rel.endsWith(".py") && !rel.endsWith(".js")) return null
        val f = File(appDir, rel)
        val canon = try {
            f.canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (!canon.path.startsWith(appDir.canonicalPath + File.separator)) return null
        return if (canon.isFile) canon else null
    }

    /** get_state：key 空返回整份 values，否则单值（缺键 null）。 */
    private fun getState(reqId: String, params: JSONObject) {
        scope.launch {
            val values = readStateValues()
            val key = params.optString("key")
            val payload = if (key.isBlank()) {
                JSONObject().put("values", JSONObject(values)).toString()
            } else {
                JSONObject().put("value", values[key]).toString()
            }
            respond(reqId, true, payload)
        }
    }

    /** set_state：合并写状态文件（PanelStateMerge 共享锁/原子写语义），FileObserver 会推回页面。
     *  单值上限 64KB（状态是卡片通道不是存储仓，防应用把大对象塞爆状态文件）。 */
    private fun setState(reqId: String, params: JSONObject) {
        val key = params.optString("key")
        if (key.isBlank()) {
            respond(reqId, false, """{"error":"缺 key"}""")
            return
        }
        val value = params.optString("value")
        if (value.length > 64 * 1024) {
            respond(reqId, false, """{"error":"状态值超 64KB 上限"}""")
            return
        }
        scope.launch {
            stateDir.mkdirs()
            PanelStateMerge.mergeValues(stateDir, stateId, mapOf(key to value))
            respond(reqId, true, "{}")
        }
    }

    /** 读容器状态 values（委托 WebAppStore 唯一正确实现——JsonPrimitive.content 解码）。 */
    private fun readStateValues(): Map<String, String> =
        WebAppStore.readStateValues(File(stateDir, "$stateId.json"))

    /** 结果回投 JS（Promise resolve/reject）；payload 是 JSON 文本，经 JSONObject.quote 转义进 JS 字符串字面量。 */
    private fun respond(reqId: String, ok: Boolean, payload: String) {
        val js = "__pyassistResolve(${JSONObject.quote(reqId)}, $ok, ${JSONObject.quote(payload)})"
        mainHandler.post { deliver(js) }
    }

    /** 页面销毁时停掉在跑的收集协程。 */
    fun destroy() = scope.cancel()

    /** 运行时日志：追加 logs/runtime.log（超 128KB 截头保尾；AI 排障经 agent read_webapp_file 读它）。 */
    private fun appendRuntimeLog(text: String) {
        try {
            val dir = File(appDir, "logs").apply { mkdirs() }
            val f = File(dir, "runtime.log")
            f.appendText(text + "\n")
            if (f.length() > 128 * 1024) {
                val tail = f.readText().takeLast(64 * 1024)
                f.writeText(tail)
            }
        } catch (_: Exception) {
        }
    }


    companion object {
        private const val RUN_TIMEOUT_MS = 130_000L

        /** 常量时间比较桥凭证（纯函数，单测直调）；任一方为空一律拒绝。 */
        internal fun tokenMatches(expected: String?, presented: String?): Boolean {
            if (expected.isNullOrEmpty() || presented.isNullOrEmpty()) return false
            return java.security.MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                presented.toByteArray(Charsets.UTF_8)
            )
        }

        /** 结构化返回约定：输出里最后一行 {"result": ...} 的 result 值提取（kotlinx 解析，JVM 可测）。
         *  脚本 print(json.dumps({"result": 数据})) 即完成结构化返回。 */
        internal fun parseResultLine(lines: List<String>): kotlinx.serialization.json.JsonElement? {
            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            for (line in lines.asReversed()) {
                val t = line.trim()
                if (t.startsWith("{\"result\"")) {
                    try {
                        val el = json.parseToJsonElement(t)
                        val v = (el as? kotlinx.serialization.json.JsonObject)?.get("result")
                        if (v != null) return v
                    } catch (_: Exception) {
                    }
                }
            }
            return null
        }

        /** JsonElement → org.json 值（响应拼装用；经 JSON 文本中转）。 */
        internal fun toOrgJson(v: kotlinx.serialization.json.JsonElement): Any? =
            try {
                org.json.JSONTokener(v.toString()).nextValue()
            } catch (_: Exception) {
                v.toString()
            }
    }
}
