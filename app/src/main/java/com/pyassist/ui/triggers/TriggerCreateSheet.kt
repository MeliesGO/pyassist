package com.pyassist.ui.triggers

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.db.TriggerEntity
import com.pyassist.engine.CronEval
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.geofence.GeoFenceMonitor
import com.pyassist.trigger.schedule.ScheduleConfig
import com.pyassist.ui.theme.GlassDropdownMenu
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 触发器新建面（P2 回补：TriggerScreen 下线后，创建入口收敛到总览页）：
 * ① TriggerCreateDialog 选目标（脚本/工作流）+ 类型（定时/系统事件/通知/内部事件）；
 * ② 按类型弹对应配置对话框（ScheduleDialog/EventDialog/NotifyDialog/PyEventDialog——
 * 表单逻辑从删除前的 TriggerScreen/NotifyDialog 原样捞回，不重设计）。
 * 四个配置对话框均带 initial 参数：null=新建，非 null=预填现有配置的编辑模式（总览页「编辑配置」复用）。
 * HTTP 触发不落表（信息卡，随旧页下线未捞）；MANUAL_* 由快捷入口页管理，不在此新建。
 */

/** 可新建类型（值 → 中文标签）。MANUAL_* 与 HTTP 不在此列（见文件头注释）。 */
internal val CREATABLE_TYPES = listOf(
    TriggerManager.TYPE_SCHEDULE to "定时任务",
    TriggerManager.TYPE_EVENT to "系统事件",
    TriggerManager.TYPE_NOTIFICATION to "通知监听",
    TriggerManager.TYPE_PY_EVENT to "内部事件（脚本联动）"
)

/** 新建第一步：目标（脚本/工作流）+ 类型选择。focusTarget 为焦点预选（焦点态跳入时自动带上）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TriggerCreateDialog(
    scriptNames: Map<Long, String>,
    workflowNames: Map<Long, String>,
    focusTarget: Pair<Boolean, Long>?,   // (isWorkflow, id)，预选
    onConfirm: (isWorkflow: Boolean, targetId: Long, type: String) -> Unit,
    onDismiss: () -> Unit
) {
    var isWorkflow by remember { mutableStateOf(focusTarget?.first ?: false) }
    val options = if (isWorkflow) workflowNames else scriptNames
    var targetId by remember { mutableStateOf(focusTarget?.second ?: 0L) }
    var type by remember { mutableStateOf(TriggerManager.TYPE_SCHEDULE) }
    var targetMenu by remember { mutableStateOf(false) }
    var typeMenu by remember { mutableStateOf(false) }
    // 切目标形态时清已选目标（防脚本 id 串到工作流）
    LaunchedEffect(isWorkflow) {
        if (targetId != 0L && !options.containsKey(targetId)) targetId = 0L
    }
    // 列表晚到时兜底选中第一项
    LaunchedEffect(options) {
        if (targetId == 0L && options.isNotEmpty()) targetId = options.keys.first()
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建触发器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 目标形态分段
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(false to "脚本", true to "工作流").forEach { (wf, label) ->
                        val sel = isWorkflow == wf
                        AssistChip(
                            onClick = { isWorkflow = wf },
                            label = { Text(label) },
                            leadingIcon = {
                                Icon(
                                    if (wf) Icons.Default.Share else Icons.Default.Star,
                                    contentDescription = null,
                                    tint = if (sel) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        )
                    }
                }
                // 目标选择
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { targetMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(options[targetId] ?: "选择目标…")
                    }
                    GlassDropdownMenu(expanded = targetMenu, onDismissRequest = { targetMenu = false }) {
                        options.forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(name) }, onClick = { targetId = id; targetMenu = false })
                        }
                    }
                }
                // 类型选择
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { typeMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                when (type) {
                                    TriggerManager.TYPE_SCHEDULE -> Icons.Default.DateRange
                                    TriggerManager.TYPE_NOTIFICATION -> Icons.Default.Notifications
                                    TriggerManager.TYPE_PY_EVENT -> Icons.Default.Share
                                    else -> Icons.Default.Star
                                },
                                contentDescription = null,
                                modifier = Modifier.padding(end = 6.dp)
                            )
                            Text(CREATABLE_TYPES.first { it.first == type }.second)
                        }
                    }
                    GlassDropdownMenu(expanded = typeMenu, onDismissRequest = { typeMenu = false }) {
                        CREATABLE_TYPES.forEach { (value, label) ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { type = value; typeMenu = false })
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = targetId != 0L,
                onClick = { onConfirm(isWorkflow, targetId, type) }
            ) { Text("下一步") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** cron 模板：标签 → 表达式。 */
