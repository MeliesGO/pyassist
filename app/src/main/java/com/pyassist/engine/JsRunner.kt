package com.pyassist.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.pyassist.api.NotifyApi
import com.pyassist.data.LogRepository
import com.pyassist.ui.panel.PanelStateMerge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

/** JS 引擎句柄（ExecutionBus 停止/超时持有）：interrupt = 硬杀本次执行（销毁宿主 WebView，渲染进程整体回收）。 */
interface JsEngineHandle {
    fun interrupt()
}

/**
 * JS 脚本执行器（WebApp 容器逻辑层）：无头 WebView 即 JS 引擎（Chromium V8，async/await/模块语义全支持）。
 * 零新增依赖——原计划的 quickjs-kt 与项目 Kotlin 2.1.0 锁定不兼容（见其稳定线均为 Kotlin 2.3+ 编译），
 * 且 WebView 方案停止语义更强：destroy 直接回收渲染进程，死循环脚本也能硬杀。
 *
 * 线程模型：WebView 全部操作在主线程（evaluateJavascript 只是投递，JS 在渲染进程跑，不卡 UI）；
 * @JavascriptInterface 回调在 JavaBridge 线程，emit/状态读写线程安全，收尾一律切回主线程。
 *
 * 宿主 API（页面注入，与 bridge 同源语义）：
 * - console.log/info/warn/error → run_logs 输出
 * - pyassist.toast/notify → Toast / 系统通知
 * - pyassist.setState/getState → 容器状态（extras 带 __panel_id/__panel_state_dir 时可用，否则 no-op）
 * - pyassist.param(key, 默认值)/params() → extras 参数（参数缺失回落默认值；表单化推断见 ScriptParamExtractor 轨道 C）
 * - 顶层 await 可用；返回值（最后表达式/显式 return）经 __jsHost.finish 回传并作为输出收尾
 * 无 fetch 注入、无文件访问——网络/系统能力不默认开放（安全纪律）。
 */
