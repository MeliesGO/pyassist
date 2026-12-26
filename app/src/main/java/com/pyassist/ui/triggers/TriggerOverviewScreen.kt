package com.pyassist.ui.triggers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.TriggerEntity
import com.pyassist.data.db.TriggerLogEntity
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.geofence.GeoFenceMonitor
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusChip
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 触发器总览页（F2）：跨脚本/工作流的全景列表，启停开关 + 下次触发时间。
 * 解决「我的自动化都在跑什么」的可见性问题（原先只能进单脚本逐页查看）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TriggerOverviewScreen(
    onBack: () -> Unit,
    viewModel: TriggerOverviewViewModel = hiltViewModel()
) {
    val triggers by viewModel.visibleTriggers.collectAsState()
    val scriptNames by viewModel.scriptNames.collectAsState()
    val workflowNames by viewModel.workflowNames.collectAsState()
    val recentLogs by viewModel.recentLogs.collectAsState()
    val focusLabel by viewModel.focusLabel.collectAsState()
    val focusedOnly by viewModel.focusedOnly.collectAsState()

    // 新建编排：第一步选目标+类型（showCreate），第二步按类型弹配置对话框（pendingCreate）
    var showCreate by remember { mutableStateOf(false) }
    var pendingCreate by remember { mutableStateOf<Triple<Boolean, Long, String>?>(null) }  // (isWorkflow, targetId, type)
    var conditionTarget by remember { mutableStateOf<TriggerEntity?>(null) }
    // 管理链路（P1 死胡同修复）：重配（按类型预填配置对话框）与删除确认
    var editTarget by remember { mutableStateOf<TriggerEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<TriggerEntity?>(null) }

    /** 行内目标名（脚本/工作流/技能哨兵），删除确认弹窗复用同一套命名。 */
    fun targetNameOf(t: TriggerEntity): String = if (t.targetType == "WORKFLOW")
        workflowNames[t.scriptId]?.let { "工作流：$it" } ?: "工作流#${t.scriptId}"
    else
        // 技能/agent 任务触发器（scriptId=0 哨兵无库脚本）按 configJson.skill_name 显示
        com.pyassist.data.SkillTriggerSync.skillNameOf(t.configJson)?.let { "技能：$it" }
            ?: scriptNames[t.scriptId] ?: "脚本#${t.scriptId}"

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "触发器总览",
                onBack = onBack,
                subtitle = focusLabel,
                actions = {
                    // 新建（P2 回补：创建入口收敛到本页；焦点态自动预选焦点目标）
                    GlassIconButton(onClick = { showCreate = true }) {
                        Icon(Icons.Default.Add, contentDescription = "新建触发器",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
        // 焦点横幅（从脚本/工作流编辑器跳入时）：预过滤到目标，一键回全景
        if (focusLabel != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "焦点：${focusLabel}" + if (focusedOnly) "（仅看它的触发器）" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                if (focusedOnly) {
                    Text(
                        "查看全部 ›",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { viewModel.focusedOnly.value = false }
                    )
                }
            }
        }
        if (triggers.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (focusedOnly && focusLabel != null) "该目标还没有触发器"
                    else "还没有触发器\n（点右上角 + 新建）",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(triggers, key = { it.id }) { trigger ->
                    // 条件只对走门控的三类开放（MANUAL_* 不过 ConditionChecker，配了也不生效）
                    val supportsConditions = trigger.type == TriggerManager.TYPE_SCHEDULE ||
                        trigger.type == TriggerManager.TYPE_EVENT ||
                        trigger.type == TriggerManager.TYPE_NOTIFICATION
                    // 技能定时（哨兵直挂）由技能页同步重建/刷快照，行内删改会被下次同步覆盖，不开放管理入口
                    val skillManaged = com.pyassist.data.SkillTriggerSync.hasSkillTemplate(trigger.configJson)
                    TriggerRow(
                        trigger = trigger,
                        targetName = targetNameOf(trigger),
                        logs = recentLogs[trigger.id].orEmpty(),
                        onToggle = { enabled -> viewModel.setEnabled(trigger, enabled) },
                        onEditConditions = if (supportsConditions) ({ conditionTarget = trigger }) else null,
                        onEdit = if (!skillManaged && CREATABLE_TYPES.any { it.first == trigger.type })
                            ({ editTarget = trigger }) else null,
                        onDelete = if (!skillManaged) ({ deleteTarget = trigger }) else null
                    )
                }
            }
        }
        }
    }

    // ─── 新建编排：① 目标+类型 → ② 按类型的配置对话框（表单逻辑捞自删除前的 TriggerScreen） ───
    if (showCreate) {
        TriggerCreateDialog(
            scriptNames = scriptNames,
            workflowNames = workflowNames,
            focusTarget = viewModel.currentFocus?.let { it.isWorkflow to it.id },
            onConfirm = { isWorkflow, targetId, type ->
                showCreate = false
                pendingCreate = Triple(isWorkflow, targetId, type)
            },
            onDismiss = { showCreate = false }
        )
    }
    pendingCreate?.let { (isWorkflow, targetId, type) ->
        val dismiss = { pendingCreate = null }
        when (type) {
            TriggerManager.TYPE_SCHEDULE -> ScheduleDialog(
                onEval = { viewModel.evalCron(it) },
                onSave = { cron, lowPower ->
                    viewModel.create(isWorkflow, targetId, type,
                        com.pyassist.trigger.schedule.ScheduleConfig(cron = cron, lowPower = lowPower).toJson())
                    dismiss()
                },
                onDismiss = dismiss
            )
            TriggerManager.TYPE_EVENT -> EventDialog(
                onLoadApps = { viewModel.installedApps() },
                onSave = { config ->
                    viewModel.create(isWorkflow, targetId, type, config.toJson())
                    dismiss()
                },
                onDismiss = dismiss
            )
            TriggerManager.TYPE_NOTIFICATION -> NotifyDialog(
                initial = null,
                onLoadApps = { viewModel.installedApps() },
                onSave = { packages, keyword, minIntervalSec ->
                    viewModel.create(
                        isWorkflow, targetId, type,
                        com.pyassist.trigger.notify.NotifyConfig(
                            packages = packages.sorted(),
                            keyword = keyword.trim().ifEmpty { null },
                            minIntervalSec = minIntervalSec.coerceAtLeast(0)
                        ).toJson()
                    )
                    dismiss()
                },
                onDismiss = dismiss
            )
            else -> PyEventDialog(
                onSave = { topic ->
                    viewModel.create(isWorkflow, targetId, type,
                        org.json.JSONObject().put("topic", topic).toString())
                    dismiss()
                },
                onDismiss = dismiss
            )
        }
    }

    // 条件编辑（定时/事件/通知的门控条件；捞回的 ConditionDialog）
    conditionTarget?.let { editing ->
        ConditionDialog(
            trigger = editing,
            onSave = { conditions ->
                viewModel.saveConditions(editing, conditions)
                conditionTarget = null
            },
            onDismiss = { conditionTarget = null }
        )
    }

    // ─── 重配（编辑）：目标/类型不动，按类型弹预填配置对话框，保存写回原行（SCHEDULE 由 VM 重排程） ───
    editTarget?.let { editing ->
        val dismiss = { editTarget = null }
        when (editing.type) {
            TriggerManager.TYPE_SCHEDULE -> ScheduleDialog(
                initial = editing,
                onEval = { viewModel.evalCron(it) },
                onSave = { cron, lowPower ->
                    viewModel.updateConfig(editing,
                        com.pyassist.trigger.schedule.ScheduleConfig(cron = cron, lowPower = lowPower).toJson())
                    dismiss()
                },
                onDismiss = dismiss
            )
            TriggerManager.TYPE_EVENT -> EventDialog(
                initial = editing,
                onLoadApps = { viewModel.installedApps() },
                onSave = { config ->
                    viewModel.updateConfig(editing, config.toJson())
                    dismiss()
                },
                onDismiss = dismiss
            )
            TriggerManager.TYPE_NOTIFICATION -> NotifyDialog(
                initial = editing,
                onLoadApps = { viewModel.installedApps() },
                onSave = { packages, keyword, minIntervalSec ->
                    viewModel.updateConfig(
                        editing,
                        com.pyassist.trigger.notify.NotifyConfig(
                            packages = packages.sorted(),
                            keyword = keyword.trim().ifEmpty { null },
                            minIntervalSec = minIntervalSec.coerceAtLeast(0)
                        ).toJson()
                    )
                    dismiss()
                },
                onDismiss = dismiss
            )
            else -> PyEventDialog(
                initial = editing,
                onSave = { topic ->
                    viewModel.updateConfig(editing,
                        org.json.JSONObject().put("topic", topic).toString())
                    dismiss()
                },
                onDismiss = dismiss
            )
        }
    }

    // 删除确认（写明目标名与类型，防误删；确认走 VM 数据层路径，列表 Flow 自动刷新）
    deleteTarget?.let { del ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除触发器") },
            text = {
                Text(
                    "确定删除「${targetNameOf(del)}」的${typeLabel(del.type)}触发器吗？" +
                        configSummary(del).takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(del)
                    deleteTarget = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 单行触发器：类型徽章 + 目标名 + 配置摘要 + 下次触发 + 启停开关；点卡片展开最近评估记录（D1 排障）
 *  + 条件编辑入口（onEditConditions 非空时显示——走门控的定时/事件/通知三类）。
 *  行尾 ⋮ 菜单：编辑配置（onEdit 非空时）与删除（onDelete 非空时）；技能哨兵触发器两项均空不显示。 */
@Composable
private fun TriggerRow(
    trigger: TriggerEntity,
    targetName: String,
    logs: List<TriggerLogEntity>,
    onToggle: (Boolean) -> Unit,
    onEditConditions: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    var expanded by rememberSaveable(trigger.id) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    ContentCard(modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
        Column {
            Row(
                modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TypeChip(trigger.type)
                        Text(
                            targetName,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                    val summary = configSummary(trigger)
                    if (summary.isNotEmpty()) {
                        Text(
                            summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                    // 地理围栏：持久化的当前判定位置（栏内/栏外/未判定），展开或列表刷新时重读
                    if (trigger.type == TriggerManager.TYPE_EVENT &&
                        EventConfig.parse(trigger.configJson)?.event == EventConfig.GEOFENCE
                    ) {
                        Text(
                            "当前位置：" + GeoFenceMonitor.positionLabel(LocalContext.current, trigger.id),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                    if (trigger.type == TriggerManager.TYPE_SCHEDULE && trigger.nextRunAt > 0) {
                        Text(
                            "下次：" + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(trigger.nextRunAt)),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (trigger.enabled) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
                if (onEdit != null || onDelete != null) {
                    Box {
                        IconButton(onClick = { menu = true }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = "更多操作",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (onEdit != null) {
                                DropdownMenuItem(
                                    text = { Text("编辑配置") },
                                    onClick = { menu = false; onEdit() }
                                )
                            }
                            if (onDelete != null) {
                                DropdownMenuItem(
                                    text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                    onClick = { menu = false; onDelete() }
                                )
                            }
                        }
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = "评估记录",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 4.dp).size(18.dp)
                )
                Switch(checked = trigger.enabled, onCheckedChange = onToggle)
            }
            if (expanded) {
                EvalHistory(logs)
                if (onEditConditions != null) {
                    Text(
                        "编辑条件 ›",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(start = 14.dp, bottom = 10.dp)
                            .clickable { onEditConditions() }
                    )
                }
            }
        }
    }
}

/** 最近评估记录块（D1 排障可见性）：触发=✓ + 来源说明；未触发=✗ + 原因（未满足条件/限频/防自触发）。 */
@Composable
private fun EvalHistory(logs: List<TriggerLogEntity>) {
    Column(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 10.dp)) {
        if (logs.isEmpty()) {
            Text(
                "暂无评估记录（事件/通知/定时类在自动触发时记录）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            logs.take(5).forEach { log ->
                Column(modifier = Modifier.padding(top = 3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (log.fired) Icons.Filled.CheckCircle else Icons.Filled.Close,
                            contentDescription = null,
                            tint = if (log.fired) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(log.ts)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp)
                        )
                        Text(
                            log.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 8.dp)
                        )
                    }
                    // 判定链明细（P2：逐项条件评估/冷却剩余——"为什么没触发"不再只有一句结论）
                    if (log.detail.isNotEmpty()) {
                        Text(
                            log.detail,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 19.dp, top = 1.dp)
                        )
                    }
                }
            }
        }
    }
}

/** 类型中文标签（徽章与删除确认弹窗共用）。 */
private fun typeLabel(type: String): String = when (type) {
    TriggerManager.TYPE_SCHEDULE -> "定时"
    TriggerManager.TYPE_EVENT -> "事件"
    TriggerManager.TYPE_NOTIFICATION -> "通知"
    TriggerManager.TYPE_PY_EVENT -> "PyBus"
    else -> "手动"
}

/** 类型徽章。 */
@Composable
private fun TypeChip(type: String) {
    val color = when (type) {
        TriggerManager.TYPE_SCHEDULE -> MaterialTheme.colorScheme.primary
        TriggerManager.TYPE_EVENT -> MaterialTheme.colorScheme.tertiary
        TriggerManager.TYPE_NOTIFICATION -> MaterialTheme.colorScheme.secondary
        TriggerManager.TYPE_PY_EVENT -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    StatusChip(typeLabel(type), color)
}

/** 配置摘要：从 configJson 提取关键信息（cron/事件名/通知包名），失败静默返回空。 */
private fun configSummary(trigger: TriggerEntity): String = try {
    val cfg = JSONObject(trigger.configJson)
    when (trigger.type) {
        TriggerManager.TYPE_SCHEDULE -> "cron: " + cfg.optString("cron")
        TriggerManager.TYPE_EVENT -> {
            val ev = cfg.optString("event")
            val base = "事件: " + EventConfig.labelOf(ev).ifEmpty { ev }
            if (ev == EventConfig.GEOFENCE) {
                val dir = when (cfg.optString("transition")) {
                    "enter" -> "进入"
                    "exit" -> "离开"
                    else -> "进入+离开"
                }
                base + "（半径 ${cfg.optInt("radius_m")}m·$dir）"
            } else base
        }
        TriggerManager.TYPE_NOTIFICATION -> {
            val pkgs = cfg.optJSONArray("packages")?.let { arr ->
                (0 until arr.length()).joinToString(",") { arr.optString(it).substringAfterLast(".") }
            }.orEmpty()
            val kw = cfg.optString("keyword")
            "通知: $pkgs" + (if (kw.isNotEmpty()) "（关键词: $kw）" else "")
        }
        TriggerManager.TYPE_PY_EVENT -> "主题: " + cfg.optString("topic")
        else -> ""
    }
} catch (_: Exception) {
    ""
}
