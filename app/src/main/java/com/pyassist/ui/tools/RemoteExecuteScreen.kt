package com.pyassist.ui.tools

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.api.WsRemoteClient
import com.pyassist.data.InboxStore
import com.pyassist.data.db.DeviceEntity
import com.pyassist.ui.common.ParamForm
import com.pyassist.ui.common.buildParamsJson
import com.pyassist.ui.common.initialParamValues
import com.pyassist.ui.common.validateAll
import com.pyassist.ui.devices.CallOutcome
import com.pyassist.ui.devices.CapabilitiesState
import com.pyassist.ui.devices.CapabilityItem
import com.pyassist.ui.devices.DeviceViewModel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * 远程执行脚本：选设备 → 查看暴露能力 → 调用脚本（HTTP/WS，支持 @param 表单）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteExecuteScreen(
    onBack: () -> Unit = {},
    viewModel: DeviceViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by viewModel.devices.collectAsState()
    val capState by viewModel.capabilities.collectAsState()

    var selectedDevice by remember { mutableStateOf<DeviceEntity?>(null) }
    var callTarget by remember { mutableStateOf<CapabilityItem?>(null) }

    // 拦截系统返回手势：有选中设备时先清除，否则正常返回
    BackHandler(enabled = selectedDevice != null) {
        viewModel.clearCapabilities()
        selectedDevice = null
    }

    // 选中设备后加载能力
    LaunchedEffect(selectedDevice) {
        selectedDevice?.let { viewModel.loadCapabilities(it) }
    }

    val title = selectedDevice?.let { "执行: ${it.name}" } ?: "远程执行"

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = title,
                onBack = {
                    if (selectedDevice != null) {
                        viewModel.clearCapabilities()
                        selectedDevice = null
                    } else onBack()
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp)
        ) {
            // 设备选择
            if (selectedDevice == null) {
                Text("选择设备", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(vertical = 8.dp))
                val httpDevices = devices.filter { it.channel == "HTTP" }
                if (httpDevices.isEmpty()) {
                    Text("没有已绑定的 HTTP 设备，请先在设备管理中添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn {
                        items(httpDevices) { dev ->
                            ContentCard(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                    .clickable { selectedDevice = dev },
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            ) {
                                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(dev.name, style = MaterialTheme.typography.titleSmall)
                                        Text(dev.address, style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text("→", style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
                return@Column
            }

            // 能力列表
            when (val s = capState) {
                null, CapabilitiesState.Loading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                is CapabilitiesState.Error -> {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Text("加载失败：${s.msg}", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { viewModel.loadCapabilities(selectedDevice!!) }) { Text("重试") }
                    }
                }
                is CapabilitiesState.Loaded -> {
                    if (s.items.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("该设备未暴露任何脚本",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("在对方脚本列表 → ⋮ → 对外暴露 中开启",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    } else {
                        Text("暴露的能力（${s.items.size}）", style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(vertical = 8.dp))
                        LazyColumn {
                            items(s.items) { cap ->
                                CapabilityRow(cap) { callTarget = cap }
                            }
                        }
                    }
                }
            }
        }
    }

    // 调用对话框
    callTarget?.let { cap ->
        CapabilityCallDialog(
            device = selectedDevice!!,
            cap = cap,
            onDismiss = { callTarget = null },
            onCall = { params, wait, onDone ->
                viewModel.callCapability(selectedDevice!!, cap.exposeName, params, wait, onDone)
            }
        )
    }
}

// ---------- 能力列表行 ----------

@Composable
private fun CapabilityRow(cap: CapabilityItem, onCall: () -> Unit) {
    ContentCard(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(cap.exposeName, style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace)
                if (cap.name.isNotBlank() || cap.description.isNotBlank()) {
                    Text(
                        listOfNotNull(cap.name.takeIf { it != cap.exposeName }, cap.description)
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (cap.params.isNotEmpty()) {
                    Text("${cap.params.size} 个参数",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp))
                }
            }
            Button(onClick = onCall) { Text("调用") }
        }
    }
}

// ---------- 调用对话框（HTTP/WS 共享 @param 表单） ----------

@Composable
private fun CapabilityCallDialog(
    device: DeviceEntity,
    cap: CapabilityItem,
    onDismiss: () -> Unit,
    onCall: (params: String, wait: Boolean, onDone: (CallOutcome) -> Unit) -> Unit
) {
    val hasSchema = cap.params.isNotEmpty()
    var rawMode by remember { mutableStateOf(!hasSchema) }
    var params by remember { mutableStateOf("") }
    var formValues by remember { mutableStateOf(initialParamValues(cap.params)) }
    var wait by remember { mutableStateOf(true) }
    var calling by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CallOutcome?>(null) }
    val formValid = validateAll(cap.params, formValues)

    var useWs by remember { mutableStateOf(false) }
    val wsClient = remember { WsRemoteClient.getInstance() }
    var wsOutput by remember { mutableStateOf("") }
    var wsRunning by remember { mutableStateOf(false) }
    var wsLogId by remember { mutableStateOf(0L) }
    var wsSendText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    GlassDialog(
        onDismissRequest = { if (!calling) onDismiss() },
        title = { Text("调用 ${cap.exposeName}") },
        text = {
            Column {
                Text("${device.name}（${device.address}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)

                // 调用方式 + 参数模式
                Row(modifier = Modifier.padding(top = 8.dp)) {
                    FilterChip(selected = !useWs, onClick = { useWs = false },
                        label = { Text("HTTP") }, enabled = !calling)
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = useWs, onClick = { useWs = true },
                        label = { Text("WS 实时") }, enabled = !calling)
                    if (hasSchema) {
                        Spacer(Modifier.width(8.dp))
                        FilterChip(selected = !rawMode, onClick = { rawMode = false },
                            label = { Text("表单") }, enabled = !calling)
                        Spacer(Modifier.width(8.dp))
                        FilterChip(selected = rawMode, onClick = { rawMode = true },
                            label = { Text("JSON") }, enabled = !calling)
                    }
                }

                // 参数输入
                if (!rawMode && hasSchema) {
                    Box(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        ParamForm(params = cap.params, values = formValues,
                            onChange = { formValues = it }, enabled = !calling)
                    }
                } else {
                    OutlinedTextField(value = params, onValueChange = { params = it },
                        label = { Text("参数 JSON") }, minLines = 2, enabled = !calling,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }

                if (!useWs) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp)) {
                        Text("等待执行结果", modifier = Modifier.weight(1f))
                        Switch(checked = wait, onCheckedChange = { wait = it }, enabled = !calling)
                    }
                }

                // 执行状态
                if (calling) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp))
                        Text(if (useWs && wsRunning) "  执行中…（WS）" else "  调用中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (useWs && wsRunning) {
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = {
                                scope.launch { if (wsLogId > 0) wsClient.cancel(wsLogId) }
                                wsRunning = false; calling = false
                            }) { Text("取消", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }

                // WS 实时输出
                if (useWs && wsOutput.isNotBlank()) {
                    Text("实时输出:", style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 8.dp))
                    Box(modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp)
                        // 语义深色代码区（跟随主题）
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(8.dp)).padding(8.dp)) {
                        val scrollState = rememberScrollState()
                        LaunchedEffect(wsOutput.length) { scrollState.animateScrollTo(scrollState.maxValue) }
                        Text(wsOutput, style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.verticalScroll(scrollState))
                    }
                }

                // WS 发送输入
                if (useWs && wsRunning && wsLogId > 0) {
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(value = wsSendText, onValueChange = { wsSendText = it },
                            label = { Text("发送到脚本") }, modifier = Modifier.weight(1f), singleLine = true)
                        Button(onClick = {
                            scope.launch {
                                if (wsSendText.isNotBlank()) {
                                    wsClient.sendInput(wsLogId, wsSendText)
                                    wsOutput += "\n>>> $wsSendText"
                                    wsSendText = ""
                                }
                            }
                        }, enabled = wsSendText.isNotBlank()) { Text("发送") }
                    }
                }

                // HTTP 结果
                if (!useWs) {
                    result?.let { r ->
                        SelectionContainer {
                            Text(r.text, style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                                    .verticalScroll(rememberScrollState()).padding(top = 8.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !calling && (rawMode || formValid),
                onClick = {
                    val payload = if (rawMode) params else buildParamsJson(cap.params, formValues)
                    if (useWs) {
                        calling = true; wsRunning = true; wsOutput = ""; wsLogId = 0
                        scope.launch {
                            try {
                                val host = device.address.substringBefore(':')
                                val wsPort = withContext(Dispatchers.IO) {
                                    try {
                                        val url = URL("http://${device.address}/status")
                                        val c = url.openConnection() as HttpURLConnection
                                        c.requestMethod = "GET"; c.connectTimeout = 3000; c.readTimeout = 3000
                                        if (device.token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer ${device.token}")
                                        if (c.responseCode == 200) org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optInt("wsPort", 8767)
                                        else 8767
                                    } catch (_: Throwable) { 8767 }
                                }
                                if (!wsClient.isConnected) {
                                    wsClient.connect(host, wsPort, device.token)
                                    var w = 0; while (!wsClient.isConnected && w < 5000) { delay(100); w += 100 }
                                }
                                if (!wsClient.isConnected) {
                                    wsOutput = "错误: WebSocket 连接失败\n"; wsRunning = false; calling = false
                                    return@launch
                                }
                                val p = try { org.json.JSONObject(payload) } catch (_: Exception) { org.json.JSONObject() }
                                wsClient.run(cap.exposeName, p)
                            } catch (e: Exception) {
                                wsOutput += "\n错误: ${e.message}"; wsRunning = false; calling = false
                            }
                        }
                    } else {
                        calling = true
                        onCall(payload, wait) { r -> result = r; calling = false }
                    }
                }
            ) {
                Text(if (useWs) {
                    if (wsRunning) "执行中…" else if (wsOutput.isNotBlank()) "再次调用" else "WS 调用"
                } else {
                    if (result == null) "调用" else "再次调用"
                })
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !calling) { Text("关闭") }
        }
    )

    // WS 事件收集：执行期间持续监听，停止后自动取消
    LaunchedEffect(wsRunning) {
        if (wsRunning) {
            launch { wsClient.outputEvents.collect { e -> wsOutput += e.text } }
            launch {
                wsClient.statusEvents.collect { e ->
                    if (e.status == "RUNNING") wsLogId = e.logId
                    wsOutput += "[${e.status}] "
                }
            }
            launch {
                wsClient.doneEvents.collect { e ->
                    wsRunning = false
                    calling = false
                    wsOutput += "\n[完成] ${e.status}"
                    if (e.resultText.isNotBlank()) wsOutput += "\n${e.resultText}"
                    if (e.artifacts.isNotBlank() && e.artifacts != "[]") wsOutput += "\n[产物] 已返回"
                }
            }
            launch {
                wsClient.inputRequestEvents.collect { e ->
                    wsLogId = e.logId
                    wsOutput += "\n[请求输入] ${e.prompt}"
                }
            }
            launch {
                wsClient.dataEvents.collect { e ->
                    wsOutput += "\n[数据] ${e.key} = ${e.value}"
                }
            }
        }
    }
}

@Composable
private fun SelectionContainer(content: @Composable () -> Unit) {
    androidx.compose.foundation.text.selection.SelectionContainer(content = content)
}
