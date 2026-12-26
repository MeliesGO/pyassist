package com.pyassist.ui.logs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.StatusChip
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.LogRepository
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.engine.ErrorLocator
import com.pyassist.ui.common.RunStatusChip
import com.pyassist.ui.common.runStatusLabel
import com.pyassist.ui.common.triggerTypeLabel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import com.pyassist.workflow.WorkflowRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/** 日志页：顶部 Tab 切换「脚本日志 / 工作流日志」；脚本子页（有返回键）保持不变。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(
    onBack: () -> Unit,
    onOpenEditor: (Long, Int?) -> Unit = { _, _ -> },
    viewModel: LogViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val showWorkflows = remember {
        context.getSharedPreferences("pyassist_prefs", android.content.Context.MODE_PRIVATE)
            .getBoolean("show_workflows_tab", true)
    }

    // 仅在 LOG_DETAIL 路由（scriptId > 0）时直接显示脚本日志详情，无 Tab 切换
    if (viewModel.scriptId != null) {
        ScriptLogPage(viewModel = viewModel, showBack = true, onBack = onBack, onOpenEditor = onOpenEditor)
    } else {
        if (showWorkflows) {
            // 一级日志 Tab：脚本日志 / 工作流日志
            var selectedTab by rememberSaveable { mutableIntStateOf(0) }
            Scaffold(
                topBar = {
                    LiquidTopBar(title = "运行日志")
                }
            ) { padding ->
                Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                    // 脚本日志 / 工作流日志 分段切换（项目纪律：TabRow 一律换 LiquidSegmented）
                    LiquidSegmented(
                        options = listOf("脚本日志", "工作流日志"),
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    when (selectedTab) {
                        0 -> ScriptLogPage(viewModel = viewModel, showBack = false, onBack = {}, onOpenEditor = onOpenEditor)
                        1 -> WorkflowLogPage()
                    }
                }
            }
        } else {
            // 隐藏工作流时直接显示脚本日志，无 Tab 切换；
            // 此分支无 Scaffold/顶栏，边到边下需自行避让状态栏
            Box(modifier = Modifier.statusBarsPadding()) {
                ScriptLogPage(viewModel = viewModel, showBack = false, onBack = {}, onOpenEditor = onOpenEditor)
            }
        }
    }
}

// ══════════════════════════════════════════════════════════════
// 脚本日志（原有逻辑不变）
// ══════════════════════════════════════════════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScriptLogPage(
    viewModel: LogViewModel,
    showBack: Boolean,
    onBack: () -> Unit,
    onOpenEditor: (Long, Int?) -> Unit
) {
    val logs by viewModel.logs.collectAsState()
    val names by viewModel.scriptNames.collectAsState()
    val runningName by viewModel.runningScriptName.collectAsState()
    val filterScript by viewModel.filterScriptId.collectAsState()
    val filterStatus by viewModel.filterStatus.collectAsState()
    val filterTrigger by viewModel.filterTrigger.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val stats by viewModel.stats.collectAsState()
    val filterCategory by viewModel.filterCategory.collectAsState()
    val categoryStats by viewModel.categoryStats.collectAsState()
    var detailId by rememberSaveable { mutableStateOf(-1L) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val selectMode = selected.isNotEmpty()

    BackHandler(enabled = selectMode) { selected = emptySet() }

    // 详情独立按 id 订阅（全文 output 不进列表流，点详情才加载）
    val detailLog by androidx.compose.runtime.produceState<com.pyassist.data.db.RunLogEntity?>(null, detailId) {
        if (detailId > 0L) viewModel.observeLog(detailId).collect { value = it }
    }
    // agent 结构化步骤（分类日志 P1：详情页步骤时间线；普通脚本恒空表）
    val detailSteps by androidx.compose.runtime.produceState(emptyList<com.pyassist.data.db.RunStepEntity>(), detailId) {
        if (detailId > 0L) viewModel.observeStepsForLog(detailId).collect { value = it }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 主列表态提升：顶栏 scroll edge 进度源
    val logListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = androidx.compose.ui.platform.LocalContext.current

    if (detailId > 0L) {
        detailLog?.let { log ->
            LogDetailView(
                log = log,
                scriptName = names[log.scriptId] ?: "#${log.scriptId}",
                steps = detailSteps,
                onBack = { detailId = -1L },
                onStop = { viewModel.stop(log.id) },
                onCopyReport = {
                    scope.launch {
                        val report = viewModel.buildReport(log.id)
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(report))
                        android.widget.Toast.makeText(context, "运行报告已复制", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                onOpenEditor = onOpenEditor
            )
        }
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            if (selectMode) {
                LiquidTopBar(
                    title = "已选 ${selected.size} 项",
                    onBack = { selected = emptySet() },
                    actions = {
                        TextButton(onClick = { selected = logs.map { it.id }.toSet() }) { Text("全选") }
                        TextButton(onClick = { confirmDelete = true }) {
                            Text("删除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                )
            } else if (showBack) {
                LiquidTopBar(
                    title = "脚本日志",
                    onBack = onBack,
                    subtitle = runningName?.let { "● 正在运行：$it" },
                    scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(logListState),
                    actions = {
                        if (logs.isNotEmpty()) {
                            TextButton(onClick = { confirmClear = true }) {
                                Text("清空", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                )
            } else {
                // 无返回键的一级页面不显示额外顶栏（外层已有 TabRow）
                if (runningName != null) {
                    Text(
                        "● 正在运行：$runningName",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
            }

            // 搜索栏
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { viewModel.searchQuery.value = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                placeholder = { Text("搜索日志内容…") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        GlassIconButton(onClick = { viewModel.searchQuery.value = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清除",
                                modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            )

            // 统计卡片
            if (stats.total > 0) {
                StatsCard(stats, categoryStats)
            }

            FilterBar(
                names = names,
                triggerTypes = viewModel.triggerTypes.collectAsState().value,
                showScriptFilter = !showBack,
                filterScript = filterScript,
                filterStatus = filterStatus,
                filterTrigger = filterTrigger,
                filterCategory = filterCategory,
                onScriptChange = { viewModel.filterScriptId.value = it },
                onStatusChange = { viewModel.filterStatus.value = it },
                onTriggerChange = { viewModel.filterTrigger.value = it },
                onCategoryChange = { viewModel.filterCategory.value = it }
            )

            if (logs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("还没有运行记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    state = logListState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp,
                        bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance)
                ) {
                    items(logs, key = { it.id }) { log ->
                        LogItem(
                            log = log,
                            scriptName = names[log.scriptId] ?: "#${log.scriptId}",
                            selectMode = selectMode,
                            selected = log.id in selected,
                            onClick = {
                                if (selectMode) {
                                    selected = if (log.id in selected) selected - log.id else selected + log.id
                                } else {
                                    detailId = log.id
                                }
                            },
                            onLongClick = { selected = selected + log.id }
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        GlassDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除日志") },
            text = { Text("确定删除选中的 ${selected.size} 条日志吗？") },
            confirmButton = {
                TextButton(onClick = { viewModel.deleteAll(selected); selected = emptySet(); confirmDelete = false }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } }
        )
    }

    if (confirmClear) {
        GlassDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空日志") },
            text = { Text("确定删除全部 ${logs.size} 条日志吗？此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = { viewModel.clearFiltered(); confirmClear = false }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

// ══════════════════════════════════════════════════════════════
// 工作流日志
// ══════════════════════════════════════════════════════════════

@Composable
private fun WorkflowLogPage(
    viewModel: WorkflowLogViewModel = hiltViewModel()
) {
    val runs by viewModel.runs.collectAsState()
    val workflowNames by viewModel.workflowNames.collectAsState()
    var detailRun by remember { mutableStateOf<WorkflowRunEntity?>(null) }

    if (detailRun != null) {
        WorkflowRunDetailView(
            run = detailRun!!,
            workflowName = workflowNames[detailRun!!.workflowId] ?: "#${detailRun!!.workflowId}",
            onBack = { detailRun = null }
        )
    } else {
        if (runs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有工作流运行记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp,
                        bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance)
            ) {
                items(runs, key = { it.id }) { run ->
                    WorkflowRunItem(
                        run = run,
                        workflowName = workflowNames[run.workflowId] ?: "#${run.workflowId}",
                        onClick = { detailRun = run }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WorkflowRunItem(
    run: WorkflowRunEntity,
    workflowName: String,
    onClick: () -> Unit
) {
    ContentCard(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(workflowName, style = MaterialTheme.typography.titleMedium)
                WorkflowStatusChip(run.status)
            }
            Text(
                "${formatTime(run.startedAt)}  ·  ${formatWfDuration(run)}  ·  ${run.triggerType}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
            if (run.error.isNotEmpty()) {
                Text(
                    run.error.take(100),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkflowRunDetailView(
    run: WorkflowRunEntity,
    workflowName: String,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            LiquidTopBar(
                title = workflowName,
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WorkflowStatusChip(run.status)
                Text(
                    "${formatTime(run.startedAt)}  ·  ${formatWfDuration(run)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.padding(8.dp))

            if (run.error.isNotEmpty()) {
                Text("错误信息", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                Text(
                    run.error,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 4.dp)
                )
                Spacer(modifier = Modifier.padding(8.dp))
            }

            if (run.nodeOutputs.isNotEmpty()) {
                Text("节点输出", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                SelectionContainer {
                    Text(
                        run.nodeOutputs,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkflowStatusChip(status: String) {
    RunStatusChip(status)
}

// ══════════════════════════════════════════════════════════════
// 共用组件（脚本日志原有）
// ══════════════════════════════════════════════════════════════

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogItem(
    log: com.pyassist.data.db.RunLogSummary,
    scriptName: String,
    selectMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    ContentCard(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
        containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selectMode) { Checkbox(checked = selected, onCheckedChange = { onClick() }) }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = if (selectMode) 0.dp else 16.dp, top = 16.dp, bottom = 16.dp, end = 16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(scriptName, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (log.resumeSeg > 0) {
                        // 长任务续跑段标识（checkpoint/续跑协议：首段不打标）
                        StatusChip("续跑·第${log.resumeSeg + 1}段", MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    if (log.errorKind.isNotEmpty()) {
                        ErrorKindChip(log.errorKind)
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    LogStatusChip(log.status)
                }
                Text(
                    "${formatTime(log.startedAt)}  ·  ${formatDuration(log.status, log.startedAt, log.finishedAt)}  ·  ${log.triggerType}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
                val lastLine = log.outputTail.trim().lineSequence().lastOrNull().orEmpty()
                if (lastLine.isNotEmpty()) {
                    Text(
                        lastLine.take(80),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogDetailView(
    log: RunLogEntity,
    scriptName: String,
    steps: List<com.pyassist.data.db.RunStepEntity>,
    onBack: () -> Unit,
    onStop: () -> Unit,
    onCopyReport: () -> Unit,
    onOpenEditor: (Long, Int?) -> Unit
) {
    // traceback 定位：末帧行号（出错点）+ 异常摘要，供「打开脚本」跳错行与摘要行展示
    val errorLine = remember(log.output) { ErrorLocator.lineOf(log.output) }
    val errorSummary = remember(log.output) { ErrorLocator.summaryOf(log.output) }
    val scrollState = rememberScrollState()
    // 贴底跟随：仅当用户已处于底部时，输出追加才自动滚到底；上翻回看不打断，自己滚回底部后恢复跟随
    var stickToBottom by remember { mutableStateOf(true) }
    val stickThreshold = with(LocalDensity.current) { 8.dp.toPx() }
    LaunchedEffect(scrollState) {
        // 只监听 value：追加只会撑大 maxValue、不动 value，避免追加瞬间被误判为"不在底部"
        snapshotFlow { scrollState.value }.collect {
            stickToBottom = scrollState.maxValue - scrollState.value <= stickThreshold
        }
    }
    LaunchedEffect(log.output.length) {
        if (stickToBottom) scrollState.scrollTo(scrollState.maxValue)
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = scriptName,
                onBack = onBack,
                actions = {
                    // 打开脚本：经 editor 路由可选带行号（log 含 traceback 时直接定位出错行）
                    GlassIconButton(onClick = { onOpenEditor(log.scriptId, errorLine) }) {
                        Icon(Icons.Default.Edit,
                            contentDescription = errorLine?.let { "打开脚本（第 $it 行出错）" } ?: "打开脚本",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = onCopyReport) { Text("复制报告") }
                    if (log.status == LogRepository.STATUS_RUNNING) {
                        TextButton(onClick = onStop) {
                            Text("停止", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LogStatusChip(log.status)
                if (log.resumeSeg > 0) Text(
                    "续跑·第${log.resumeSeg + 1}段",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                if (log.errorKind.isNotEmpty()) ErrorKindChip(log.errorKind)
                Text(
                    "${formatTime(log.startedAt)}  ·  ${formatDuration(log.status, log.startedAt, log.finishedAt)}  ·  ${categoryLabel(log.category)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // agent 步骤时间线（分类日志 P1：步骤流比 100KB 文本先看）
            if (steps.isNotEmpty()) {
                StepsTimeline(steps)
            }
            // 错误摘要行：有 traceback 时置顶展示异常一句话，下方等宽堆栈保持可滚动
            if (errorSummary != null) {
                Text(
                    "⚠ $errorSummary",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            SelectionContainer(
                modifier = Modifier.fillMaxSize().padding(top = 12.dp).verticalScroll(scrollState)
            ) {
                Text(
                    log.output.ifEmpty { "（暂无输出）" },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

/** agent 步骤时间线：工具调用（参数摘要）/完成（✓✗）/思考（可折叠）/阶段/回复；步骤耗时=与下一步 ts 差。 */
@Composable
private fun StepsTimeline(steps: List<com.pyassist.data.db.RunStepEntity>) {
    var expanded by remember { mutableStateOf(true) }
    ContentCard(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).clickable { expanded = !expanded }
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("步骤流（${steps.size} 步）", style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f))
                Icon(
                    if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = null, modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                steps.forEachIndexed { i, s ->
                    val dur = if (i + 1 < steps.size) steps[i + 1].ts - s.ts else 0L
                    StepRow(s, dur)
                }
            }
        }
    }
}

