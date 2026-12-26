package com.pyassist.webapp

import android.annotation.SuppressLint
import android.content.Intent
import android.os.FileObserver
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.CircularProgressIndicator
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.pyassist.ui.theme.LiquidTopBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * WebApp 容器页：全屏 WebView 运行 React(htm/preact) 应用。
 * 打开流程：读 manifest → 权限申请（pendingPerms 非空先弹窗）→ 依赖准备（npm/pip）→ 装配壳页 → loadUrl。
 * 壳与模块全部由 [ContainerClient] 在虚拟域 https://webapp.local 拦截供给（file:// 下 ESM 被 CORS 禁）。
 * 状态互通：监听 panel_state/webapp_<appId>.json，变化即 __pyassistState 推给页面（panel.set 实时上屏）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebAppScreen(appId: String, onBack: () -> Unit, onEditFile: (String) -> Unit = {}) {
    val context = LocalContext.current

    var phase by remember { mutableStateOf("准备中…") }   // 纯进度文案（展示用，不再承担状态机）
    var prepared by remember { mutableStateOf<WebAppLoader.Prepared?>(null) }
    var permAsk by remember { mutableStateOf<List<String>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var bridgeRef by remember { mutableStateOf<WebAppBridge?>(null) }
    var showPermManage by remember { mutableStateOf(false) }
    var permVersion by remember { mutableStateOf(0) }   // 授权变更计数：驱动管理弹窗重读
    var manifestChanged by remember { mutableStateOf(false) }   // GUI 授权补过 manifest 声明 → 关弹窗时重装配
    var showTriggers by remember { mutableStateOf(false) }      // 定时运行对话框
    var moreMenu by remember { mutableStateOf(false) }          // ⋮ 溢出菜单
    var showAppInfo by remember { mutableStateOf(false) }       // 应用信息对话框（改名/图标）

    // 文件选择器（政策库等长文本导入）：Compose 层注册 launcher，结果回传给桥
    var pendingFileCallback by remember { mutableStateOf<((Pair<String, String>?) -> Unit)?>(null) }
    val fileLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        if (uri == null) {
            cb?.invoke(null)
            return@rememberLauncherForActivityResult
        }
        // 读文件内容（txt/md 文本，限 2MB 防 OOM）
        try {
            val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) c.getString(idx) else "未命名.txt"
            } ?: "未命名.txt"
            val text = context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > 2 * 1024 * 1024) return@use null
                String(bytes, Charsets.UTF_8)
            }
            cb?.invoke(if (text != null) Pair(name, text) else null)
        } catch (e: Exception) {
            android.util.Log.w("WebAppScreen", "文件读取失败: $e")
            cb?.invoke(null)
        }
    }
    val filePickerHandler: suspend () -> Pair<String, String>? = remember(fileLauncher) {
        {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                pendingFileCallback = { result -> cont.resume(result) {} }
                fileLauncher.launch(arrayOf("text/plain", "text/markdown", "*/*"))
            }
        }
    }
    var nameOverride by remember { mutableStateOf<String?>(null) }  // 改名后标题即时生效（列表靠 ON_RESUME 重扫）
    var showDebug by remember { mutableStateOf(false) }         // 调试抽屉
    val debugLines = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    // 装配触发器：开页/授权决定/声明变更 都经它重启流程（血泪：拿 phase 字符串当 key，
    // 同值赋不进去 → LaunchedEffect 不重启 → 永卡「准备依赖」；改文案取消竞态也一并消失）
    var prepareTrigger by remember { mutableStateOf(0) }

    // 打开/重装流程：读 manifest → 权限申请（有待批则先弹窗，流程在此挂起）→ 依赖准备 → 装配
    LaunchedEffect(appId, prepareTrigger) {
        prepared = null
        loadError = null
        phase = "准备中…"
        try {
            val manifest = withContext(Dispatchers.IO) {
                WebAppStore.readManifest(WebAppStore.appDir(context, appId))
            }
            val pending = WebAppStore.pendingPerms(context, appId, manifest)
            if (pending.isNotEmpty()) {
                permAsk = pending
                return@LaunchedEffect   // 授权弹窗回调里 prepareTrigger++ 重启本流程
            }
            phase = "准备依赖…"
            val bus = EntryPointAccessors.fromApplication(
                context.applicationContext, AppEntryPoint::class.java
            ).executionBus()
            val result = WebAppLoader.prepare(context, appId) { spec ->
                phase = "安装 Python 依赖：$spec"   // 纯文案，不再参与流程控制
                bus.installPackage(spec).ok
            }
            prepared = result
        } catch (e: Exception) {
            loadError = "容器加载失败：${e.message}"
        }
    }

    // 状态回流推送：FileObserver 监听状态目录（监听单文件对「文件尚不存在」不生效），
    // 过滤出本容器的状态文件；启动即推一次当前快照（页面无需等首次变更）
    DisposableEffect(appId, prepared != null) {
        if (prepared == null) return@DisposableEffect onDispose {}
        val sid = WebAppStore.stateId(appId)
        val dir = WebAppStore.stateDir(context).apply { mkdirs() }
        val stateFile = File(dir, "$sid.json")
        fun push() {
            val values = readStateForPush(stateFile)
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.__pyassistState && __pyassistState(${org.json.JSONObject.quote(values)})", null
                )
            }
        }
        val observer = object : FileObserver(dir.absolutePath, CREATE or CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == "$sid.json") push()
            }
        }
        observer.startWatching()
        push()
        onDispose { observer.stopWatching() }
    }

    DisposableEffect(Unit) {
        onDispose {
            bridgeRef?.destroy()
            webViewRef?.destroy()
        }
    }

    // 返回优先级（统一审计 P3）：调试抽屉开着先收 → WebView 有历史先 goBack（hash 路由多页应用逐级回退）
    //  → 否则退出页面。canGoBack 在 handler 内实时读（WebView 导航不触发 Compose 重组，
    //  写进 enabled 会拿到过期值）。alert 类弹窗由系统 dismissOnBackPress 默认处理，不占这里。
    androidx.activity.compose.BackHandler(enabled = showDebug || webViewRef != null) {
        val wv = webViewRef
        if (showDebug) showDebug = false
        else if (wv != null && wv.canGoBack()) wv.goBack()
        else onBack()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        com.pyassist.ui.theme.LiquidTopBar(
            title = nameOverride ?: (prepared?.manifest?.name?.ifBlank { appId } ?: appId),
            onBack = onBack,
            actions = {
                // 调试抽屉（console/页面错误实时捕获）
                IconButton(onClick = { showDebug = !showDebug }) {
                    Icon(
                        Icons.Default.Info, contentDescription = "调试日志",
                        tint = if (showDebug) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // 权限管理（更改授权入口：逐项开关，桥调用实时重读即时生效）
                IconButton(onClick = { showPermManage = true }) {
                    Icon(Icons.Default.Lock, contentDescription = "权限管理")
                }
                // 编辑入口文件（index.js/main.jsx 等，依 manifest.entry）
                val entry = prepared?.manifest?.entry
                if (entry != null) {
                    IconButton(onClick = { onEditFile(entry) }) {
                        Icon(Icons.Default.Edit, contentDescription = "编辑入口文件")
                    }
                }
                // 更多：应用信息 / 定时运行 / 桌面快捷方式
                Box {  // 锚点盒：菜单贴按钮弹出
                IconButton(onClick = { moreMenu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                GlassDropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("应用信息（名称/图标）") },
                        onClick = { moreMenu = false; showAppInfo = true }
                    )
                    DropdownMenuItem(
                        text = { Text("定时运行") },
                        onClick = { moreMenu = false; showTriggers = true }
                    )
                    DropdownMenuItem(
                        text = { Text("添加桌面快捷方式") },
                        onClick = {
                            moreMenu = false
                            val m = prepared?.manifest
                            val requested = com.pyassist.trigger.manual.ShortcutHelper.createOrUpdateWebapp(
                                context, appId, m?.name ?: appId, m?.icon ?: "🌐"
                            )
                            android.widget.Toast.makeText(
                                context,
                                if (requested) "已请求添加到桌面"
                                else "当前桌面不支持自动钉快捷方式：长按桌面 PyAssist 图标，把「打开应用」快捷方式拖出来即可",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    )
                }
                }
            }
        )
        when {
            loadError != null -> CenterMsg(loadError!!)
            permAsk != null -> Unit   // 弹窗在下面覆盖
            prepared == null -> Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator()
                Text(phase, modifier = Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> WebAppView(
                appId = appId,
                prepared = prepared!!,
                filePickerHandler = filePickerHandler,
                onLog = { line ->
                    // 调试抽屉环形缓冲（300 行封顶，丢最老）
                    if (debugLines.size >= 300) debugLines.removeAt(0)
                    debugLines.add(line)
                },
                onReady = { wv, bridge -> webViewRef = wv; bridgeRef = bridge }
            )
        }
        // 调试抽屉：页面 console/未捕获错误实时列表（容器 logs/runtime.log 有持久副本，agent 可读）
        if (showDebug) {
            DebugDrawer(
                lines = debugLines,
                onClear = { debugLines.clear() },
                onClose = { showDebug = false }
            )
        }
    }

    if (showTriggers) {
        WebAppTriggersDialog(appId = appId, onDismiss = { showTriggers = false })
    }

    // 应用信息：改名/换图标（只改 manifest 展示字段，目录名=appId 不动 → 快捷方式/触发器/状态全不断）
    if (showAppInfo) {
        val cur = prepared?.manifest
        var name by remember { mutableStateOf(cur?.name ?: appId) }
        var icon by remember { mutableStateOf(cur?.icon ?: "🌐") }
        GlassDialog(
            onDismissRequest = { showAppInfo = false },
            title = { Text("应用信息") },
            text = {
                Column {
                    androidx.compose.material3.OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("名称") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = icon, onValueChange = { icon = it },
                        label = { Text("图标（emoji）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val m = cur
                    if (m != null) {
                        try {
                            WebAppStore.writeManifest(
                                WebAppStore.appDir(context, appId),
                                m.copy(name = name.trim().ifBlank { appId },
                                       icon = icon.trim().ifBlank { "🌐" })
                            )
                            nameOverride = name.trim().ifBlank { appId }
                        } catch (_: Exception) {
                        }
                    }
                    showAppInfo = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showAppInfo = false }) { Text("取消") } }
        )
    }

    // 权限申请弹窗：列出申请的权限与用途，允许/拒绝都记住（拒绝不再反复弹）
    permAsk?.let { pending ->
        GlassDialog(
            onDismissRequest = {},
            title = { Text("应用权限申请") },
            text = {
                Column {
                    Text("「${appId}」申请以下能力：", style = MaterialTheme.typography.bodyMedium)
                    pending.forEach { perm ->
                        Text("· ${WebAppPerms.label(perm)}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    WebAppStore.recordPerms(context, appId, pending, allow = true)
                    permAsk = null
                    prepareTrigger++
                }) { Text("允许") }
            },
            dismissButton = {
                TextButton(onClick = {
                    WebAppStore.recordPerms(context, appId, pending, allow = false)
                    permAsk = null
                    prepareTrigger++
                }) { Text("拒绝") }
            }
        )
    }

    // 权限管理弹窗（全 GUI，不用碰 manifest.json）：能力逐项开关 + 页面联网白名单。
    // 授予 = 自动补 manifest 声明 + 记入授权；收回 = 桥调用立即拒绝。声明/白名单变更后重装配页面让桥拿到新清单。
    if (showPermManage) {
        @Suppress("UNUSED_EXPRESSION") permVersion   // 读取授权集合的重组触发器
        val granted = WebAppStore.grantedPerms(context, appId)
        var netOn by remember { mutableStateOf(prepared?.manifest?.netAllow != null) }
        var domains by remember {
            mutableStateOf(prepared?.manifest?.netAllow?.filter { it != "*" }?.joinToString(", ") ?: "")
        }

        fun closeDialog() {
            showPermManage = false
            // 网络白名单落盘（变了才写；域名空=全放行）
            val want: List<String>? = when {
                !netOn -> null
                domains.isBlank() -> listOf("*")
                else -> domains.split(",", "，").map { it.trim() }.filter { it.isNotBlank() }
            }
            if (want != prepared?.manifest?.netAllow &&
                WebAppStore.setNetAllow(context, appId, want)
            ) {
                manifestChanged = true
            }
            if (manifestChanged) {
                manifestChanged = false
                prepareTrigger++   // 重装配（LaunchedEffect 内会重置 prepared/phase）
            }
        }

        GlassDialog(
            onDismissRequest = { closeDialog() },
            title = { Text("权限管理") },
            text = {
                Column(modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    Text(
                        "授予即生效；收回后对应能力立即被禁止。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                    WebAppPerms.ALL.forEach { perm ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                WebAppPerms.label(perm),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            androidx.compose.material3.Switch(
                                checked = perm in granted,
                                onCheckedChange = { allow ->
                                    if (allow && WebAppStore.declarePerm(context, appId, perm)) {
                                        manifestChanged = true   // 声明变了 → 关弹窗时重装配
                                    }
                                    WebAppStore.setPerm(context, appId, perm, allow)
                                    permVersion++
                                }
                            )
                        }
                    }
                    // 页面网络白名单（脚本联网走 run_script 授权，不受此限）
                    androidx.compose.material3.HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "允许页面联网（fetch/图片/子资源）",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        androidx.compose.material3.Switch(
                            checked = netOn,
                            onCheckedChange = { netOn = it }
                        )
                    }
                    if (netOn) {
                        androidx.compose.material3.OutlinedTextField(
                            value = domains, onValueChange = { domains = it },
                            label = { Text("允许的域名（逗号分隔；留空=全部放行）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { closeDialog() }) { Text("完成") }
            }
        )
    }
}

@Composable
private fun CenterMsg(text: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(24.dp))
    }
}

/** 读状态文件 values（推送用，独立实现避免触碰 bridge 内部）。 */
private fun readStateForPush(stateFile: File): String {
    if (!stateFile.isFile) return "{}"
    return try {
        val obj = org.json.JSONObject(stateFile.readText())
        (obj.optJSONObject("values") ?: org.json.JSONObject()).toString()
    } catch (_: Exception) {
        "{}"
    }
}

/** 调试抽屉：底部固定面板，等宽字体滚动日志（console + 页面未捕获错误），可清空。 */
@Composable
private fun DebugDrawer(lines: List<String>, onClear: () -> Unit, onClose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(260.dp)
            // 语义深色代码区（跟随主题，不写死）
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "调试日志（${lines.size}）", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onClear) { Text("清空", style = MaterialTheme.typography.labelMedium) }
            TextButton(onClick = onClose) { Text("收起", style = MaterialTheme.typography.labelMedium) }
        }
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)
        ) {
            items(lines.size) { i ->
                Text(
                    lines[i],
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebAppView(
    appId: String,
    prepared: WebAppLoader.Prepared,
    filePickerHandler: (suspend () -> Pair<String, String>?)?,
    onLog: (String) -> Unit,
    onReady: (WebView, WebAppBridge) -> Unit
) {
    val context = LocalContext.current
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // 安全基线：本地文件/内容访问全关（页面内容由虚拟域拦截供给，不依赖 file 协议）
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                @Suppress("DEPRECATION")
                settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                settings.allowUniversalAccessFromFileURLs = false

                webViewClient = ContainerClient(
                    ctx.applicationContext, appId, prepared.shellHtml, prepared.manifest.netAllow
                )
                // console.* 转发调试抽屉（同时保留 logcat 默认行为）
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                        onLog("[console] ${message.message()}  @${message.sourceId().substringAfterLast('/')}:${message.lineNumber()}")
                        return false
                    }
                }
                val bridge = WebAppBridge(
                    context = ctx.applicationContext,
                    appId = appId,
                    manifest = prepared.manifest,
                    isLocalPage = { url?.startsWith("https://${WebAppLoader.HOST}/") == true },
                    deliver = { js -> evaluateJavascript(js, null) },
                    bridgeToken = prepared.bridgeToken,
                    onLog = onLog
                )
                addJavascriptInterface(bridge, "__PyAssistNative")
                // 文件选择器（政策库等需要导入长文本的场景）：Screen 层注册的 launcher 经参数传入
                bridge.filePicker = filePickerHandler
                loadUrl(WebAppLoader.pageUrl(appId))
                onReady(this, bridge)
            }
        }
    )
}

