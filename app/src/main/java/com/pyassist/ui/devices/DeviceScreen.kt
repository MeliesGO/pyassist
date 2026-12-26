package com.pyassist.ui.devices

import android.widget.Toast
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Refresh
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassChip
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.GlassTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import com.pyassist.ui.theme.LiquidGlassFab
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.DeviceEntity
import com.pyassist.trigger.http.DiscoveredPeer
import com.pyassist.trigger.http.HttpTriggerServer
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import com.pyassist.ui.theme.StatusChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 设备管理页：设备注册表的列表/新增/编辑/删除/测试连通 + HTTP 设备能力查看与调用（Step 35）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceScreen(
    onBack: () -> Unit,
    onOpenInbox: () -> Unit,
    viewModel: DeviceViewModel = hiltViewModel()
) {
    val devices by viewModel.devices.collectAsState()
    val statuses by viewModel.statuses.collectAsState()
    val discovered by viewModel.discovered.collectAsState()
    val discovering by viewModel.discovering.collectAsState()
    val context = LocalContext.current
    var editTarget by remember { mutableStateOf<DeviceEntity?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showAddChooser by remember { mutableStateOf(false) }
    var showPairInput by remember { mutableStateOf(false) }
    var pairPrefill by remember { mutableStateOf("") }
    var showPairDisplay by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<DeviceEntity?>(null) }
    var testingIds by remember { mutableStateOf<Set<Long>>(emptySet()) }

    // 状态看板：页面打开且列表就绪后自动拉一轮（autoFetched 防 touchSeen 回流导致死循环）
    var autoFetched by remember { mutableStateOf(false) }
    LaunchedEffect(devices.isNotEmpty()) {
        if (!autoFetched && devices.isNotEmpty()) {
            autoFetched = true
            viewModel.refreshAllQuietly(devices)
        }
    }

    // Step 43：周期轮询在线状态（15s）。rememberUpdatedState 读最新列表，
    // 避免 keyed 重启——refreshAllQuietly 会 touchSeen 回流 devices，keyed 写法会自我触发死循环
    val currentDevices by rememberUpdatedState(devices)
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            viewModel.refreshAllQuietly(currentDevices)
        }
    }

    // Step 43：mDNS 自动发现。API 33+ 需运行时授予「附近设备」权限；页面可见期间持续发现，离开即停
    val needsNearbyPerm = Build.VERSION.SDK_INT >= 33
    var nearbyPermGranted by remember {
        mutableStateOf(
            !needsNearbyPerm || ContextCompat.checkSelfPermission(
                context, Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val nearbyPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        nearbyPermGranted = granted
        if (granted) viewModel.startDiscovery()
    }
    DisposableEffect(nearbyPermGranted) {
        if (nearbyPermGranted) viewModel.startDiscovery()
        onDispose { viewModel.stopDiscovery() }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "设备管理",
                onBack = onBack,
                actions = {
                    // 跨端产物收件箱（Step 42）：能力调用拿到的文件都持久化在这里
                    GlassIconButton(onClick = onOpenInbox) {
                        Icon(Icons.Default.Email, contentDescription = "收件箱",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        },
        floatingActionButton = {
            LiquidGlassFab(
                text = "新增设备",
                onClick = { showAddChooser = true },
                icon = Icons.Default.Add,
                backdrop = com.pyassist.ui.theme.LocalLiquidGlassBackdrop.current
                    ?: com.kyant.backdrop.backdrops.emptyBackdrop()
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Step 43：局域网自动发现区——同 WiFi 下的 PyAssist 设备免输 IP，一键发起配对
            DiscoverySection(
                peers = discovered,
                discovering = discovering,
                permissionGranted = nearbyPermGranted,
                isAdded = { peer -> devices.any { it.channel == "HTTP" && httpAddressWithPort(it.address) == "${peer.host}:${peer.port}" } },
                onRequestPermission = { nearbyPermLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES) },
                onRescan = { viewModel.rescanDiscovery() },
                onPair = { peer ->
                    pairPrefill = "${peer.host}:${peer.port}"
                    showPairInput = true
                }
            )
            if (devices.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "暂无已绑定设备：在上方选择发现的设备配对，或点右下角手动添加",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(devices, key = { it.id }) { device ->
                    DeviceCard(
                        device = device,
                        status = statuses[device.id],
                        testing = device.id in testingIds,
                        onClick = { editTarget = device },
                        onPing = {
                            testingIds = testingIds + device.id
                            viewModel.refresh(device) { ok ->
                                testingIds = testingIds - device.id
                                Toast.makeText(
                                    context,
                                    if (ok) "「${device.name}」连通正常" else "「${device.name}」连接失败",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        onDelete = { deleteTarget = device }
                    )
                }
                }
            }
        }
    }

    // 添加方式选择（Step 38 设备双向绑定）：配对添加（输入方）/ 我显示配对码（展示方）/ 手动添加（兜底）
    if (showAddChooser) {
        GlassDialog(
            onDismissRequest = { showAddChooser = false },
            title = { Text("添加设备") },
            text = {
                Column {
                    AddOptionRow("配对添加", "输入对方地址和 6 位配对码，双向自动登记（推荐）") {
                        showAddChooser = false; showPairInput = true
                    }
                    AddOptionRow("我显示配对码", "本机生成配对码，由对方设备输入完成绑定") {
                        showAddChooser = false; showPairDisplay = true
                    }
                    AddOptionRow("手动添加", "手输地址与 Token（兜底方式）") {
                        showAddChooser = false; showAddDialog = true
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAddChooser = false }) { Text("取消") } }
        )
    }
    if (showPairInput) {
        PairInputDialog(
            initialAddress = pairPrefill,
            onDismiss = { showPairInput = false; pairPrefill = "" },
            onPair = { addr, pin, cb -> viewModel.pairWith(addr, pin, cb) }
        )
    }
    if (showPairDisplay) {
        PairDisplayDialog(onDismiss = { showPairDisplay = false })
    }

    if (showAddDialog) {
        DeviceEditDialog(
            device = null,
            onDismiss = { showAddDialog = false },
            onSave = { viewModel.save(it); showAddDialog = false }
        )
    }
    editTarget?.let { device ->
        DeviceEditDialog(
            device = device,
            onDismiss = { editTarget = null },
            onSave = { viewModel.save(it); editTarget = null }
        )
    }
    deleteTarget?.let { device ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除设备") },
            text = { Text("确定删除「${device.name}」？") },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(device.id); deleteTarget = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 设备卡片：Mi Home 风格，显示设备状态 + 健康指标（存储/内存/电量）。 */
@Composable
private fun DeviceCard(
    device: DeviceEntity,
    status: DeviceStatus?,
    testing: Boolean,
    onClick: () -> Unit,
    onPing: () -> Unit,
    onDelete: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(modifier = Modifier.padding(16.dp)) {
            // 第一行：设备名 + 在线状态 + 通道 + 操作按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 在线指示
                Box(modifier = Modifier.size(8.dp).background(
                    if (status != null) StatusColors.success
                    else MaterialTheme.colorScheme.outlineVariant, CircleShape))
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(device.name, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.width(8.dp))
                        ChannelBadge(device.channel)
                    }
                    Text(device.address, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace)
                }
                // 操作按钮
                if (testing) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                } else {
                    IconButton(onClick = onPing, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Refresh, "刷新", modifier = Modifier.size(18.dp))
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Delete, "删除", tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp))
                }
            }

            // 健康指标区域（在线时显示）
            if (status != null) {
                Spacer(Modifier.height(12.dp))

                // 电量条
                if (status.battery >= 0) {
                    val batColor = when {
                        status.battery > 60 -> StatusColors.success
                        status.battery > 20 -> StatusColors.warning
                        else -> StatusColors.danger
                    }
                    HealthRow(
                        label = if (status.batteryPlugged) "电量（充电中）" else "电量",
                        value = "${status.battery}%",
                        percent = status.battery,
                        color = batColor
                    )
                }

                // 存储
                if (status.diskTotal > 0) {
                    val diskColor = when {
                        status.diskPercent < 70 -> StatusColors.success
                        status.diskPercent < 90 -> StatusColors.warning
                        else -> StatusColors.danger
                    }
                    HealthRow(
                        label = "存储",
                        value = "${formatBytes(status.diskUsed)} / ${formatBytes(status.diskTotal)}",
                        percent = status.diskPercent.toInt(),
                        color = diskColor
                    )
                }

                // 内存
                if (status.memTotal > 0) {
                    val memColor = when {
                        status.memPercent < 70 -> StatusColors.success
                        status.memPercent < 90 -> StatusColors.warning
                        else -> StatusColors.danger
                    }
                    HealthRow(
                        label = "内存",
                        value = "${formatBytes(status.memUsed)} / ${formatBytes(status.memTotal)}",
                        percent = status.memPercent.toInt(),
                        color = memColor
                    )
                }

                // 状态行
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    if (status.running != null) {
                        Text("▶ ${status.running}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f))
                    } else {
                        Text("空闲", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f))
                    }
                    if (status.device.isNotEmpty()) {
                        Text(status.device, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (device.lastSeenAt > 0) {
                        Spacer(Modifier.width(8.dp))
                        Text(formatSeen(device.lastSeenAt),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else if (device.lastSeenAt > 0) {
                Spacer(Modifier.height(4.dp))
                Text("最近连通：${formatSeen(device.lastSeenAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** 健康指标行：标签 + 进度条 + 数值。 */
@Composable
private fun HealthRow(label: String, value: String, percent: Int, color: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(50.dp))
        // 进度条
        Box(modifier = Modifier.weight(1f).height(6.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(3.dp))) {
            Box(modifier = Modifier
                .fillMaxWidth(fraction = (percent.coerceIn(0, 100) / 100f))
                .height(6.dp)
                .background(color, RoundedCornerShape(3.dp)))
        }
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(100.dp))
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024 * 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
    else -> String.format("%.1f GB", bytes / 1024.0 / 1024 / 1024)
}

/**
 * 局域网发现区（Step 43）：页面可见期间持续 mDNS 扫描同 WiFi 下的 PyAssist 设备。
 * 未授权时给权限引导；扫描中显示小菊花；发现的设备未绑定时可一键带入地址发起配对（仅需输配对码）。
 */
@Composable
private fun DiscoverySection(
    peers: List<DiscoveredPeer>,
    discovering: Boolean,
    permissionGranted: Boolean,
    isAdded: (DiscoveredPeer) -> Boolean,
    onRequestPermission: () -> Unit,
    onRescan: () -> Unit,
    onPair: (DiscoveredPeer) -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "局域网发现",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                if (discovering && permissionGranted) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }
                GlassIconButton(onClick = onRescan, enabled = permissionGranted) {
                    Icon(Icons.Default.Refresh, contentDescription = "重新扫描",
                        modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            when {
                !permissionGranted -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "发现同 WiFi 下的设备需要「附近设备」权限",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onRequestPermission) { Text("授权") }
                }
                peers.isEmpty() -> Text(
                    if (discovering) "扫描中…确保对端在同一 WiFi 且 HTTP 服务已开启"
                    else "未发现设备（对端需在同一 WiFi 且 HTTP 服务已开启）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                else -> peers.forEach { peer ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(peer.name, style = MaterialTheme.typography.titleSmall)
                                if (peer.role.isNotBlank()) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(peer.role, fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                                                RoundedCornerShape(4.dp))
                                            .padding(horizontal = 4.dp, vertical = 1.dp))
                                }
                            }
                            val addrInfo = if (peer.wsPort > 0) "${peer.host}:${peer.port}  ws:${peer.wsPort}"
                                           else "${peer.host}:${peer.port}"
                            Text(addrInfo, style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (isAdded(peer)) {
                            Text(
                                "已添加",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            TextButton(onClick = { onPair(peer) }) { Text("配对") }
                        }
                    }
                }
            }
        }
    }
}

/** HTTP 地址归一化：缺省端口补 8765（与 DeviceRepository/DeviceViewModel 同规则）。 */
private fun httpAddressWithPort(address: String): String {
    val a = address.trim()
    val suffix = a.substringAfterLast(':', "")
    return if (':' in a && suffix.isNotEmpty() && suffix.all { it.isDigit() }) a else "$a:8765"
}

/** HTTP/BLE 通道小胶囊徽章。 */
@Composable
private fun ChannelBadge(channel: String) {
    StatusChip(channel, MaterialTheme.colorScheme.primary)
}

/** 新增/编辑对话框：名称、联动方式（HTTP/BLE）、地址、token（仅 HTTP）、备注。 */
@Composable
private fun DeviceEditDialog(
    device: DeviceEntity?,
    onDismiss: () -> Unit,
    onSave: (DeviceEntity) -> Unit
) {
    var name by remember { mutableStateOf(device?.name ?: "") }
    var channel by remember { mutableStateOf(device?.channel ?: "HTTP") }
    var address by remember { mutableStateOf(device?.address ?: "") }
    var token by remember { mutableStateOf(device?.token ?: "") }
    var note by remember { mutableStateOf(device?.note ?: "") }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (device == null) "新增设备" else "编辑设备") },
        text = {
            Column {
                GlassTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "名称",
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChip(text = "HTTP", selected = channel == "HTTP", onClick = { channel = "HTTP" })
                    GlassChip(text = "BLE", selected = channel == "BLE", onClick = { channel = "BLE" })
                }
                Spacer(modifier = Modifier.height(8.dp))
                GlassTextField(
                    value = address,
                    onValueChange = { address = it },
                    placeholder = if (channel == "HTTP") "主机[:端口]（默认 8765）" else "MAC 地址",
                    modifier = Modifier.fillMaxWidth()
                )
                if (channel == "HTTP") {
                    Spacer(modifier = Modifier.height(8.dp))
                    GlassTextField(
                        value = token,
                        onValueChange = { token = it },
                        placeholder = "Token（可选）",
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                GlassTextField(
                    value = note,
                    onValueChange = { note = it },
                    placeholder = "备注（可选）",
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        DeviceEntity(
                            id = device?.id ?: 0,
                            name = name.trim(),
                            channel = channel,
                            address = address.trim(),
                            token = token.trim(),
                            configJson = device?.configJson ?: "",
                            note = note.trim(),
                            createdAt = device?.createdAt ?: 0,
                            updatedAt = device?.updatedAt ?: 0,
                            lastSeenAt = device?.lastSeenAt ?: 0
                        )
                    )
                },
                enabled = name.isNotBlank() && address.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

private fun formatSeen(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

/** 添加方式选择弹窗里的一行（Step 38）：标题 + 说明，整行可点。 */
@Composable
private fun AddOptionRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/**
 * 配对添加对话框（Step 38，输入方）：对方地址 + 6 位配对码 → POST /pair → 双方自动登记。
 * 结果就地渲染（成功含 /status 回验结论）；配对中禁用按钮防连点；成功后确认钮变「完成」。
 * Step 43：initialAddress 支持从「局域网发现」带入地址，用户只需输配对码。
 */
@Composable
private fun PairInputDialog(
    initialAddress: String = "",
    onDismiss: () -> Unit,
    onPair: (address: String, pin: String, onResult: (PairResult) -> Unit) -> Unit
) {
    var address by remember { mutableStateOf(initialAddress) }
    var pin by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PairResult?>(null) }
    GlassDialog(
        onDismissRequest = { if (!pairing) onDismiss() },
        title = { Text("配对添加") },
        text = {
            Column {
                Text(
                    "在对方设备上点「我显示配对码」，把它的地址和配对码填到下面。配对成功后双方自动登记，无需手抄 Token。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                GlassTextField(
                    value = address,
                    onValueChange = { address = it },
                    placeholder = "对方地址 host[:端口]（如 192.168.1.100）",
                    enabled = !pairing,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                GlassTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(6) },
                    placeholder = "6 位配对码",
                    enabled = !pairing,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                if (pairing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp))
                        Text(
                            "  配对中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                when (val r = result) {
                    is PairResult.Success -> Text(
                        "已绑定「${r.peerName}」" + (if (r.verified) "，双向连通正常" else "（状态回验失败，可稍后在列表刷新）"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    is PairResult.Error -> Text(
                        r.msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    null -> Unit
                }
            }
        },
        confirmButton = {
            if (result is PairResult.Success) {
                TextButton(onClick = onDismiss) { Text("完成") }
            } else {
                TextButton(
                    enabled = !pairing && address.isNotBlank() && pin.length == 6,
                    onClick = {
                        pairing = true
                        result = null
                        onPair(address, pin) { r ->
                            result = r
                            pairing = false
                        }
                    }
                ) { Text("配对") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !pairing) { Text("取消") }
        }
    )
}

/**
 * 显示配对码对话框（Step 38，展示方）：大号配对码 + 本机地址 + 5 分钟倒计时 +
 * 状态机（等待 → 成功/过期/作废，后两者可一键重新生成）。
 * 打开即 startPairing，关闭（onDispose）即 cancelPairing；服务未运行时只给开启引导。
 */
@Composable
private fun PairDisplayDialog(onDismiss: () -> Unit) {
    val serviceRunning = remember { HttpTriggerServer.running }
    val pairing by HttpTriggerServer.pairingState.collectAsState()
    var localIp by remember { mutableStateOf("…") }

    LaunchedEffect(Unit) {
        if (serviceRunning) HttpTriggerServer.startPairing()
        localIp = withContext(Dispatchers.IO) { HttpTriggerServer.localIpAddress() }
    }
    DisposableEffect(Unit) {
        onDispose { HttpTriggerServer.cancelPairing() }
    }
    // 1 秒心跳：刷新倒计时并把到期的等待窗口翻转为 EXPIRED
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            HttpTriggerServer.expirePairingIfDue()
            delay(1000)
        }
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("我的配对码") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (!serviceRunning) {
                    Text(
                        "HTTP 触发服务未运行，无法被配对。请先到 设置 → 网络服务 → 互联设置 开启服务，再回来发起配对。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                } else pairing?.let { p ->
                    Text(
                        "${p.pin.substring(0, 3)} ${p.pin.substring(3)}",
                        style = MaterialTheme.typography.displayMedium,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 2.sp,
                        color = if (p.status == HttpTriggerServer.PairStatus.WAITING) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SelectionContainer {
                        Text(
                            "本机地址 $localIp:${HttpTriggerServer.PORT}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    when (p.status) {
                        HttpTriggerServer.PairStatus.WAITING -> {
                            val remainSec = (((p.expiresAt - now).coerceAtLeast(0)) + 999) / 1000
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(top = 12.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp))
                                Text(
                                    "  等待对方输入配对码…（剩余 ${remainSec / 60}:${"%02d".format(remainSec % 60)}）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        HttpTriggerServer.PairStatus.SUCCESS -> Text(
                            "已与「${p.peerName.ifEmpty { "对方设备" }}」配对，设备列表已更新",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        HttpTriggerServer.PairStatus.EXPIRED -> PairRetryRow("配对码已过期")
                        HttpTriggerServer.PairStatus.EXHAUSTED -> PairRetryRow("错误次数过多，配对码已作废")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(if (pairing?.status == HttpTriggerServer.PairStatus.SUCCESS) "完成" else "关闭")
            }
        }
    )
}

/** 配对窗口过期/作废后的提示行 + 「重新生成配对码」按钮（Step 38）。 */
@Composable
private fun PairRetryRow(msg: String) {
    Column(modifier = Modifier.padding(top = 12.dp)) {
        Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { HttpTriggerServer.startPairing() }) { Text("重新生成配对码") }
    }
}

/** 文件大小人性化（B/KB/MB）。 */
internal fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