@Composable
private fun StepRow(s: com.pyassist.data.db.RunStepEntity, durationMs: Long) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            when (s.ok) {
                1 -> "✓"; 0 -> "✗"; else -> "·"
            },
            color = when (s.ok) {
                1 -> StatusColors.success; 0 -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(16.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                when (s.kind) {
                    "tool_call" -> "调用 ${s.name}"
                    "tool_done" -> s.argsBrief.ifEmpty { "完成 ${s.name}" }
                    "thought" -> "思考：${s.argsBrief.take(80)}"
                    "plan" -> "计划：${s.argsBrief.take(80)}"
                    "stage" -> s.name
                    "say" -> "回复：${s.argsBrief.take(80)}"
                    else -> s.name
                },
                style = MaterialTheme.typography.bodySmall
            )
            if (s.kind == "tool_call" && s.argsBrief.isNotEmpty()) {
                Text(s.argsBrief.take(120), style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (durationMs > 0) {
            Text("%.1fs".format(durationMs / 1000f), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun categoryLabel(c: String): String = when (c) {
    "script" -> "脚本"; "agent" -> "Agent"; "system" -> "系统"
    "external" -> "外部"; "webapp" -> "应用"; "trigger" -> "触发"
    else -> c.ifEmpty { "脚本" }
}

@Composable
private fun LogStatusChip(status: String) {
    RunStatusChip(status)
}

/** 错误类型徽标（分类日志 P1：列表直读失败原因，不用点进去）。 */
@Composable
private fun ErrorKindChip(kind: String) {
    val label = when (kind) {
        "network" -> "网络"; "llm" -> "大模型"; "permission" -> "权限"
        "syntax" -> "语法"; "timeout" -> "超时"; "killed" -> "终止"
        else -> kind
    }
    StatusChip(label, MaterialTheme.colorScheme.error)
}

@Composable
private fun FilterBar(
    names: Map<Long, String>,
    triggerTypes: List<String>,
    showScriptFilter: Boolean,
    filterScript: Long?,
    filterStatus: String?,
    filterTrigger: String?,
    filterCategory: String?,
    onScriptChange: (Long?) -> Unit,
    onStatusChange: (String?) -> Unit,
    onTriggerChange: (String?) -> Unit,
    onCategoryChange: (String?) -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        // 分类（分类日志 P1：先分大类再看细节）
        val catOptions = listOf(
            "script" to "脚本", "agent" to "Agent", "system" to "系统", "external" to "外部"
        )
        FilterDropdown(label = "分类", current = filterCategory?.let { c -> catOptions.firstOrNull { it.first == c }?.second ?: c }, options = catOptions, onSelect = onCategoryChange)
        if (showScriptFilter) {
            // 候选取全量脚本表（不随当前筛选收缩）
            val scriptOptions = names.entries.sortedBy { it.key }.map { it.key to it.value }
            FilterDropdown(label = "脚本", current = filterScript?.let { names[it] ?: "#$it" }, options = scriptOptions, onSelect = onScriptChange)
        }
        // 状态候选固定五态（筛选后候选项不消失）
        val statusOptions = listOf(
            LogRepository.STATUS_RUNNING, LogRepository.STATUS_SUCCESS,
            LogRepository.STATUS_FAILED, LogRepository.STATUS_KILLED, LogRepository.STATUS_TIMEOUT
        ).map { it to statusLabel(it) }
        FilterDropdown(label = "状态", current = filterStatus?.let(::statusLabel), options = statusOptions, onSelect = onStatusChange)
        FilterDropdown(label = "触发", current = filterTrigger?.let(::triggerLabel), options = triggerTypes.map { it to triggerLabel(it) }, onSelect = onTriggerChange)
    }
}

@Composable
private fun <T> FilterDropdown(label: String, current: String?, options: List<Pair<T, String>>, onSelect: (T?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Text("$label: ${current ?: "全部"}", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("全部") }, onClick = { open = false; onSelect(null) })
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onSelect(value) })
            }
        }
    }
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