/**
 * 容器资源供给：只服务 webapp.local 虚拟域，其余一律放行系统默认（远程网页可开但拿不到桥）。
 * /app/<appId>/… → 容器目录（index.html 返回装配好的壳）；/shell/… → assets 内核；/pkg/… → npm 缓存；
 * /npm/… → jsdelivr 二级依赖运行时代理（回源+落 webpkgs 缓存，离线复用）。
 */
internal class ContainerClient(
    private val context: android.content.Context,
    private val appId: String,
    private val shellHtml: String,
    private val netAllow: List<String>?
) : WebViewClient() {

    override fun shouldInterceptRequest(
        view: WebView, request: WebResourceRequest
    ): WebResourceResponse? {
        val uri = request.url
        if (uri.host != WebAppLoader.HOST) {
            // 网络白名单闸（manifest.net_allow）：页面侧 fetch/XHR/子资源出网全过这里。
            // 未声明=全禁；"*"=全放行；否则域名后缀白名单。拦截回 403（页面收到明确错误而非挂起）
            if (uri.scheme == "http" || uri.scheme == "https") {
                if (!WebAppStore.hostAllowed(uri.host ?: "", netAllow)) {
                    return WebResourceResponse(
                        "text/plain", "utf-8", 403, "Blocked by net_allow",
                        emptyMap(), "".byteInputStream()
                    )
                }
            }
            return null
        }
        val path = uri.path ?: "/"
        return when {
            path == "/app/$appId/" || path == "/app/$appId/index.html" ->
                WebResourceResponse("text/html", "utf-8", shellHtml.byteInputStream())
            path.startsWith("/shell/") -> assetResponse(path.removePrefix("/shell/"))
            // /npm/… → 二级依赖代理（jsdelivr +esm 的传递依赖引用了 CDN 绝对路径，页面同源化成 webapp.local/npm/…）
            path.startsWith("/npm/") -> WebAppLoader.fetchTransitive(context, path)?.let {
                WebResourceResponse("text/javascript", "utf-8", FileInputStream(it))
            }
            path.startsWith("/pkg/") -> fileResponse(
                File(WebAppStore.pkgsDir(context), safe(path.removePrefix("/pkg/"))))
            path.startsWith("/app/$appId/") -> fileResponse(
                File(WebAppStore.appDir(context, appId), safe(path.removePrefix("/app/$appId/"))))
            else -> WebResourceResponse("text/plain", "utf-8", "404".byteInputStream())
        }
    }

    /** 站外链接一律交给系统浏览器（容器页不充当通用浏览器，也避免远程页拿到桥）。 */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (request.url.host == WebAppLoader.HOST) return false
        try {
            view.context.startActivity(
                Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
        return true
    }

    /** 路径消毒：禁 .. 逃逸。 */
    private fun safe(rel: String): String = rel.replace("..", "_").trimStart('/')

    private fun assetResponse(name: String): WebResourceResponse? = try {
        WebResourceResponse(mimeOf(name), "utf-8",
            context.assets.open("webapp_shell/${safe(name)}"))
    } catch (_: Exception) {
        null
    }

    private fun fileResponse(f: File): WebResourceResponse? {
        if (!f.isFile) return null
        return try {
            WebResourceResponse(mimeOf(f.name), null, FileInputStream(f))
        } catch (_: Exception) {
            null
        }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "")) {
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "html" -> "text/html"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "svg" -> "image/svg+xml"
        "webp" -> "image/webp"
        "woff", "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }
}
