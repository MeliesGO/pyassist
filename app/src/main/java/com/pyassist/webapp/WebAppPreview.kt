package com.pyassist.webapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * WebApp 离屏预览渲染（B 阶段：agent 交付前验收 verify_webapp 的采集面）。
 *
 * 主线程建无窗口 WebView（软件层渲染），与 WebAppScreen 同一 [ContainerClient] 资源供给、
 * 同一 [WebAppBridge] 真桥——页面 PyAssist.* 调用（含 runScript 取数）真实生效，验收语义 =
 * 真实渲染真实取数，不是静态检查。console 消息、页面标题、prepare 问题一并回传。
 *
 * 已知限制：软件画布下 WebGL（three.js）内容可能截出黑块——DOM/文字/2D 部分照常可判；
 * 截图落 filesDir/workspace/preview/<appId>.png（每次覆盖，无累积）。
 */
object WebAppPreview {

    /**
     * 离屏渲染 [appId] 页面并截图。返回 {ok, shot, width, height, title, console[], problems[]} 或 {ok:false, error, console[]}。
     * [route] 非空 = hash 路由（如 "/stats"）：加载地址直接带 #route，appkit 路由启动即落在该页
     * （verify_webapp 的 route 参数，多页应用逐页验收；缺省首页，行为不变）。
     *
     * ⚠️ 多进程纪律：本函数经 AgentApi 在 :py 进程执行，而 WebView 数据目录锁同一时刻只允许一个进程持有
     * （真机事故：:py 用默认目录建了 WebView 后，主进程再开 webapp 全部 FATAL）——
     * 故 :py 的预览 WebView 一律用独立数据目录后缀（官方多进程方案，API 28+），守卫见 [PyWebViewEnv]；
     * 代价是预览的 DOM storage/cookie 与主进程隔离（验收场景无影响：数据都走桥/vdb，不依赖本地存储）。
     */
    suspend fun capture(ctx: Context, appId: String, route: String? = null, settleMs: Long = 4000): JSONObject {
        // pip 依赖跳过（验收不重装环境；首次真实打开/试跑时才装），npm 依赖照常拉齐
        val prepared = WebAppLoader.prepare(ctx, appId) { true }
        return withContext(Dispatchers.Main) {
            PyWebViewEnv.ensure()
            val console = mutableListOf<String>()
            val dm = ctx.resources.displayMetrics
            val w = (390 * dm.density).toInt()
            val h = (780 * dm.density).toInt()
            val webView = WebView(ctx)
            try {
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                // 与 WebAppScreen 同一安全基线：本地文件/内容访问全关（虚拟域拦截供给）
                webView.settings.allowFileAccess = false
                webView.settings.allowContentAccess = false
                webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                webView.webViewClient = ContainerClient(
                    ctx.applicationContext, appId, prepared.shellHtml, prepared.manifest.netAllow
                )
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                        if (console.size < 30) {
                            console += "[${m.messageLevel()}] ${m.message()} " +
                                "@${m.sourceId().substringAfterLast('/')}:${m.lineNumber()}"
                        }
                        return false
                    }
                }
                val bridge = WebAppBridge(
                    context = ctx.applicationContext,
                    appId = appId,
                    manifest = prepared.manifest,
                    isLocalPage = { webView.url?.startsWith("https://${WebAppLoader.HOST}/") == true },
                    deliver = { js -> webView.evaluateJavascript(js, null) },
                    bridgeToken = prepared.bridgeToken,
                    onLog = { }
                )
                webView.addJavascriptInterface(bridge, "__PyAssistNative")
                // 离屏布局：measure+layout 后即可 draw 到软件画布（无窗口渲染的关键三步）
                webView.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                webView.layout(0, 0, w, h)
                val url = WebAppLoader.pageUrl(appId) +
                    (route?.takeIf { it.isNotBlank() }?.let { "#" + it.trimStart('#') } ?: "")
                webView.loadUrl(url)
                delay(settleMs)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                webView.draw(Canvas(bmp))
                val dir = File(ctx.filesDir, "workspace/preview").apply { mkdirs() }
                val shot = File(dir, "$appId.png")
                FileOutputStream(shot).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
                JSONObject()
                    .put("ok", true)
                    .put("shot", shot.absolutePath)
                    .put("width", w).put("height", h)
                    .put("title", webView.title ?: "")
                    .put("console", JSONArray(console))
                    .put("problems", JSONArray(prepared.problems))
            } catch (t: Throwable) {
                JSONObject()
                    .put("ok", false)
                    .put("error", "${t.javaClass.simpleName}: ${t.message}")
                    .put("console", JSONArray(console))
            } finally {
                webView.destroy()
            }
        }
    }
}