private fun formatDuration(status: String, startedAt: Long, finishedAt: Long): String {
    if (status == LogRepository.STATUS_RUNNING || finishedAt <= 0L) return "进行中"
    val secs = (finishedAt - startedAt) / 1000
    return if (secs < 60) "${secs}s" else "${secs / 60}m${secs % 60}s"
}

private fun formatWfDuration(run: WorkflowRunEntity): String {
    if (run.status == "RUNNING" || run.finishedAt <= 0L) return "进行中"
    val secs = (run.finishedAt - run.startedAt) / 1000
    return if (secs < 60) "${secs}s" else "${secs / 60}m${secs % 60}s"
}

private fun triggerLabel(type: String): String = triggerTypeLabel(type)

private fun statusLabel(status: String): String = runStatusLabel(status)

/** 日志统计卡片：总运行次数、成功率、平均耗时。 */
@Composable
private fun StatsCard(stats: LogViewModel.LogStats, categoryStats: List<com.pyassist.data.db.CategoryStat> = emptyList()) {
    ContentCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        // 白底奶块清扫：surfaceContainerLow → 纯玻璃
        containerColor = androidx.compose.ui.graphics.Color.Transparent
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // 近 24h 分类聚合（分类日志 P3：一眼看出失败集中在哪类）
            if (categoryStats.isNotEmpty()) {
                Text(
                    "近24h：" + categoryStats.joinToString("  ") { c ->
                        val label = when (c.category) {
                            "script" -> "脚本"; "agent" -> "Agent"; "system" -> "系统"
                            "external" -> "外部"; "webapp" -> "应用"; else -> c.category
                        }
                        "$label${c.total}" + (if (c.failed > 0) "(败${c.failed})" else "")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatItem("总运行", "${stats.total}")
                StatItem("成功", "${stats.success}", StatusColors.success)
                StatItem("失败", "${stats.failed}", StatusColors.danger)
                if (stats.running > 0) {
                    StatItem("运行中", "${stats.running}", MaterialTheme.colorScheme.primary)
                }
            }
            // 成功率进度条
            if (stats.total > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "成功率",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    LinearProgressIndicator(
                        progress = { stats.successRate },
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        color = if (stats.successRate >= 0.8f) StatusColors.success else if (stats.successRate >= 0.5f) StatusColors.warning else StatusColors.danger,
                    )
                    Text(
                        "${(stats.successRate * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // 平均耗时
                if (stats.avgDurationMs > 0) {
                    val avgSecs = stats.avgDurationMs / 1000
                    Text(
                        "平均耗时：${if (avgSecs < 60) "${avgSecs}s" else "${avgSecs / 60}m${avgSecs % 60}s"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StatItem(label: String, value: String, color: Color = Color.Unspecified) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleLarge,
            color = if (color != Color.Unspecified) color else MaterialTheme.colorScheme.onSurface
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