class JsRunner(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 执行 .js 脚本，返回终态（SUCCESS/FAILED/INTERRUPTED——后者由总线按触发源映射 TIMEOUT/KILLED）。
     * register 句柄供总线停止/超时中断；unregister 在收尾时回调。
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun execute(
        logId: Long,
        scriptPath: String,
        extras: Map<String, String>,
        emit: (String) -> Unit,
        register: (JsEngineHandle) -> Unit,
        unregister: () -> Unit
    ): String {
        val file = File(scriptPath)
        if (!file.isFile) {
            emit("JS 脚本不存在: $scriptPath\n")
            return LogRepository.STATUS_FAILED
        }
        val code = try {
            file.readText()
        } catch (e: Exception) {
            emit("读取失败: ${e.message}\n")
            return LogRepository.STATUS_FAILED
        }

        return suspendCancellableCoroutine { cont ->
            val finished = AtomicBoolean(false)
            lateinit var webView: WebView

            fun cleanup() {
                unregister()
                try {
                    webView.destroy()
                } catch (_: Exception) {
                }
            }

            fun finishWith(status: String) {
                if (!finished.compareAndSet(false, true)) return
                mainHandler.post {
                    cleanup()
                    if (cont.isActive) cont.resume(status)
                }
            }

            val host = HostBridge(
                extras = extras,
                emit = emit,
                onResult = { payload ->
                    // JS 返回值统一包成 {"result":...} 输出末行——与 Python 的结构化约定同构，
                    // 桥 parseResultLine 不分引擎一致提取（互调/页面拿 result 字段）
                    if (payload != null && payload != "null" && payload.isNotBlank()) {
                        emit("{\"result\":" + payload + "}\n")
                    }
                    finishWith(LogRepository.STATUS_SUCCESS)
                },
                onError = { err ->
                    emit("[ERR] $err\n")
                    finishWith(LogRepository.STATUS_FAILED)
                },
                context = context
            )

            mainHandler.post {
                try {
                    webView = WebView(context)
                    webView.settings.javaScriptEnabled = true
                    webView.addJavascriptInterface(host, "__jsHost")
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            view.evaluateJavascript(BOOTSTRAP_JS, null)
                            view.evaluateJavascript(wrapUserCode(code), null)
                        }
                    }
                    register(object : JsEngineHandle {
                        override fun interrupt() = finishWith(JsRunner.STATUS_INTERRUPTED)
                    })
                    webView.loadDataWithBaseURL(
                        "https://jsrunner.local/", "<html><body></body></html>",
                        "text/html", "utf-8", null
                    )
                } catch (e: Exception) {
                    emit("[ERR] JS 引擎初始化失败: ${e.message}\n")
                    finishWith(LogRepository.STATUS_FAILED)
                }
            }
            // 协程被取消（进程收尾等）也要杀引擎，防泄漏
            cont.invokeOnCancellation { finishWith(STATUS_INTERRUPTED_CANCELED) }
        }.let { status ->
            // 协程取消路径统一归 INTERRUPTED（由总线映射）
            if (status == STATUS_INTERRUPTED_CANCELED) JsRunner.STATUS_INTERRUPTED else status
        }
    }

    /** 用户代码包装：async IIFE（顶层 await 可用）+ try/catch 兜底 + 返回值经 finish 回传。 */
    internal fun wrapUserCode(code: String): String = Companion.wrapUserCode(code)

    /** JS→Kotlin 宿主桥（运行在 JavaBridge 线程；状态读写/emit 线程安全，UI 操作切主线程）。 */
    private inner class HostBridge(
        private val extras: Map<String, String>,
        private val emit: (String) -> Unit,
        private val onResult: (String?) -> Unit,
        private val onError: (String) -> Unit,
        private val context: Context,
    ) {
        @JavascriptInterface
        fun log(text: String) = emit(text + "\n")

        @JavascriptInterface
        fun finish(resultJson: String?) = onResult(resultJson)

        @JavascriptInterface
        fun error(message: String) = onError(message)

        @JavascriptInterface
        fun toast(text: String) {
            mainHandler.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface
        fun notify(title: String, text: String) =
            NotifyApi(context).notify(title.ifBlank { "PyAssist" }, text, title.hashCode())

        @JavascriptInterface
        fun clipboardGet(): String = com.pyassist.api.ClipboardApi(context).get()

        @JavascriptInterface
        fun clipboardSet(text: String) = com.pyassist.api.ClipboardApi(context).set(text)

        @JavascriptInterface
        fun vibrate(ms: Int) = com.pyassist.api.DeviceApi(context).vibrate(ms)

        /**
         * JS 逻辑层调 Python（互调补丁）：限容器内 .py（__webapp_dir 由调用方注入；
         * 库 JS 脚本无容器上下文 → 返回错误）。阻塞当前渲染桥线程等执行完（不碰主线程），
         * 返回 JSON：{ok, status, output, result?}（result=末行 {"result":..} 结构化约定）。
         */
        @JavascriptInterface
        fun runScript(path: String, paramsJson: String): String {
            val webappDir = extras["__webapp_dir"]?.let { File(it) }
                ?: return """{"ok":false,"error":"无容器上下文（库脚本不支持互调）"}"""
            val rel = path.replace('\\', '/').trimStart('/')
            if (rel.isBlank() || ".." in rel.split('/') || !rel.endsWith(".py")) {
                return """{"ok":false,"error":"互调限容器内 .py：$path"}"""
            }
            val f = File(webappDir, rel).canonicalFile
            if (!f.path.startsWith(webappDir.canonicalPath + File.separator) || !f.isFile) {
                return """{"ok":false,"error":"脚本不存在：$rel"}"""
            }
            val sub = mutableMapOf(
                "trigger" to "webapp-js",
                "__panel_id" to (extras["__panel_id"] ?: ""),
                "__panel_state_dir" to (extras["__panel_state_dir"] ?: ""),
                "__webapp_dir" to webappDir.absolutePath
            )
            try {
                val params = JSONObject(paramsJson.ifBlank { "{}" })
                params.keys().forEach { k -> sub[k] = params.optString(k) }
            } catch (_: Exception) {
            }
            return kotlinx.coroutines.runBlocking {
                try {
                    val bus = dagger.hilt.android.EntryPointAccessors.fromApplication(
                        context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
                    ).executionBus()
                    val outLines = java.util.Collections.synchronizedList(mutableListOf<String>())
                    @Suppress("VolatileCanBeUsed") var myLogId = -1L
                    val statusDeferred = kotlinx.coroutines.CompletableDeferred<String>()
                    val outJob = kotlinx.coroutines.GlobalScope.launch {
                        bus.outputEvents.collect { if (it.logId == myLogId) outLines.add(it.text) }
                    }
                    val stJob = kotlinx.coroutines.GlobalScope.launch {
                        bus.statusEvents.collect { if (it.logId == myLogId) statusDeferred.complete(it.status) }
                    }
                    myLogId = bus.startExecutionWithPath(
                        0L, f.absolutePath, "互调/${f.name}", "webapp", sub
                    )
                    val status = kotlinx.coroutines.withTimeoutOrNull(130_000L) {
                        statusDeferred.await()
                    } ?: "TIMEOUT"
                    outJob.cancel(); stJob.cancel()
                    val resp = JSONObject()
                        .put("ok", status == "SUCCESS").put("status", status)
                        .put("output", outLines.joinToString("").takeLast(4096))
                    com.pyassist.webapp.WebAppBridge.parseResultLine(outLines)?.let {
                        resp.put("result", com.pyassist.webapp.WebAppBridge.toOrgJson(it))
                    }
                    resp.toString()
                } catch (e: Exception) {
                    """{"ok":false,"error":"执行异常：${e.message}"}"""
                }
            }
        }

        @JavascriptInterface
        fun param(key: String): String? = extras[key]

        @JavascriptInterface
        fun params(): String = JSONObject(extras).toString()

        @JavascriptInterface
        fun setState(key: String, value: String) {
            val dir = extras["__panel_state_dir"]?.let { File(it) }
            val sid = extras["__panel_id"] ?: ""
            // 单值上限 64KB（状态是卡片通道不是存储仓；与页面桥同约束）
            if (key.isBlank() || dir == null || sid.isBlank() || value.length > 64 * 1024) return
            dir.mkdirs()
            PanelStateMerge.mergeValues(dir, sid, mapOf(key to value))
        }

        @JavascriptInterface
        fun getState(key: String): String? {
            val dir = extras["__panel_state_dir"]?.let { File(it) } ?: return null
            val sid = extras["__panel_id"] ?: return null
            // 委托 WebAppStore 唯一正确读法（JsonPrimitive.content 解码转义，防含引号的值被读烂）
            val values = com.pyassist.webapp.WebAppStore.readStateValues(File(dir, "$sid.json"))
            return if (key.isBlank()) JSONObject(values).toString() else values[key]
        }
    }

    companion object {
        /** 引擎被中断（总线映射为 TIMEOUT/KILLED——看触发源是超时任务还是手动停止）。 */
        const val STATUS_INTERRUPTED = "INTERRUPTED"

        /** 内部：协程取消路径的占位终态（不外泄，归一为 INTERRUPTED）。 */
        private const val STATUS_INTERRUPTED_CANCELED = "INTERRUPTED_CANCELED"

        /** 用户代码包装（纯函数，单测直调）：async IIFE（顶层 await）+ try/catch + 返回值经 finish 回传。 */
        internal fun wrapUserCode(code: String): String = """
(async function(){
  try {
    var __r = await (async function(){
$code
})();
    __jsHost.finish(JSON.stringify(__r === undefined ? null : __r));
  } catch(e) {
    __jsHost.error(String((e && e.stack) || e));
  }
})();
""".trimIndent()

        /** 控制台与 pyassist 对象注入（先于用户代码执行）。 */
        private const val BOOTSTRAP_JS = """
(function(){
  function __fmt(v){ try { return typeof v === 'string' ? v : JSON.stringify(v); } catch(e){ return String(v); } }
  var __log = function(tag, args){ __jsHost.log((tag || '') + Array.prototype.map.call(args, __fmt).join(' ')); };
  console = {
    log: function(){ __log('', arguments); },
    info: function(){ __log('', arguments); },
    warn: function(){ __log('[warn] ', arguments); },
    error: function(){ __log('[ERR] ', arguments); }
  };
  window.pyassist = {
    toast: function(t){ __jsHost.toast(String(t)); },
    notify: function(t, x){ __jsHost.notify(String(t), String(x)); },
    clipboardGet: function(){ return __jsHost.clipboardGet(); },
    clipboardSet: function(t){ __jsHost.clipboardSet(String(t)); },
    vibrate: function(ms){ __jsHost.vibrate(ms || 200); },
    // JS 逻辑层调 Python（互调）：限容器内 .py；同步阻塞等结果，返回 {ok,status,output,result?}
    runScript: function(p, params){ return JSON.parse(__jsHost.runScript(String(p), JSON.stringify(params || {}))); },
    setState: function(k, v){ __jsHost.setState(String(k), String(v)); },
    getState: function(k){ return __jsHost.getState(k == null ? '' : String(k)); },
    param: function(k, d){ var v = __jsHost.param(String(k)); return (v === null || v === undefined) ? (d === undefined ? null : d) : v; },
    params: function(){ return __jsHost.params(); },
    log: function(){ __log('', arguments); }
  };
})();
"""
    }
}
