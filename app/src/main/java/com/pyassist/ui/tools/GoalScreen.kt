package com.pyassist.ui.tools

import android.widget.Toast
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.CheckCircle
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 目标页（目标自治 2.1）：证据驱动 + 细分颗粒度目标面板——阶段步骤下可展开 tasks 细分任务
 * （各自状态/截止 due/验收标准/证据/卡点，步骤状态按任务自动汇总），进度条/今日实际落地
 * （完成步骤+任务+验收证据）/近 7 天活跃趋势/下一步/卡点/时间线；新建/勾选/归档。
 * 每日 8:00 目标引擎（GoalScheduler）照细分任务推进并写回证据，晚间反思按证据复盘与续拆。
 */
@Composable
fun GoalScreen(
    onBack: () -> Unit,
    viewModel: GoalViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val goals by viewModel.goals.collectAsState()
    val message by viewModel.message.collectAsState()
    var showCreate by remember { mutableStateOf(false) }
    var archiveTarget by remember { mutableStateOf<GoalViewModel.Goal?>(null) }

    val active = goals.filter { it.status == "active" }
    val archived = goals.filter { it.status != "active" }

    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.consumeMessage()
        }
    }

    // 从 AI 页/后台返回前台时重读 goals 域（Python 进程写入后即时可见）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.load()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "目标",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { showCreate = true }) {
                        Icon(Icons.Default.Add, contentDescription = "立目标",
                            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    }
                    GlassIconButton(onClick = { viewModel.load() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (active.isEmpty()) {
                item {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("还没有活跃目标", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "点右上角 + 立一个；更聪明的方式是去 AI 页说「帮我立个目标：……」，" +
                                    "它会帮你拆阶段、细分任务并绑定验收标准。之后每天 8:00 目标引擎自动推进、" +
                                    "跑验收并把证据写回步骤/任务",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            items(active, key = { it.id }) { goal ->
                val nowMs = System.currentTimeMillis()
                GoalCard(
                    goal = goal,
                    summary = GoalViewModel.dailySummary(goal, nowMs),
                    weekly = GoalViewModel.weeklyActivity(goal, nowMs),
                    onToggleStep = { idx -> viewModel.toggleStep(goal.id, idx) },
                    onToggleTask = { stepIdx, taskIdx -> viewModel.toggleTask(goal.id, stepIdx, taskIdx) },
                    onArchive = { archiveTarget = goal }
                )
            }
            if (archived.isNotEmpty()) {
                item {
                    Text("已归档 ${archived.size} 个", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 6.dp))
                }
                items(archived, key = { it.id }) { goal ->
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                goal.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            goal.timeline.lastOrNull()?.let {
                                Text(it.text, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }

    // ─── 新建目标对话框 ───
    if (showCreate) {
        var title by remember { mutableStateOf("") }
        var detail by remember { mutableStateOf("") }
        var steps by remember { mutableStateOf("") }
        GlassDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("立个目标") },
            text = {
                Column {
                    GlassTextField(
                        value = title, onValueChange = { title = it },
                        placeholder = "目标（如：三个月背完 6000 词）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    GlassTextField(
                        value = detail, onValueChange = { detail = it },
                        placeholder = "背景/衡量标准（可空）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    GlassTextField(
                        value = steps, onValueChange = { steps = it },
                        placeholder = "阶段一行一个（步骤｜验收标准）；行首缩进写细分任务（任务｜验收标准｜截止）",
                        singleLine = false,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (title.isNotBlank()) {
                        showCreate = false
                        viewModel.addGoal(title, detail, steps)
                    }
                }) { Text("立目标") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } }
        )
    }

    // ─── 归档确认 ───
    archiveTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { archiveTarget = null },
            title = { Text("归档「${target.title}」？") },
            text = { Text("达成归档会撒花标记；放弃归档只是移出活跃清单。历史都保留。") },
            confirmButton = {
                TextButton(onClick = {
                    archiveTarget = null
                    viewModel.archive(target.id, done = true)
                }) { Text("达成") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        archiveTarget = null
                        viewModel.archive(target.id, done = false)
                    }) { Text("放弃") }
                    TextButton(onClick = { archiveTarget = null }) { Text("取消") }
                }
            }
        )
    }
}

