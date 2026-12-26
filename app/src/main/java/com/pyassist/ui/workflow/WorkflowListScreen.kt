package com.pyassist.ui.workflow

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.ui.common.RunStatusChip
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.EmptyState
import com.pyassist.ui.theme.GlassTextField
import com.kyant.backdrop.backdrops.layerBackdrop
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.LiquidTopBar

/** 工作流列表页（自动化宿主子段：顶栏身份「自动化」+ 内容首行分段控件，切段不跳页）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowListScreen(
    onOpenEditor: (Long) -> Unit,
    segments: List<String>? = null,   // 自动化宿主分段（总览｜脚本｜工作流）：非 null 时页内渲染同款分段控件
    selectedSegment: String? = null,
    onSelectSegment: ((String) -> Unit)? = null,
    viewModel: WorkflowListViewModel = hiltViewModel()
) {
    val workflows by viewModel.workflows.collectAsState()
    val allRuns by viewModel.allRuns.collectAsState()
    val message by viewModel.message.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    // 主列表态提升：顶栏 scroll edge 进度源
    val wfListState = androidx.compose.foundation.lazy.rememberLazyListState()
    // 页内录制层（与脚本页同款）：只录主列表，顶栏 ⇄ 钮/FAB 在层外采它获得真折射（不构成自引用；
    // 不 provide 回 LocalLiquidGlassBackdrop——嵌套层重注入事故教训）
    val pageBackdrop = com.kyant.backdrop.backdrops.rememberLayerBackdrop()

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "自动化",
                scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(wfListState),
                backdrop = pageBackdrop
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        if (workflows.isEmpty()) {
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                com.pyassist.ui.automation.AutomationSegmentHeader(
                    segments = segments,
                    selectedSegment = selectedSegment,
                    onSelectSegment = onSelectSegment,
                    horizontalPadding = 16.dp
                )
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    EmptyState(
                        icon = Icons.Default.PlayArrow,
                        title = "暂无工作流",
                        hint = "点击右下角 + 创建第一个工作流"
                    )
                }
            }
        } else {
            // iOS 式布局：列表全高延伸到顶栏背后（顶栏高度 = contentPadding top），
            // 滚动时工作流卡透过栏体渐变透出/被延伸带柔和吞没；底部避让维持原值
            LazyColumn(
                state = wfListState,
                modifier = Modifier
                    .fillMaxSize()
                    .bottomBarScrollSink()
                    .layerBackdrop(pageBackdrop),
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp,
                    top = padding.calculateTopPadding() + 16.dp,
                    bottom = 16.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (segments != null && onSelectSegment != null) {
                    item(key = "automation_seg") {
                        com.pyassist.ui.automation.AutomationSegmentHeader(
                            segments = segments,
                            selectedSegment = selectedSegment,
                            onSelectSegment = onSelectSegment
                        )
                    }
                }
                items(workflows, key = { it.id }) { workflow ->
                    val lastRun = allRuns.firstOrNull { it.workflowId == workflow.id }
                    WorkflowCard(
                        workflow = workflow,
                        lastRun = lastRun,
                        onToggle = { viewModel.toggleEnabled(workflow.id, !workflow.enabled) },
                        onRun = { viewModel.runWorkflow(workflow.id) },
                        onEdit = { onOpenEditor(workflow.id) },
                        onDelete = { viewModel.deleteWorkflow(workflow.id) }
                    )
                }
            }
        }
    }
        // FAB 浮层（液态玻璃材质，与脚本页同款）：采页内列表录制层（与顶栏按钮同层，FAB 在层外 overlay）；自动化一级 Tab 内嵌，避让浮动底栏
        com.pyassist.ui.theme.LiquidGlassFab(
            text = "新建工作流",
            onClick = { showCreateDialog = true },
            icon = Icons.Default.Add,
            backdrop = pageBackdrop,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = com.pyassist.ui.theme.LiquidTabBarClearance)
        )
    }  // 外层 Box end

    if (showCreateDialog) {
        CreateWorkflowDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name, desc, useTemplate ->
                if (useTemplate) viewModel.createWechatVoiceTemplate(name, desc)
                else viewModel.createWorkflow(name, desc)
                showCreateDialog = false
            }
        )
    }
}

@Composable
private fun WorkflowCard(
    workflow: WorkflowEntity,
    lastRun: WorkflowRunEntity?,
    onToggle: () -> Unit,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    ContentCard(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = workflow.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (workflow.description.isNotEmpty()) {
                        Text(
                            text = workflow.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(checked = workflow.enabled, onCheckedChange = { onToggle() })
            }

            lastRun?.let { run ->
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "最近运行",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    RunStatusChip(run.status)
                }
                if (run.error.isNotEmpty()) {
                    Text(
                        text = run.error.take(100),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row {
                IconButton(onClick = onRun) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "运行")
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = { showDeleteConfirm = true }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    if (showDeleteConfirm) {
        GlassDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除工作流") },
            text = { Text("确定删除「${workflow.name}」？此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete()
                    showDeleteConfirm = false
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CreateWorkflowDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, description: String, useWechatVoiceTemplate: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var useTemplate by remember { mutableStateOf(false) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建工作流") },
        text = {
            Column {
                GlassTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "名称",
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                GlassTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    placeholder = "描述（可选）",
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { useTemplate = false }
                ) {
                    RadioButton(selected = !useTemplate, onClick = { useTemplate = false })
                    Text("空白工作流", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            useTemplate = true
                            if (name.isBlank()) name = "微信语音播报"
                            if (desc.isBlank()) desc = "蓝牙耳机连接时，微信通知自动语音播报"
                        }
                ) {
                    RadioButton(
                        selected = useTemplate,
                        onClick = {
                            useTemplate = true
                            if (name.isBlank()) name = "微信语音播报"
                            if (desc.isBlank()) desc = "蓝牙耳机连接时，微信通知自动语音播报"
                        }
                    )
                    Column {
                        Text("微信语音播报（模板）", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "自带播报图 + 微信通知触发 + 蓝牙耳机连接条件",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onCreate(name, desc, useTemplate) },
                enabled = name.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
