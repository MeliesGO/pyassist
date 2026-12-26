package com.pyassist.ui.tools

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.data.UbuntuEnvCore
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.common.OutputConsole
import com.pyassist.ui.common.rememberOutputConsoleState
import com.pyassist.ui.settings.HelpIconButton
import com.pyassist.ui.settings.SettingsCard
import com.pyassist.ui.settings.SettingsContentScope
import com.pyassist.ui.settings.SettingsGroupHeader
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.webide.HostedMcpService
import com.pyassist.webide.McpAudit
import com.pyassist.webide.McpChannel
import com.pyassist.webide.McpClientStore
import com.pyassist.webide.UbuntuMcpPresets
import com.pyassist.webide.UbuntuMcpProxy
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MCP 统一管理页（2026-09 IA 二轮：托管与外部 MCP 服务归一）：
 * ① 托管服务（内置 Ubuntu）——nodejs+npm 卡 + 6 预设卡（自启开关/NPM·PIP 通道门禁，从 Ubuntu 工具页原样迁入）；
 * ② 外部服务——清单/启停/测试/删除/添加（McpClientStore 语义不变）；
 * ③ 调用记录——审计弹窗 + 清空；④ 输出区（预设安装/启停日志落点，Ubuntu 页同款局部 state）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpClientScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val env = remember { entryPoint.ubuntuEnvManager() }
    val mcpProxy = remember { entryPoint.ubuntuMcpProxy() }

    // 托管服务状态（Ubuntu 工具页迁入）
    var ready by remember { mutableStateOf(env.isReady()) }
    var nodejsFlavor by remember { mutableStateOf(env.nodejsFlavor()) }
    var pipReady by remember { mutableStateOf(env.pipInstalled()) }
    var mcpOverview by remember { mutableStateOf(mcpProxy.overview()) }
    var busy by remember { mutableStateOf(false) }
    var failReason by remember { mutableStateOf<String?>(null) }
    val console = rememberOutputConsoleState()

    // 外部服务与调用记录状态（原「互联设置」迁入）
    var mcpServers by remember { mutableStateOf(listOf<McpClientStore.McpRemote>()) }
    var showAddServer by remember { mutableStateOf(false) }
    var editServerTarget by remember { mutableStateOf<McpClientStore.McpRemote?>(null) }
    var deleteServerTarget by remember { mutableStateOf<McpClientStore.McpRemote?>(null) }
    var confirmClearAudit by remember { mutableStateOf(false) }
    var uninstallTarget by remember { mutableStateOf<HostedMcpService?>(null) }
    var editCustomTarget by remember { mutableStateOf<HostedMcpService?>(null) }
    var showAudit by remember { mutableStateOf(false) }
    var auditEntries by remember { mutableStateOf<List<McpAudit.Entry>>(emptyList()) }

    fun refresh() {
        ready = env.isReady()
        nodejsFlavor = env.nodejsFlavor()
        pipReady = env.pipInstalled()
        mcpOverview = mcpProxy.overview()
        mcpServers = McpClientStore.list(context)
    }

    fun runBusy(logStart: String, block: suspend () -> Unit) {
        scope.launch {
            busy = true
            failReason = null
            if (logStart.isNotEmpty()) console.append(logStart)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failReason = e.message ?: e.javaClass.simpleName
                console.append("✗ 失败：$failReason")
            } finally {
                busy = false
                refresh()
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    Scaffold(
        topBar = { LiquidTopBar(title = "MCP 客户端", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // ─── 托管服务（内置 Ubuntu；从 Ubuntu 工具页迁入，逻辑原样） ───
                SettingsGroupHeader("托管服务（内置 Ubuntu）")
                // Ubuntu 环境未就绪引导（预设全部依赖它）
                if (!ready) {
                    SettingsCard {
                        Text(
                            "Ubuntu 环境未安装——托管服务不可用，请先到「设置 → 运行环境」一键安装",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
                SettingsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("nodejs + npm", style = MaterialTheme.typography.titleMedium)
                            Text(
                                when (nodejsFlavor) {
                                    UbuntuEnvCore.NodejsFlavor.OFFICIAL -> "已安装（Node 22 官方包）"
                                    UbuntuEnvCore.NodejsFlavor.APT -> "已安装（apt 旧版 18，建议重装）"
                                    UbuntuEnvCore.NodejsFlavor.NONE -> "未安装——托管 MCP 服务的运行时，先装它"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        TextButton(
                            onClick = {
                                runBusy("安装 Node 22（官方包）…") {
                                    env.runCommand(UbuntuEnvCore.NODE_INSTALL_COMMAND, 900_000) { console.append(it) }
                                }
                            },
                            enabled = !busy && ready && nodejsFlavor != UbuntuEnvCore.NodejsFlavor.OFFICIAL
                        ) { Text(if (nodejsFlavor == UbuntuEnvCore.NodejsFlavor.APT) "重装" else "安装") }
                    }
                }
                // 预设服务卡（npm+pip 双通道）：状态 + 安装/启动/停止 + 自启开关 + 通道门禁提示
                mcpOverview.forEach { (svc, state, autostart) ->
                    SettingsCard {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(svc.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        svc.installPkg,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace, fontSize = 11.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                                Text(
                                    when (state) {
                                        UbuntuMcpProxy.ServiceState.RUNNING -> "运行中 :${svc.port}"
                                        UbuntuMcpProxy.ServiceState.DEAD -> "已停止（进程退出）"
                                        UbuntuMcpProxy.ServiceState.INSTALLED -> "已安装"
                                        UbuntuMcpProxy.ServiceState.NOT_INSTALLED -> "未安装"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (state == UbuntuMcpProxy.ServiceState.RUNNING)
                                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                svc.hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                            // 通道门禁：npm 系要 Node 22 官方包，pip 系要 python3-pip（在「工具 → Ubuntu」常用环境装）
                            val channelReady = when (svc.channel) {
                                McpChannel.NPM -> nodejsFlavor == UbuntuEnvCore.NodejsFlavor.OFFICIAL
                                McpChannel.PIP -> pipReady
                            }
                            if (!channelReady) {
                                Text(
                                    if (svc.channel == McpChannel.NPM) "需先在上方安装 Node 22（官方包）"
                                    else "需先在「工具 → Ubuntu」常用环境装 python3-pip",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            Row {
                                val installed = state != UbuntuMcpProxy.ServiceState.NOT_INSTALLED
                                val running = state == UbuntuMcpProxy.ServiceState.RUNNING
                                // 自定义项（agent mcp_install 链路安装）可改启动命令/端口/备注；预设是静态表只能卸载重装
                                val isCustom = UbuntuMcpPresets.PRESETS.none { it.name == svc.name }
                                TextButton(
                                    onClick = {
                                        runBusy("安装 ${svc.name} …") {
                                            val ok = mcpProxy.installService(svc.name) { console.append(it) }
                                            console.append(if (ok) "✓ ${svc.name} 安装完成" else "✗ ${svc.name} 安装失败（退出码非 0）")
                                        }
                                    },
                                    enabled = !busy && ready && channelReady && !installed
                                ) { Text("安装") }
                                TextButton(
                                    onClick = {
                                        runBusy("启动 ${svc.name} …") {
                                            val err = mcpProxy.startService(svc.name)
                                            console.append(
                                                err?.let { "✗ $it" }
                                                    ?: "✓ ${svc.name} 已启动：http://127.0.0.1:${svc.port}/mcp（已登记 MCP 客户端）"
                                            )
                                        }
                                    },
                                    enabled = !busy && ready && installed && !running
                                ) { Text("启动") }
                                TextButton(
                                    onClick = {
                                        runBusy("停止 ${svc.name} …") {
                                            mcpProxy.stopService(svc.name)
                                            console.append("✓ ${svc.name} 已停止并注销")
                                        }
                                    },
                                    enabled = !busy && (running || state == UbuntuMcpProxy.ServiceState.DEAD)
                                ) { Text("停止") }
                                if (isCustom) {
                                    TextButton(
                                        onClick = { editCustomTarget = svc },
                                        enabled = !busy
                                    ) { Text("修改") }
                                }
                                TextButton(
                                    onClick = { uninstallTarget = svc },
                                    // 自定义项装包失败也保留在表里（未安装态）——后端 uninstallService 本就支持
                                    // 这种「删自定义定义」场景，按钮不得把路堵死（2026-09 普查 #7）
                                    enabled = !busy && (installed || isCustom)
                                ) { Text("卸载", color = MaterialTheme.colorScheme.error) }
                            }
                            // 自启开关（默认开；显式停止会摘掉防复活）
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "自启（App 冷启动自动拉起；已安装服务请求到达也会按需拉起）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = autostart,
                                    onCheckedChange = {
                                        mcpProxy.setAutostart(svc.name, it)
                                        refresh()
                                    },
                                    enabled = state != UbuntuMcpProxy.ServiceState.NOT_INSTALLED
                                )
                            }
                        }
                    }
                }

                // ─── 外部 MCP 服务（本机调外部 MCP 服务——与「互联设置」的"被 AI 调"方向相反） ───
                SettingsGroupHeader("外部 MCP 服务")
                SettingsCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (mcpServers.isEmpty()) "未登记外部服务" else "已登记 ${mcpServers.size} 个服务",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            HelpIconButton(
                                dialogTitle = "MCP 客户端",
                                dialogText = "登记外部 MCP 服务后：\n· 脚本里 from pyext import mcpc，mcpc.call(\"名字\", 工具, 参数) 即可调用；\n· Agent 模式自动把启用服务的工具并入工具表（mcp__ 前缀）；\n· 仅支持 Streamable HTTP 传输的服务端。\n\n上方托管服务（内置 Ubuntu）启动后也会出现在这里（ubuntu- 前缀）。"
                            )
                        }
                        mcpServers.forEach { s ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(s.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        s.url,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        val msg = McpClientStore.test(s)
                                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                                    }
                                }) { Text("测试") }
                                TextButton(onClick = { editServerTarget = s }) { Text("修改") }
                                TextButton(onClick = { deleteServerTarget = s }) { Text("删除") }
                                Switch(
                                    checked = s.enabled,
                                    onCheckedChange = {
                                        McpClientStore.setEnabled(context, s.name, it)
                                        refresh()
                                    }
                                )
                            }
                        }
                        TextButton(onClick = { showAddServer = true }) { Text("+ 添加 MCP 服务") }
                    }
                }

                // ─── 调用记录 ───
                SettingsGroupHeader("调用记录")
                SettingsCard {
                    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        TextButton(onClick = { showAudit = true }) { Text("MCP 调用记录") }
                    }
                }

                // ─── 输出（托管服务安装/启停日志） ───
                SettingsGroupHeader("输出")
                OutputConsole(console.text)
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // 添加/修改外部 MCP 服务（同一表单；修改按原名定位整条替换）
    if (showAddServer) {
        ServerFormDialog(initial = null, onDismiss = { showAddServer = false }) {
            showAddServer = false
            refresh()
        }
    }
    editServerTarget?.let { target ->
        ServerFormDialog(initial = target, onDismiss = { editServerTarget = null }) {
            editServerTarget = null
            refresh()
        }
    }

    // 外部服务删除确认（与托管卸载确认同标准，防误触直接 remove）
    deleteServerTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { deleteServerTarget = null },
            title = { Text("删除外部 MCP 服务") },
            text = {
                Text("删除「${target.name}」？登记信息（URL/token）一并移除，按名引用它的脚本与 agent 调用会断。")
            },
            confirmButton = {
                TextButton(onClick = {
                    McpClientStore.remove(context, target.name)
                    deleteServerTarget = null
                    refresh()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteServerTarget = null }) { Text("取消") } }
        )
    }

    // 托管服务卸载确认（预设/自定义同一出口；勾选可同时卸包体）
    uninstallTarget?.let { svc ->
        var purge by remember(svc.name) { mutableStateOf(false) }
        GlassDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载托管服务") },
            text = {
                Column {
                    val isCustom = UbuntuMcpPresets.PRESETS.none { it.name == svc.name }
                    Text(
                        "卸载「${svc.name}」？进程停止、端点关闭、注册表登记与安装标记一并移除" +
                            if (isCustom) "，自定义定义也会删除。" else "（预设定义保留，可随时重装）。"
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        Checkbox(checked = purge, onCheckedChange = { purge = it })
                        Text("同时卸载安装包（${svc.installPkg}）", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    uninstallTarget = null
                    runBusy("卸载 ${svc.name} …") {
                        val err = mcpProxy.uninstallService(svc.name, purge) { console.append(it) }
                        console.append(err?.let { "✗ $it" } ?: "✓ ${svc.name} 已卸载")
                    }
                }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { uninstallTarget = null }) { Text("取消") } }
        )
    }

    // 自定义托管服务修改（启动命令/端口/备注；名称是唯一键不可改，要换名先卸载重装）
    editCustomTarget?.let { svc ->
        var cmd by remember(svc.name) { mutableStateOf(svc.startCmd) }
        var portText by remember(svc.name) { mutableStateOf(svc.port.toString()) }
        var hint by remember(svc.name) { mutableStateOf(svc.hint) }
        var editError by remember(svc.name) { mutableStateOf<String?>(null) }
        GlassDialog(
            onDismissRequest = { editCustomTarget = null },
            title = { Text("修改托管服务 · ${svc.name}") },
            text = {
                Column {
                    OutlinedTextField(
                        value = cmd, onValueChange = { cmd = it; editError = null },
                        label = { Text("启动命令（proot 内）") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = portText, onValueChange = { portText = it; editError = null },
                        label = { Text("代理端口") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    OutlinedTextField(
                        value = hint, onValueChange = { hint = it },
                        label = { Text("备注") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Text(
                        "运行中的服务保存后会现场重启；安装/自启标记保持不变",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    editError?.let {
                        Text(
                            it, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,   // updateCustom 对运行中服务要停→换→起（预握手最长 180s），途中禁重入
                    onClick = {
                    val p = portText.trim().toIntOrNull()
                    if (p == null) {
                        editError = "端口须为数字"
                    } else {
                        runBusy("保存 ${svc.name} …") {
                            val err = mcpProxy.updateCustom(svc.name, cmd, p, hint)
                            if (err == null) {
                                console.append("✓ ${svc.name} 已保存")
                                editCustomTarget = null
                            } else {
                                editError = err
                                console.append("✗ 保存失败：$err")
                            }
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editCustomTarget = null }) { Text("取消") } }
        )
    }

    // MCP 调用审计查看（McpAudit：tools/call 逐条记录，环形保留最近 300 条）
    if (showAudit) {
        LaunchedEffect(showAudit) {
            auditEntries = withContext(Dispatchers.IO) { McpAudit.read(context, 100) }
        }
        GlassDialog(
            onDismissRequest = { showAudit = false },
            title = { Text("MCP 调用记录（最近 ${auditEntries.size} 条）") },
            text = {
                if (auditEntries.isEmpty()) {
                    Text("暂无记录")
                } else {
                    val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        auditEntries.forEach { e ->
                            Text(
                                "${fmt.format(java.util.Date(e.ts))}  ${e.tool}  ${if (e.ok) "✓" else "✗"}  ${e.durationMs}ms" +
                                    if (e.args.isNotBlank() && e.args != "{}") "\n  ${e.args}" else "",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAudit = false }) { Text("关闭") } },
            dismissButton = {
                TextButton(onClick = { confirmClearAudit = true }) { Text("清空") }
            }
        )
    }

    // 调用记录清空确认（清空不可逆，与删除确认同标准）
    if (confirmClearAudit) {
        GlassDialog(
            onDismissRequest = { confirmClearAudit = false },
            title = { Text("清空调用记录？") },
            text = { Text("清空后不可恢复（仅诊断日志，不影响已登记的服务）。") },
            confirmButton = {
                TextButton(onClick = {
                    McpAudit.clear(context)
                    auditEntries = emptyList()
                    confirmClearAudit = false
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClearAudit = false }) { Text("取消") } }
        )
    }
}


/**
 * 添加/修改外部 MCP 服务表单（同一组件：[initial]=null 为添加，非空为修改并按原名定位整条替换）。
 * 修改模式保留 enabled 开关状态；名称可改（改名撞名由 Store 层拦）。
 */
@Composable
private fun ServerFormDialog(
    initial: McpClientStore.McpRemote?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val isEdit = initial != null
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var url by remember { mutableStateOf(initial?.url ?: "") }
    var token by remember { mutableStateOf(initial?.token ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) "修改 MCP 服务" else "添加 MCP 服务") },
        text = {
            Column {
                OutlinedTextField(
                    value = name, onValueChange = { name = it; error = null },
                    label = { Text("名称（脚本/agent 按名引用）") }, singleLine = true
                )
                OutlinedTextField(
                    value = url, onValueChange = { url = it; error = null },
                    label = { Text("URL（http(s)://…/mcp）") }, singleLine = true,
                    modifier = Modifier.padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = token, onValueChange = { token = it },
                    label = { Text("token（可选，Bearer 鉴权）") }, singleLine = true,
                    modifier = Modifier.padding(top = 8.dp)
                )
                if (isEdit) {
                    Text(
                        "改名后按旧名引用的脚本/agent 调用会断；托管服务（ubuntu- 前缀）的 URL 下次启动会被自动修正",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                error?.let {
                    Text(
                        it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val entry = McpClientStore.McpRemote(
                    name.trim(), url.trim(), token.trim(), initial?.enabled ?: true
                )
                val err = if (isEdit) McpClientStore.update(context, initial!!.name, entry)
                else McpClientStore.add(context, entry)
                if (err == null) onSaved() else error = err
            }) { Text(if (isEdit) "保存" else "添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