@Composable
private fun GoalCard(
    goal: GoalViewModel.Goal,
    summary: GoalDailySummary,
    weekly: List<Int>,
    onToggleStep: (Int) -> Unit,
    onToggleTask: (Int, Int) -> Unit,
    onArchive: () -> Unit
) {
    val stepDone = goal.plan.count { it.status == "done" }
    val stepTotal = goal.plan.size
    val taskTotal = goal.plan.sumOf { it.tasks.size }
    val taskDone = goal.plan.sumOf { s -> s.tasks.count { it.status == "done" } }
    val leafTotal = goal.plan.sumOf { if (it.tasks.isNotEmpty()) it.tasks.size else 1 }
    val leafDone = goal.plan.sumOf { s ->
        if (s.tasks.isNotEmpty()) s.tasks.count { it.status == "done" }
        else if (s.status == "done") 1 else 0
    }
    val progress = if (leafTotal > 0) leafDone.toFloat() / leafTotal else 0f
    val progressLabel = when {
        stepTotal == 0 -> "等待拆分步骤"
        taskTotal > 0 -> "进度 $leafDone/$leafTotal 项 · 阶段 $stepDone/$stepTotal"
        else -> "进度 $stepDone/$stepTotal 步"
    }
    var expanded by remember(goal.id) { mutableStateOf(false) }
    var collapsedSteps by remember(goal.id) { mutableStateOf(setOf<Int>()) }
    val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(goal.title, style = MaterialTheme.typography.titleSmall)
                    if (goal.detail.isNotBlank()) {
                        Text(goal.detail, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = onArchive) {
                    Icon(Icons.Default.Delete, contentDescription = "归档",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }

            // 进度 + 今日实际落地
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    progressLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                val doneToday = summary.doneSteps + summary.doneTasks
                val todayText = if (doneToday > 0 || summary.evidenceCount > 0) {
                    "今日完成 $doneToday 项 · 证据 ${summary.evidenceCount} 条"
                } else {
                    "今日暂无落地证据"
                }
                Text(
                    todayText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (doneToday > 0 || summary.evidenceCount > 0)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (leafTotal > 0) {
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .background(
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f),
                            RoundedCornerShape(3.dp)
                        )
                ) {
                    if (progress > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.coerceIn(0f, 1f))
                                .height(6.dp)
                                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(3.dp))
                        )
                    }
                }
            }

            // 近 7 天活跃趋势
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "近 7 天活跃",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(10.dp))
                val maxCount = (weekly.maxOrNull() ?: 0).coerceAtLeast(1)
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    weekly.forEachIndexed { idx, count ->
                        val barHeight = if (count == 0) 3.dp else (5 + 13 * count / maxCount).dp
                        Box(
                            modifier = Modifier
                                .width(12.dp)
                                .height(barHeight)
                                .background(
                                    if (count > 0) MaterialTheme.colorScheme.primary.copy(
                                        alpha = if (idx == weekly.lastIndex) 1f else 0.55f
                                    ) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f),
                                    RoundedCornerShape(3.dp)
                                )
                        )
                    }
                }
            }

            // 下一步 / 目标级卡点
            if (goal.nextAction.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "下一步",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        goal.nextAction,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
            if (goal.blocker.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                BlockerRow("卡点：${goal.blocker}")
            }

            if (goal.plan.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                goal.plan.forEachIndexed { idx, step ->
                    val hasTasks = step.tasks.isNotEmpty()
                    val stepTaskDone = step.tasks.count { it.status == "done" }
                    val collapsed = idx in collapsedSteps
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (hasTasks) {
                                        collapsedSteps = if (collapsed) collapsedSteps - idx
                                        else collapsedSteps + idx
                                    } else {
                                        onToggleStep(idx)
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (step.status == "done") Icons.Filled.CheckCircle
                                else Icons.Outlined.CheckCircle,
                                contentDescription = step.status,
                                tint = if (step.status == "done") MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                step.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (step.status == "done") MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            if (hasTasks) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "任务 $stepTaskDone/${step.tasks.size}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (stepTaskDone == step.tasks.size) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else if (step.status == "in_progress") {
                                Spacer(Modifier.width(6.dp))
                                Text("进行中", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            if (hasTasks) {
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (collapsed) "展开" else "收起",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (step.acceptance.isNotBlank()) {
                            Text(
                                "验收：${step.acceptance}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 26.dp, top = 1.dp)
                            )
                        }
                        step.evidence.lastOrNull()?.let { ev ->
                            val countHint = if (step.evidence.size > 1) " · 共${step.evidence.size}条" else ""
                            val refHint = if (ev.ref.isNotBlank()) " · ${ev.ref}" else ""
                            Text(
                                "证据[${ev.kind}]：${ev.summary}$refHint$countHint",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 26.dp, top = 1.dp)
                            )
                        }
                        if (step.blocker.isNotBlank()) {
                            BlockerRow(
                                "卡点：${step.blocker}",
                                modifier = Modifier.padding(start = 26.dp, top = 2.dp)
                            )
                        }
                        if (hasTasks && !collapsed) {
                            step.tasks.forEachIndexed { taskIdx, task ->
                                TaskRow(
                                    task = task,
                                    onToggle = { onToggleTask(idx, taskIdx) }
                                )
                            }
                        }
                    }
                }
            }

            // 时间线（证据/步骤/卡点/计划/备注）
            if (goal.timeline.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                val shown = remember(goal.timeline, expanded) {
                    if (expanded) goal.timeline.takeLast(30).reversed()
                    else goal.timeline.takeLast(3).reversed()
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.06f),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text(
                        "时间线",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    shown.forEach { ev ->
                        Spacer(Modifier.height(4.dp))
                        Column {
                            Text(
                                "${timelineLabel(ev.type)} · ${timeFmt.format(Date(ev.ts * 1000L))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                ev.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    if (goal.timeline.size > 3) {
                        TextButton(
                            onClick = { expanded = !expanded },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(
                                if (expanded) "收起时间线" else "展开全部 ${goal.timeline.size} 条",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskRow(task: GoalViewModel.Task, onToggle: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(start = 26.dp, top = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (task.status == "done") Icons.Filled.CheckCircle else Icons.Outlined.CheckCircle,
                contentDescription = task.status,
                tint = if (task.status == "done") MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                task.text,
                style = MaterialTheme.typography.bodySmall,
                color = if (task.status == "done") MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (task.status == "in_progress") {
                Spacer(Modifier.width(6.dp))
                Text("进行中", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary)
            }
            if (task.due.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    "截止 ${task.due}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        if (task.acceptance.isNotBlank()) {
            Text(
                "验收：${task.acceptance}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 22.dp, top = 1.dp)
            )
        }
        task.evidence.lastOrNull()?.let { ev ->
            val countHint = if (task.evidence.size > 1) " · 共${task.evidence.size}条" else ""
            val refHint = if (ev.ref.isNotBlank()) " · ${ev.ref}" else ""
            Text(
                "证据[${ev.kind}]：${ev.summary}$refHint$countHint",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 22.dp, top = 1.dp)
            )
        }
        if (task.blocker.isNotBlank()) {
            BlockerRow(
                "卡点：${task.blocker}",
                modifier = Modifier.padding(start = 22.dp, top = 2.dp)
            )
        }
    }
}

@Composable
private fun BlockerRow(text: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

private fun timelineLabel(type: String): String = when (type) {
    "evidence" -> "证据"
    "step" -> "步骤"
    "task" -> "任务"
    "blocker" -> "卡点"
    "plan" -> "计划"
    "note" -> "备注"
    "archive" -> "归档"
    "create" -> "创建"
    else -> "事件"
}
