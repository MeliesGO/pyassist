package com.pyassist.ui.settings

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.trigger.http.HttpTriggerServer
import com.pyassist.data.NetTokenStore
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.webide.WebIdeServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 互联设置页（Step 37）：其他端连接本设备的统一入口——
 * 连接凭证（共用兜底 token + 各服务卡内的分口 token/绑定开关）、HTTP 触发服务（8765）、
 * Web IDE 与 MCP 服务端（8766）、远程文件访问、pyassist:// 深链说明。
 * Step 24 前 token 只能在脚本触发器页「HTTP 触发」弹窗里看，太隐蔽，故汇总到此。
 * 2026-09 UX 重组：MCP 客户端（外部服务清单管理）与 MCP 调用记录迁「工具 → MCP 客户端」，本页只留开关/凭证/说明。
 * 分权多 token：三口各自独立 token 与「仅本机访问」开关按服务归属融入对应卡片；顶部共用 token 仅作兼容兜底。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InterconnectSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var ip by remember { mutableStateOf<String?>(null) }
    var token by remember { mutableStateOf("") }
    var httpEnabled by remember { mutableStateOf(true) }
    var httpRunning by remember { mutableStateOf(false) }
    var httpError by remember { mutableStateOf<String?>(null) }
    var webIdeEnabled by remember { mutableStateOf(true) }
    var webIdeRunning by remember { mutableStateOf(false) }
    var webIdeError by remember { mutableStateOf<String?>(null) }
    var fileServiceEnabled by remember { mutableStateOf(false) }
    var mcpManageEnabled by remember { mutableStateOf(false) }
    var showRotateConfirm by remember { mutableStateOf(false) }
    // 分口凭证与绑定（三个网口各自独立；事实源 = NetTokenStore）
    var httpToken by remember { mutableStateOf("") }
    var webideToken by remember { mutableStateOf("") }
    var mcpToken by remember { mutableStateOf("") }
    var httpBind by remember { mutableStateOf(NetTokenStore.BindAddr.LOOPBACK) }
    var webideBind by remember { mutableStateOf(NetTokenStore.BindAddr.LOOPBACK) }
    var mcpBind by remember { mutableStateOf(NetTokenStore.BindAddr.LOOPBACK) }
    // 正在确认轮换的分口（port + 展示名；null = 对话框关闭）
    var rotatingPort by remember { mutableStateOf<Pair<NetTokenStore.NetPort, String>?>(null) }

    fun refresh() {
        token = NetTokenStore.legacyToken(context)
        httpEnabled = HttpTriggerServer.isEnabled(context)
        httpRunning = HttpTriggerServer.running
        httpError = HttpTriggerServer.lastError
        webIdeEnabled = WebIdeServer.isEnabled(context)
        webIdeRunning = WebIdeServer.running
        webIdeError = WebIdeServer.lastError
        fileServiceEnabled = WebIdeServer.isFileServiceEnabled(context)
        mcpManageEnabled = WebIdeServer.isMcpManageEnabled(context)
        httpToken = NetTokenStore.tokenFor(context, NetTokenStore.NetPort.HTTP_TRIGGER)
        webideToken = NetTokenStore.tokenFor(context, NetTokenStore.NetPort.WEBIDE)
        mcpToken = NetTokenStore.tokenFor(context, NetTokenStore.NetPort.MCP)
        httpBind = NetTokenStore.bindFor(context, NetTokenStore.NetPort.HTTP_TRIGGER)
        webideBind = NetTokenStore.bindFor(context, NetTokenStore.NetPort.WEBIDE)
        mcpBind = NetTokenStore.bindFor(context, NetTokenStore.NetPort.MCP)
    }

    // 绑定地址切换：写 Store 后即时停启对应服务（MCP 与 Web IDE 同 socket，路由层逐请求读取无需重启）
    fun applyBind(port: NetTokenStore.NetPort, loopback: Boolean) {
        NetTokenStore.setBind(
            context, port,
            if (loopback) NetTokenStore.BindAddr.LOOPBACK else NetTokenStore.BindAddr.LAN
        )
        when (port) {
            NetTokenStore.NetPort.HTTP_TRIGGER -> {
                HttpTriggerServer.stop()
                if (HttpTriggerServer.isEnabled(context)) HttpTriggerServer.start(context)
            }
            NetTokenStore.NetPort.WEBIDE -> {
                WebIdeServer.stop()
                if (WebIdeServer.isEnabled(context)) WebIdeServer.start(context)
            }
            NetTokenStore.NetPort.MCP -> Unit
        }
        refresh()
    }

    LaunchedEffect(Unit) {
        refresh()
        ip = withContext(Dispatchers.IO) { HttpTriggerServer.localIpAddress() }
    }
    // 回前台刷新（服务可能被系统回收/在其他页改过开关）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val httpBase = "http://${ip ?: "…"}:${HttpTriggerServer.PORT}"
    val webIdeBase = "http://${ip ?: "…"}:${WebIdeServer.PORT}"

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "互联设置",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
            // ─── 本机信息 ───
            SettingsGroupHeader("本机")
            SettingsCard {
                InfoRow("局域网 IP", ip ?: "获取中…")
                InfoRow("设备型号", Build.MODEL ?: "unknown")
            }

            // ─── 连接凭证 ───
            SettingsGroupHeader("连接凭证")
            SettingsCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "共用凭证（兼容兜底）",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        HelpIconButton(
                            dialogTitle = "共用凭证（兼容兜底）",
                            dialogText = "三个网口各有独立 token（在下方服务卡片里查看/重新生成/限制仅本机），此共用 token 作为兼容兜底仍对所有网口有效，供旧客户端/桌面端继续连接。调用时在请求头加 Authorization: Bearer <token>（部分 MCP 客户端不能自定义头时可用 ?token= 兜底，但 URL 会进代理日志，优先用 header）。Web IDE 网页首次打开会要求输入。\n\n此处「重新生成」= 全局轮换：三口与共用 token 一起换新，旧 token 全端即刻失效，所有使用方都要重配。"
                        )
                    }
                    Text(
                        "旧客户端/桌面端兜底用，对所有网口仍有效；轮换将同时轮换三个分口 token",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
                    )
                    SelectionContainer {
                        Text(
                            token.ifEmpty { "未配置（无有效凭证将拒绝访问，请点下方生成）" },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            color = if (token.isEmpty()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        TextButton(
                            enabled = token.isNotEmpty(),
                            onClick = {
                                clipboard.setText(AnnotatedString(token))
                                android.widget.Toast.makeText(context, "token 已复制", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        ) { Text("复制") }
                        TextButton(onClick = { showRotateConfirm = true }) { Text("重新生成") }
                    }
                }
            }

            // ─── HTTP 触发服务 ───
            SettingsGroupHeader("HTTP 触发服务（端口 ${HttpTriggerServer.PORT}）")
            SettingsCard {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            when {
                                !httpEnabled -> "已关闭"
                                httpRunning -> "运行中：$httpBase"
                                else -> "启动失败：${httpError ?: "未知原因"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (httpEnabled && !httpRunning) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = httpEnabled,
                        onCheckedChange = {
                            HttpTriggerServer.setEnabled(context, it)
                            httpEnabled = it
                            httpRunning = HttpTriggerServer.running
                            httpError = HttpTriggerServer.lastError
                        }
                    )
                }
                // 本口凭证与绑定（分权多 token：独立于顶部共用兜底，可单独轮换）
                PortTokenBlock(
                    label = "本口 token（仅对本服务有效）",
                    token = httpToken,
                    onRotate = { rotatingPort = NetTokenStore.NetPort.HTTP_TRIGGER to "HTTP 触发服务" }
                )
                BindSwitchBlock(
                    bind = httpBind,
                    effectNote = "切换后自动重启服务生效",
                    onChange = { applyBind(NetTokenStore.NetPort.HTTP_TRIGGER, it) }
                )
                // 端点速查与配对说明收进折叠面板——参考信息不常驻占屏
                CollapsibleSection(title = "端点速查与配对说明") {
                    SelectionContainer {
                        Text(
                            "POST $httpBase/call/<别名>     调已暴露脚本（?wait=1 等结果）\n" +
                                "GET  $httpBase/api/capabilities  已暴露能力清单\n" +
                                "GET  $httpBase/api/runlog/<logId>  查执行结果\n" +
                                "POST $httpBase/run/<脚本id>     按 id 直接运行\n" +
                                "POST $httpBase/event/<topic>    注入内部事件\n" +
                                "GET  $httpBase/status           电量/在跑脚本\n" +
                                "GET  $httpBase/backup/latest    最近全量备份下载\n" +
                                "GET  $httpBase/health           探活（免鉴权）\n" +
                                "POST $httpBase/pair             设备配对（免鉴权，仅配对窗口开放）",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        "脚本「对外暴露」在脚本列表 → ⋮ 里开；其他手机/平板装 PyAssist 后，同 WiFi 下在「工具 → 设备管理」" +
                            "顶部的「局域网发现」里即可看到本机，点「配对」输入配对码（本机先在 + →「我显示配对码」里生成）即双向绑定，" +
                            "无需手输地址、无需手抄 token；跨网段也可手动登记（地址 ${ip ?: "…"} + token）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
                    )
                }
            }

            // ─── Web IDE ───
            SettingsGroupHeader("Web IDE 与 MCP 服务端（端口 ${WebIdeServer.PORT}）")
            SettingsCard {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                when {
                                    !webIdeEnabled -> "已关闭"
                                    webIdeRunning -> "运行中：$webIdeBase"
                                    else -> "启动失败：${webIdeError ?: "未知原因"}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (webIdeEnabled && !webIdeRunning) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            HelpIconButton(
                                dialogTitle = "Web IDE 与 MCP 服务端",
                                dialogText = "Web IDE：电脑/平板浏览器打开上述地址，写 Python、点运行、手机执行，日志实时回显。\n\n" +
                                    "MCP 端点（/mcp）：AI 客户端（Claude Code 等）接入后可直接调用本机能力——已暴露脚本即工具，另有状态/日志/面板/触发器等静态工具；支持资源挂接与提示词模板。\n\n" +
                                    "仅局域网使用，勿暴露公网。"
                            )
                        }
                    }
                    Switch(
                        checked = webIdeEnabled,
                        onCheckedChange = {
                            WebIdeServer.setEnabled(context, it)
                            webIdeEnabled = it
                            webIdeRunning = WebIdeServer.running
                            webIdeError = WebIdeServer.lastError
                        }
                    )
                }
                // MCP 端点展示（B 方案：/mcp 与 Web IDE 同服务同开关，AI 客户端填此地址 + token 调用已暴露脚本）
                if (webIdeEnabled && webIdeRunning) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "MCP 端点（AI 客户端用）：",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            SelectionContainer {
                                Text(
                                    "$webIdeBase/mcp",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString("$webIdeBase/mcp"))
                            android.widget.Toast.makeText(context, "MCP 地址已复制", android.widget.Toast.LENGTH_SHORT).show()
                        }) { Text("复制") }
                        TextButton(onClick = {
                            // 客户端配置片段（Claude Code 等 mcpServers 格式），粘进客户端配置文件即用；
                            // 凭证用 mcp 分口 token（旧共用 token 仍兜底可用，但分口凭证可独立轮换）
                            val header = if (mcpToken.isNotBlank()) ",\n      \"headers\": {\"Authorization\": \"Bearer $mcpToken\"}" else ""
                            clipboard.setText(
                                AnnotatedString(
                                    "{\n  \"mcpServers\": {\n    \"pyassist\": {\n" +
                                        "      \"type\": \"http\",\n      \"url\": \"$webIdeBase/mcp\"$header\n    }\n  }\n}"
                                )
                            )
                            android.widget.Toast.makeText(context, "客户端配置已复制", android.widget.Toast.LENGTH_SHORT).show()
                        }) { Text("复制配置") }
                    }
                }
                // MCP 管理权限开关（默认关）：放行 write_script/run_script/触发器增删，独立于服务开关
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Text(
                        "MCP 管理权限：允许 AI 写脚本、即席运行、增删触发器",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = mcpManageEnabled,
                        onCheckedChange = {
                            WebIdeServer.setMcpManageEnabled(context, it)
                            mcpManageEnabled = it
                        }
                    )
                }
                // 分口凭证与绑定：webide（/api、/ws）与 mcp（/mcp）各自独立 token + 各自「仅本机」开关
                PortTokenBlock(
                    label = "Web IDE token（/api 与 /ws）",
                    token = webideToken,
                    onRotate = { rotatingPort = NetTokenStore.NetPort.WEBIDE to "Web IDE" }
                )
                BindSwitchBlock(
                    bind = webideBind,
                    effectNote = "切换后自动重启服务生效",
                    onChange = { applyBind(NetTokenStore.NetPort.WEBIDE, it) }
                )
                PortTokenBlock(
                    label = "MCP token（/mcp，AI 客户端用）",
                    token = mcpToken,
                    onRotate = { rotatingPort = NetTokenStore.NetPort.MCP to "MCP 端点" }
                )
                BindSwitchBlock(
                    bind = mcpBind,
                    effectNote = "与 Web IDE 同 socket：「仅本机」在 /mcp 路由层拒非回环来源，即时生效",
                    onChange = { applyBind(NetTokenStore.NetPort.MCP, it) }
                )
            }

            // ─── 远程文件访问 ───
            SettingsGroupHeader("远程文件访问")
            SettingsCard {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (fileServiceEnabled) "已开启：其他设备可浏览本机文件" else "已关闭",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "同局域网已配对设备可浏览/下载本机文件（依赖 Web IDE 服务）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = fileServiceEnabled,
                    onCheckedChange = {
                        WebIdeServer.setFileServiceEnabled(context, it)
                        fileServiceEnabled = it
                    }
                )
            }

            // 文件共享根目录（其他设备浏览/下载本机文件的范围围栏；默认共享存储根）
            val prefs = remember { com.pyassist.trigger.http.HttpTriggerServer.prefs(context) }
            var fsRoot by remember {
                mutableStateOf(
                    prefs.getString(com.pyassist.trigger.http.HttpTriggerServer.KEY_FS_ROOT, "")
                        ?: ""
                )
            }
            var fsRootInput by remember(fsRoot) { mutableStateOf(fsRoot) }
            OutlinedTextField(
                value = fsRootInput,
                onValueChange = { fsRootInput = it },
                label = { Text("文件共享根目录") },
                placeholder = { Text(android.os.Environment.getExternalStorageDirectory().absolutePath) },
                supportingText = {
                    Text(
                        "留空默认共享存储根；其他设备只能访问此目录内的文件（路径围栏）。",
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                trailingIcon = {
                    TextButton(
                        onClick = {
                            val v = fsRootInput.trim()
                            prefs.edit().putString(com.pyassist.trigger.http.HttpTriggerServer.KEY_FS_ROOT, v).apply()
                            fsRoot = v
                        },
                        enabled = fsRootInput.trim() != fsRoot
                    ) { Text("保存") }
                }
            )
            }

            // ─── 其他入口 ───
            SettingsGroupHeader("其他入口")
            SettingsCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("pyassist:// 深链（超级小爱 / NFC / Tasker）", style = MaterialTheme.typography.titleSmall)
                    SelectionContainer {
                        Text(
                            "pyassist://run/<脚本id或uuid>?k=v",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                    Text(
                        "只能调起「小爱语音调用」已开启的脚本（脚本列表 → ⋮ → 小爱语音调用）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // token 全局轮换确认（三口 + 旧共用一键同换，等价旧版语义：旧 token 全端即刻失效；
    // 分口轮换在各服务卡片内）
    if (showRotateConfirm) {
        GlassDialog(
            onDismissRequest = { showRotateConfirm = false },
            title = { Text("重新生成共用凭证？") },
            text = { Text("旧 token 立即失效：所有使用旧 token 的客户端（MCP / HTTP 触发 / Web IDE / 配对设备）都会断连，需要重新配置。三个分口 token 会一并轮换。如只想轮换某一个网口的 token，请在对应服务卡片内操作。") },
            confirmButton = {
                TextButton(onClick = {
                    NetTokenStore.rotateAll(context)
                    refresh()
                    showRotateConfirm = false
                    android.widget.Toast.makeText(context, "已生成新 token", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("重新生成") }
            },
            dismissButton = { TextButton(onClick = { showRotateConfirm = false }) { Text("取消") } }
        )
    }

    // 分口 token 轮换确认：只换该口独立 token，旧共用兜底不受影响（兼容语义在文案里说清）
    rotatingPort?.let { (port, label) ->
        GlassDialog(
            onDismissRequest = { rotatingPort = null },
            title = { Text("重新生成「$label」token？") },
            text = { Text("使用该网口独立 token 的客户端需重新配置；仍持旧共用 token 的存量客户端不受影响（兜底仍有效）。要全端断连请用上方「共用凭证」的重新生成。") },
            confirmButton = {
                TextButton(onClick = {
                    NetTokenStore.rotate(context, port)
                    refresh()
                    rotatingPort = null
                    android.widget.Toast.makeText(context, "已生成新 token", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("重新生成") }
            },
            dismissButton = { TextButton(onClick = { rotatingPort = null }) { Text("取消") } }
        )
    }
}

/** 分口 token 块：默认掩码（••••+尾号），眼睛图标切明文；复制/重新生成按钮。 */
@Composable
private fun PortTokenBlock(label: String, token: String, onRotate: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    when {
                        token.isEmpty() -> "已清除（不设防）"
                        show -> token
                        else -> "•••••••• 尾号 ${token.takeLast(4)}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (token.isEmpty()) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface
                )
            }
            TextButton(onClick = { show = !show }, enabled = token.isNotEmpty()) {
                Text(if (show) "隐藏" else "显示")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                enabled = token.isNotEmpty(),
                onClick = {
                    clipboard.setText(AnnotatedString(token))
                    android.widget.Toast.makeText(context, "token 已复制", android.widget.Toast.LENGTH_SHORT).show()
                }
            ) { Text("复制") }
            TextButton(onClick = onRotate) { Text("重新生成") }
        }
    }
}

/** 绑定地址开关块：仅本机（127.0.0.1）/ 局域网（0.0.0.0）；局域网档附安全提示文案。 */
@Composable
private fun BindSwitchBlock(
    bind: NetTokenStore.BindAddr,
    effectNote: String,
    onChange: (Boolean) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "仅本机访问（127.0.0.1）",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    effectNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Switch(
                checked = bind == NetTokenStore.BindAddr.LOOPBACK,
                onCheckedChange = onChange
            )
        }
        if (bind == NetTokenStore.BindAddr.LAN) {
            Text(
                "当前监听 0.0.0.0（所有网卡）：同局域网任何设备都可尝试连接，token 是唯一防线；请勿在公网或不可信网络下使用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/** 互联设置页的信息行：左标签右值（值可选中复制）。 */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
    }
}