private val CRON_TEMPLATES = listOf(
    "每天 7:00" to "0 7 * * *",
    "每小时" to "0 * * * *",
    "每 30 分钟" to "*/30 * * * *",
    "工作日 9:00" to "0 9 * * 1-5"
)

/** 定时配置弹窗：cron 输入（实时校验）+ 模板 chips + 下次触发时间 + 省电模式开关。
 *  从删除前的 TriggerScreen 原样捞回；initial 非 null = 编辑模式（预填 cron/省电开关）。 */
@Composable
internal fun ScheduleDialog(
    initial: TriggerEntity? = null,
    onEval: suspend (String) -> CronEval,
    onSave: (cron: String, lowPower: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val initialConfig = remember(initial) { initial?.let { ScheduleConfig.parse(it.configJson) } }
    var cron by remember { mutableStateOf(initialConfig?.cron.orEmpty()) }
    var lowPower by remember { mutableStateOf(initialConfig?.lowPower ?: false) }
    var eval by remember { mutableStateOf<CronEval?>(null) }
    var evaluating by remember { mutableStateOf(false) }

    // 输入防抖 400ms 后经 :py 进程 croniter 校验并算下次触发
    LaunchedEffect(cron) {
        val expr = cron.trim()
        if (expr.isEmpty()) {
            eval = null
            evaluating = false
            return@LaunchedEffect
        }
        evaluating = true
        delay(400)
        eval = onEval(expr)
        evaluating = false
    }

    val exprBlank = cron.isBlank()
    val valid = !exprBlank && eval?.valid == true

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加定时任务" else "编辑定时任务") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = cron,
                    onValueChange = { cron = it },
                    singleLine = true,
                    label = { Text("cron 表达式（分 时 日 月 周）") },
                    isError = !exprBlank && !evaluating && eval?.valid == false,
                    supportingText = {
                        when {
                            exprBlank -> Text(" ")
                            evaluating -> Text("校验中…")
                            eval?.valid == true -> Text("下次触发：${formatNextRun(eval!!.nextAt)}")
                            else -> Text("表达式不合法", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CRON_TEMPLATES.take(2).forEach { (label, expr) ->
                        AssistChip(onClick = { cron = expr }, label = { Text(label) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CRON_TEMPLATES.drop(2).forEach { (label, expr) ->
                        AssistChip(onClick = { cron = expr }, label = { Text(label) })
                    }
                }
                // 精确闹钟权限未授予且未选省电模式时预警：安卓14+/澎湃默认拒绝 SCHEDULE_EXACT_ALARM，
                // 降级闹钟在 MIUI 休眠下会被成批延迟（排错手册 #8 的降级路径）
                val context = LocalContext.current
                val exactAlarmOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
                if (!lowPower && !exactAlarmOk) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f))
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "未授予「精确闹钟」权限，到点可能延迟很久才触发",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        "package:${context.packageName}".toUri()
                                    )
                                )
                            }
                        }) { Text("去授权") }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("省电模式")
                        Text(
                            "触发时间可能有十几分钟偏差",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = lowPower, onCheckedChange = { lowPower = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && !evaluating,
                onClick = { onSave(cron.trim(), lowPower) }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 下次触发时间显示："x月x日 07:00"。 */
private fun formatNextRun(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(millis))

/** 系统事件配置弹窗：事件类型下拉 + 按事件类型的过滤字段（SSID/设备/关键词/目标应用）。
 *  从删除前的 TriggerScreen 原样捞回；initial 非 null = 编辑模式（预填事件类型与各过滤字段）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EventDialog(
    initial: TriggerEntity? = null,
    onLoadApps: suspend () -> List<InstalledApp>,
    onSave: (EventConfig) -> Unit,
    onDismiss: () -> Unit
) {
    val initialCfg = remember(initial) { initial?.let { EventConfig.parse(it.configJson) } }
    var selected by remember {
        mutableStateOf(
            initialCfg?.event?.takeIf { e -> EventConfig.ALL.any { it.first == e } }
                ?: EventConfig.POWER_CONNECTED
        )
    }
    // 过滤字段（仅相关事件显示）
    var ssid by remember { mutableStateOf(initialCfg?.ssid.orEmpty()) }
    var device by remember { mutableStateOf(initialCfg?.device.orEmpty()) }
    var keyword by remember { mutableStateOf(initialCfg?.keyword.orEmpty()) }
    var pkg by remember { mutableStateOf(initialCfg?.pkg.orEmpty()) }
    var tagId by remember { mutableStateOf(initialCfg?.tagId.orEmpty()) }
    var ndefContains by remember { mutableStateOf(initialCfg?.ndefContains.orEmpty()) }
    // geofence 字段（0/空值回落空串，由用户重填）
    var fenceLat by remember { mutableStateOf(initialCfg?.lat?.takeIf { it != 0.0 }?.toString().orEmpty()) }
    var fenceLng by remember { mutableStateOf(initialCfg?.lng?.takeIf { it != 0.0 }?.toString().orEmpty()) }
    var fenceRadius by remember { mutableStateOf(initialCfg?.radiusM?.takeIf { it > 0 }?.toString().orEmpty()) }
    var fenceDwell by remember { mutableStateOf(initialCfg?.dwellSec?.takeIf { it > 0 }?.toString().orEmpty()) }
    var fenceTransition by remember { mutableStateOf(initialCfg?.transition ?: "both") }
    var pkgLabel by remember { mutableStateOf<String?>(null) }
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var appMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // 应用选择器数据（仅 app_foreground 用）；编辑模式同时反查已选包名的显示名
        runCatching {
            val list = onLoadApps()
            apps = list
            if (pkg.isNotBlank()) pkgLabel = list.firstOrNull { it.packageName == pkg }?.label
        }
    }
    var dropdownExpanded by remember { mutableStateOf(false) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加系统事件" else "编辑系统事件") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { dropdownExpanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(EventConfig.labelOf(selected))
                    }
                    GlassDropdownMenu(
                        expanded = dropdownExpanded,
                        onDismissRequest = { dropdownExpanded = false }
                    ) {
                        EventConfig.ALL.forEach { (value, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = { selected = value; dropdownExpanded = false }
                            )
                        }
                    }
                }

                // ── 按事件类型的过滤字段（留空=不过滤） ──
                if (selected == EventConfig.WIFI_CONNECTED) {
                    OutlinedTextField(
                        value = ssid,
                        onValueChange = { ssid = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("WiFi 名称（SSID，留空 = 任何 WiFi）") },
                        singleLine = true
                    )
                }
                if (selected == EventConfig.BT_DEVICE_CONNECTED || selected == EventConfig.BT_DEVICE_DISCONNECTED) {
                    OutlinedTextField(
                        value = device,
                        onValueChange = { device = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("设备名关键词或完整 MAC（留空 = 任何设备）") },
                        singleLine = true
                    )
                }
                if (selected == EventConfig.SMS_RECEIVED) {
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("关键词（匹配正文/发送方，留空 = 任何短信）") },
                        singleLine = true
                    )
                    Text(
                        "需「收短信」权限：设置 → 权限与授权 → 扩展权限",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selected == EventConfig.NFC_TAG) {
                    OutlinedTextField(
                        value = tagId,
                        onValueChange = { tagId = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("标签 ID（十六进制，留空 = 任何标签）") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = ndefContains,
                        onValueChange = { ndefContains = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("NDEF 文本包含（留空 = 不过滤）") },
                        singleLine = true
                    )
                    Text(
                        "学习 tag_id：先保存空 tag_id 的触发器，贴一次标签后在触发器日志里可看到 tag_id，再回来填",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selected == EventConfig.APP_FOREGROUND) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { appMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                when {
                                    pkg.isBlank() -> "选择目标应用（必选）"
                                    pkgLabel != null -> "$pkgLabel（$pkg）"
                                    else -> pkg
                                }
                            )
                        }
                        GlassDropdownMenu(
                            expanded = appMenuExpanded,
                            onDismissRequest = { appMenuExpanded = false }
                        ) {
                            (apps ?: emptyList()).forEach { app ->
                                DropdownMenuItem(
                                    text = { Text(app.label) },
                                    onClick = {
                                        pkg = app.packageName
                                        pkgLabel = app.label
                                        appMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    Text(
                        "需要无障碍服务授权且引擎服务存活；同应用连续事件只触发一次",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selected == EventConfig.GEOFENCE) {
                    GeoFenceFields(
                        lat = fenceLat, onLat = { fenceLat = it },
                        lng = fenceLng, onLng = { fenceLng = it },
                        radius = fenceRadius, onRadius = { fenceRadius = it },
                        dwell = fenceDwell, onDwell = { fenceDwell = it },
                        transition = fenceTransition, onTransition = { fenceTransition = it }
                    )
                }

                Text(
                    "屏幕、网络、摇一摇、WiFi 事件需要引擎服务存活（App 内运行过脚本、\"PyAssist 运行中\"通知存在）才能触发；摇一摇在部分设备息屏后不生效（传感器硬件限制）。部分国产 ROM 上充电/耳机事件同样需要引擎服务存活。同类事件 3 秒内只触发一次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            // geofence：经纬度合法且半径 >0 才允许保存
            val geofenceOk = selected != EventConfig.GEOFENCE || (
                fenceLat.toDoubleOrNull()?.let { it in -90.0..90.0 } == true &&
                    fenceLng.toDoubleOrNull()?.let { it in -180.0..180.0 } == true &&
                    (fenceRadius.toIntOrNull() ?: 0) > 0
                )
            TextButton(
                onClick = {
                    onSave(
                        EventConfig(
                            event = selected,
                            ssid = ssid.trim(),
                            device = device.trim(),
                            keyword = keyword.trim(),
                            pkg = pkg.trim(),
                            tagId = tagId.trim(),
                            ndefContains = ndefContains.trim(),
                            lat = fenceLat.toDoubleOrNull() ?: 0.0,
                            lng = fenceLng.toDoubleOrNull() ?: 0.0,
                            radiusM = fenceRadius.toIntOrNull() ?: 0,
                            transition = fenceTransition,
                            dwellSec = fenceDwell.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                            // 表单外的字段（电量阈值/方向，仅 MCP 等外部通道会配）编辑时原样保留
                            threshold = initialCfg?.threshold ?: 0,
                            direction = initialCfg?.direction ?: "above"
                        )
                    )
                },
                enabled = (selected != EventConfig.APP_FOREGROUND || pkg.isNotBlank()) && geofenceOk
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 内部事件（脚本联动）配置弹窗：topic 输入。从删除前的 TriggerScreen 原样捞回；initial 非 null = 编辑模式（预填 topic）。 */
@Composable
internal fun PyEventDialog(
    initial: TriggerEntity? = null,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var topic by remember {
        mutableStateOf(
            initial?.let { runCatching { org.json.JSONObject(it.configJson).optString("topic") }.getOrDefault("") }.orEmpty()
        )
    }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("内部事件（脚本联动）") },
        text = {
            Column {
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("事件 topic") },
                    singleLine = true
                )
                Text(
                    "任何脚本执行 Bus.emit(\"${topic.ifBlank { "pickup" }}\", {\"code\": …}) 时，目标脚本被拉起运行；脚本内用 intent_extra() 读 event_topic / event_data。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(topic.trim()) },
                enabled = topic.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 地理围栏字段块（EventDialog 内嵌）：经纬度/半径/停留 + 迁移方向 + 「使用当前位置」+ 权限引导。
 * 引导复用引导页模式（KeepAliveGuideScreen 同款：状态实时刷新 + 逐项去授权跳转）：
 * 前台定位走运行时授权弹窗；后台定位 Android 10+ 不允许弹窗直授，跳应用详情页由用户改「始终允许」。
 */
@Composable
private fun GeoFenceFields(
    lat: String, onLat: (String) -> Unit,
    lng: String, onLng: (String) -> Unit,
    radius: String, onRadius: (String) -> Unit,
    dwell: String, onDwell: (String) -> Unit,
    transition: String, onTransition: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fineGranted by remember { mutableStateOf(GeoFenceMonitor.locationGranted(context)) }
    var bgGranted by remember { mutableStateOf(GeoFenceMonitor.backgroundLocationGranted(context)) }
    var locating by remember { mutableStateOf(false) }

    // 从系统设置页返回（ON_RESUME）时刷新授权状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                fineGranted = GeoFenceMonitor.locationGranted(context)
                bgGranted = GeoFenceMonitor.backgroundLocationGranted(context)
                if (fineGranted) GeoFenceMonitor.ensurePassiveListener(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        fineGranted = GeoFenceMonitor.locationGranted(context)
        bgGranted = GeoFenceMonitor.backgroundLocationGranted(context)
        // 授权到手即补注册被动监听（否则要等下次冷启动/兜底 Worker 唤醒才生效）
        if (fineGranted) GeoFenceMonitor.ensurePassiveListener(context)
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = lat,
            onValueChange = onLat,
            modifier = Modifier.weight(1f),
            label = { Text("纬度") },
            singleLine = true
        )
        OutlinedTextField(
            value = lng,
            onValueChange = onLng,
            modifier = Modifier.weight(1f),
            label = { Text("经度") },
            singleLine = true
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = radius,
            onValueChange = onRadius,
            modifier = Modifier.weight(1f),
            label = { Text("半径（米）") },
            singleLine = true
        )
        OutlinedTextField(
            value = dwell,
            onValueChange = onDwell,
            modifier = Modifier.weight(1f),
            label = { Text("停留秒数（0=立即）") },
            singleLine = true
        )
    }
    // 迁移方向
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("enter" to "进入", "exit" to "离开", "both" to "进入+离开").forEach { (value, label) ->
            val sel = transition == value
            AssistChip(
                onClick = { onTransition(value) },
                label = {
                    Text(label, color = if (sel) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            )
        }
    }
    // 使用当前位置（未授权先发起运行时授权）
    OutlinedButton(
        onClick = {
            if (!fineGranted) {
                permLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            } else {
                scope.launch {
                    locating = true
                    val loc = GeoFenceMonitor.currentLocation(context)
                    locating = false
                    if (loc != null) {
                        onLat(String.format(Locale.US, "%.6f", loc.latitude))
                        onLng(String.format(Locale.US, "%.6f", loc.longitude))
                    }
                }
            }
        },
        enabled = !locating,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            when {
                locating -> "定位中…"
                !fineGranted -> "使用当前位置（先授权定位）"
                else -> "使用当前位置"
            }
        )
    }
    // 后台定位引导：周期兜底在后台拿新点需要「始终允许」
    if (fineGranted && !bgGranted) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "后台定位未授予：息屏/后台时只能靠缓存位置判定，围栏响应会变慢。请到系统设置把定位改为「始终允许」",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                )
            }) { Text("去设置") }
        }
    }
    Text(
        "耗电策略：被动搭车定位（别的应用定位时顺路收点，零额外耗电）+ 15 分钟周期兜底取位；" +
            "边界抖动由滞回死区与停留时间抑制。无需 GMS。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
