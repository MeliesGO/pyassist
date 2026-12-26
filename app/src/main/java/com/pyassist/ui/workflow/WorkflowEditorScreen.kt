package com.pyassist.ui.workflow

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.pyassist.ui.theme.GlassModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.coroutineScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.ui.theme.CanvasPalette
import com.pyassist.ui.theme.CanvasTokens
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors

// ──────────────────────── 画布颜色 token ────────────────────────
// 画布/节点/侧栏面板用色一律取自 CanvasTokens.current()（深浅双板，收口在 ui/theme/CanvasTokens.kt），
// 本文件禁止散落 Color(0x..) 字面量；运行状态色（成功/失败等）走 StatusColors。

// ──────────────────────── 数据类型颜色 ────────────────────────
private fun typeColor(type: String, cc: CanvasPalette): Color = when (type) {
    "trigger" -> cc.trigger
    "action" -> cc.action
    "control" -> cc.control
    "data" -> cc.data
    else -> cc.action
}

private fun typeBg(type: String, cc: CanvasPalette): Color = when (type) {
    "trigger" -> cc.triggerBg
    "action" -> cc.actionBg
    "control" -> cc.controlBg
    "data" -> cc.dataBg
    else -> cc.actionBg
}

private fun typeIcon(type: String): String = when (type) {
    "trigger" -> "\u26A1"
    "action" -> "\u2699\uFE0F"
    "control" -> "\uD83D\uDD00"
    "data" -> "\uD83D\uDCCA"
    else -> "\u2699\uFE0F"
}

// ──────────────────────── 画布参数 ────────────────────────
private const val NODE_WIDTH = 180f
private const val NODE_HEADER_HEIGHT = 32f
private const val PORT_ROW_HEIGHT = 24f
private const val NODE_FOOTER_HEIGHT = 20f
private const val PORT_DOT_RADIUS = 6f
private const val GRID_SIZE = 20f
/** 端口圆点中心距节点左右边缘的水平内缩（世界单位）：行内边距 6 + 圆点半径 6。 */
private const val PORT_CENTER_INSET = 12f
/** 端口命中测试半径（世界单位），松手落点距端口中心在此范围内即连线。 */
private const val PORT_HIT_RADIUS = 16f
/** 端口命中盒边长（dp，视觉圆点 12dp 不变）：pointerInput 挂其上，手指易发起连线。 */
private const val PORT_HIT_BOX = 40f
/** 节点拖动抬升高度（世界单位 = dp）：节点渲染位置相对手指上移，松手归位到落点。 */
private const val DRAG_LIFT = 56f

/** 画布主屏幕。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowEditorScreen(
    onBack: () -> Unit,
    onOpenTriggers: () -> Unit = {},
    viewModel: WorkflowEditorViewModel = hiltViewModel()
) {
    val workflow by viewModel.workflow.collectAsState()
    val canvasNodes by viewModel.nodes.collectAsState()
    val canvasEdges by viewModel.edges.collectAsState()
    val selectedNodeId by viewModel.selectedNodeId.collectAsState()
    val nodeDefs by viewModel.nodeDefs.collectAsState()
    val nodeDefList by viewModel.nodeDefList.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val running by viewModel.running.collectAsState()
    val message by viewModel.message.collectAsState()
    val triggers by viewModel.triggers.collectAsState()
    val logLines by viewModel.logLines.collectAsState()
    val showLogPanel by viewModel.showLogPanel.collectAsState()
    val showNodePicker by viewModel.showNodePicker.collectAsState()
    val isDirty by viewModel.isDirty.collectAsState()
    val saveBlocked by viewModel.saveBlocked.collectAsState()
    val latestRun by viewModel.latestRun.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    var showSpecDialog by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    // 返回优先级（统一审计 P3）：节点选择器开着先收 → 日志面板开着先收 → 有选中节点先取消选中 →
    // 否则退出页面（对话框/下拉由系统 dismissOnBackPress 默认处理）
    androidx.activity.compose.BackHandler(
        enabled = showNodePicker || showLogPanel || selectedNodeId != null
    ) {
        when {
            showNodePicker -> viewModel.hideNodePicker()
            showLogPanel -> viewModel.toggleLogPanel()
            else -> viewModel.selectNode(null)
        }
    }

    // 返回链最低优先级（P0 脏标记）：有未保存改动时先弹退出确认；
    // enabled 与上面高优先级状态互斥，不会抢占收面板/取消选中
    androidx.activity.compose.BackHandler(
        enabled = isDirty && !showNodePicker && !showLogPanel && selectedNodeId == null && !showExitConfirm
    ) {
        showExitConfirm = true
    }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    // 删除撤销：删除节点/连线后弹「已删除 X · 撤销」，action 恢复（id 不变、连线重连）
    val lastDeleted by viewModel.lastDeleted.collectAsState()
    LaunchedEffect(lastDeleted) {
        lastDeleted?.let { evt ->
            val result = snackbarHostState.showSnackbar(
                message = "已删除${evt.label}",
                actionLabel = "撤销",
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.restoreDeleted(evt.entry)
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = workflow?.name ?: "编辑工作流",
                // 有未保存改动时先弹退出确认，无脏直接退出
                onBack = { if (isDirty) showExitConfirm = true else onBack() },
                actions = {
                    GlassIconButton(onClick = onOpenTriggers) {
                        Icon(Icons.Default.Notifications, contentDescription = "触发器",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GlassIconButton(onClick = { viewModel.save() }, enabled = !saving && !saveBlocked) {
                        Icon(Icons.Default.Refresh, contentDescription = "保存",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GlassIconButton(onClick = { viewModel.run() }, enabled = !running && !saving && !saveBlocked) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "运行",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 右上角菜单
                    Box {
                        GlassIconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.Menu, contentDescription = "菜单",
                                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        GlassDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("添加节点") },
                                onClick = { menuExpanded = false; viewModel.toggleNodePicker() },
                                leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) }
                            )
                            DropdownMenuItem(
                                text = { Text("查看日志") },
                                onClick = { menuExpanded = false; viewModel.toggleLogPanel() },
                                leadingIcon = { Icon(Icons.Default.List, contentDescription = null) }
                            )
                            DropdownMenuItem(
                                text = { Text("节点开发规范") },
                                onClick = { menuExpanded = false; showSpecDialog = true },
                                leadingIcon = { Icon(Icons.Default.Menu, contentDescription = null) }
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // ─── 画布 ───
            WorkflowCanvas(
                nodes = canvasNodes,
                edges = canvasEdges,
                selectedNodeId = selectedNodeId,
                nodeDefs = nodeDefs,
                onMoveNode = { id, pos -> viewModel.moveNode(id, pos) },
                onSelectNode = { viewModel.selectNode(it) },
                onDeleteNode = { viewModel.deleteNode(it) },
                onAddEdge = { sn, sp, tn, tp -> viewModel.addEdge(sn, sp, tn, tp) },
                onDeleteEdge = { viewModel.deleteEdge(it) },
                onCanvasOffsetChange = { viewModel.setCanvasOffset(it) },
                onZoomChange = { viewModel.setZoom(it) },
                canvasOffset = viewModel.canvasOffset.collectAsState().value,
                zoom = viewModel.zoom.collectAsState().value,
                onDeselect = { viewModel.selectNode(null) },
                modifier = Modifier.fillMaxSize()
            )

            // ─── 底部工具栏 ───
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (saving || running) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                }
                Text(
                    text = "${canvasNodes.size} 节点 · ${canvasEdges.size} 连线",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.weight(1f))
                OutlinedButton(
                    onClick = { viewModel.toggleNodePicker() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("节点", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { viewModel.save() },
                    enabled = !saving && !saveBlocked,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) { Text("保存", fontSize = 12.sp) }
                Button(
                    onClick = { viewModel.run() },
                    enabled = !running && !saving && !saveBlocked,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) { Text("运行", fontSize = 12.sp) }
            }

            // ─── 属性面板（右侧滑出） ───
            AnimatedVisibility(
                visible = selectedNodeId != null,
                enter = slideInHorizontally { it },
                exit = slideOutHorizontally { it },
                modifier = Modifier.align(Alignment.CenterEnd)
            ) {
                val selectedNode = canvasNodes.find { it.id == selectedNodeId }
                if (selectedNode != null) {
                    PropertyPanel(
                        node = selectedNode,
                        nodeDef = nodeDefs[selectedNode.nodeId],
                        edges = canvasEdges,
                        onUpdateConfig = { k, v -> viewModel.updateNodeConfig(selectedNode.id, k, v) },
                        onDelete = { viewModel.deleteNode(selectedNode.id) },
                        onClose = { viewModel.selectNode(null) },
                        modifier = Modifier
                            .width(280.dp)
                            .fillMaxHeight()
                    )
                }
            }

            // ─── 日志面板 ───
            if (showLogPanel) {
                LogPanel(
                    logLines = logLines,
                    latestRun = latestRun,
                    onClear = { viewModel.clearLog() },
                    onClose = { viewModel.toggleLogPanel() },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(200.dp)
                        .padding(start = 12.dp, end = 12.dp, bottom = 60.dp)
                )
            }
        }
    }

    // ─── 节点选择器 Bottom Sheet ───
    if (showNodePicker) {
        NodePickerSheet(
            nodeDefList = nodeDefList,
            onSelect = { def ->
                viewModel.addNode(def.id, Offset(200f, 200f))
                viewModel.hideNodePicker()
            },
            onDismiss = { viewModel.hideNodePicker() }
        )
    }


    // ─── 节点规范弹窗 ───
    if (showSpecDialog) {
        NodeSpecDialog(onDismiss = { showSpecDialog = false })
    }

    // ─── 未保存改动退出确认（P0 脏标记） ───
    if (showExitConfirm) {
        GlassDialog(
            onDismissRequest = { showExitConfirm = false },
            title = { Text("未保存的改动") },
            text = { Text("画布上有未保存的改动，退出将丢失这些改动。") },
            confirmButton = {
                TextButton(onClick = {
                    showExitConfirm = false
                    // 仅保存成功后才真正退出；保存失败/数据损坏被拦截时停留本页并提示
                    viewModel.save(onSaved = onBack)
                }) { Text("保存并退出") }
            },
            dismissButton = {
                TextButton(onClick = { showExitConfirm = false }) { Text("继续编辑") }
                TextButton(onClick = {
                    showExitConfirm = false
                    onBack()
                }) { Text("放弃修改") }
            }
        )
    }
}

// ══════════════════════════════════════════════════════════════
// 画布核心
// ══════════════════════════════════════════════════════════════

@Composable
private fun WorkflowCanvas(
    nodes: List<CanvasNode>,
    edges: List<CanvasEdge>,
    selectedNodeId: String?,
    nodeDefs: Map<Long, NodeDef>,
    onMoveNode: (String, Offset) -> Unit,
    onSelectNode: (String) -> Unit,
    onDeleteNode: (String) -> Unit,
    onAddEdge: (String, String, String, String) -> Unit,
    onDeleteEdge: (String) -> Unit,
    onCanvasOffsetChange: (Offset) -> Unit,
    onZoomChange: (Float) -> Unit,
    canvasOffset: Offset,
    zoom: Float,
    onDeselect: () -> Unit,
    modifier: Modifier
) {
    var canvasSize by remember { mutableStateOf(IntSize(0, 0)) }
    val cc = CanvasTokens.current()
    // 连线拖拽状态
    var connectingFrom by remember { mutableStateOf<PortInfo?>(null) }
    var connectingTo by remember { mutableStateOf(Offset.Zero) }
    // 节点拖拽状态
    var draggingNodeId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }

    // 坐标系约定：1 世界单位 = 1dp（zoom=1 时）；屏幕 px = (世界坐标 - offset) × zoom × density。
    // 位置/尺寸/手势位移全部走这一约定，否则高密度屏上连线会戳进节点身体里。
    val density = LocalDensity.current.density

    // pointerInput 手势块只随 key 重启、会捕获首次组合的值，这里用 rememberUpdatedState
    // 保证手势回调里读到的 nodes/zoom/canvasOffset 永远是最新值
    val currentNodes by rememberUpdatedState(nodes)
    val currentEdges by rememberUpdatedState(edges)
    val currentZoom by rememberUpdatedState(zoom)
    val currentOffset by rememberUpdatedState(canvasOffset)

    /** 世界坐标 → 画布屏幕像素。 */
    fun worldToScreen(p: Offset): Offset {
        val z = currentZoom
        val o = currentOffset
        return Offset((p.x - o.x) * z * density, (p.y - o.y) * z * density)
    }

    /** 节点高度（世界单位）：与 CanvasNodeCard 布局公式保持一致。 */
    fun nodeHeightOf(node: CanvasNode): Float {
        val def = nodeDefs[node.nodeId]
        val maxPorts = maxOf(def?.inputs?.size ?: 0, def?.outputs?.size ?: 0, 1)
        return NODE_HEADER_HEIGHT + maxPorts * PORT_ROW_HEIGHT + NODE_FOOTER_HEIGHT
    }

    /** 端口圆点中心（世界坐标）：输入在左、输出在右，水平内缩 PORT_CENTER_INSET。 */
    fun portCenterWorld(node: CanvasNode, portId: String, isOutput: Boolean): Offset? {
        val def = nodeDefs[node.nodeId] ?: return null
        val idx = (if (isOutput) def.outputs else def.inputs).indexOfFirst { it.id == portId }
        if (idx < 0) return null
        return Offset(
            node.position.x + if (isOutput) NODE_WIDTH - PORT_CENTER_INSET else PORT_CENTER_INSET,
            node.position.y + NODE_HEADER_HEIGHT + idx * PORT_ROW_HEIGHT + PORT_ROW_HEIGHT / 2
        )
    }

    /** 命中测试：画布像素坐标处的端口（排除 excludeNodeId 节点，防止自连）。 */
    fun findPortAt(canvasPos: Offset, excludeNodeId: String?): PortInfo? {
        val hitRadius = PORT_HIT_RADIUS * currentZoom * density
        currentNodes.forEach { n ->
            if (n.id == excludeNodeId) return@forEach
            val def = nodeDefs[n.nodeId] ?: return@forEach
            def.inputs.forEach { p ->
                val c = portCenterWorld(n, p.id, false)?.let { worldToScreen(it) } ?: return@forEach
                if ((canvasPos - c).getDistance() <= hitRadius) return PortInfo(n.id, p.id, false)
            }
            def.outputs.forEach { p ->
                val c = portCenterWorld(n, p.id, true)?.let { worldToScreen(it) } ?: return@forEach
                if ((canvasPos - c).getDistance() <= hitRadius) return PortInfo(n.id, p.id, true)
            }
        }
        return null
    }

    /** 命中测试：画布像素坐标处的节点（lastOrNull = 渲染顺序最上层）。 */
    fun findNodeAt(canvasPos: Offset): CanvasNode? = currentNodes.lastOrNull { n ->
        val tl = worldToScreen(n.position)
        val w = NODE_WIDTH * currentZoom * density
        val h = nodeHeightOf(n) * currentZoom * density
        canvasPos.x in tl.x..(tl.x + w) && canvasPos.y in tl.y..(tl.y + h)
    }

    /**
     * 命中测试：画布像素坐标处的连线（长按删除用）。对每条边的三阶贝塞尔曲线
     * （与下方绘制层同一公式）采样 24 个点，触点距任一采样点小于阈值即命中。
     */
    fun findEdgeAt(canvasPos: Offset): String? {
        val threshold = 14 * currentZoom * density
        currentEdges.forEach { edge ->
            val srcNode = currentNodes.find { it.id == edge.sourceNodeId } ?: return@forEach
            val tgtNode = currentNodes.find { it.id == edge.targetNodeId } ?: return@forEach
            val src = portCenterWorld(srcNode, edge.sourcePortId, true)?.let { worldToScreen(it) } ?: return@forEach
            val tgt = portCenterWorld(tgtNode, edge.targetPortId, false)?.let { worldToScreen(it) } ?: return@forEach
            val dx = kotlin.math.abs(tgt.x - src.x) * 0.4f
            for (i in 0..24) {
                val t = i / 24f
                val u = 1 - t
                val x = u * u * u * src.x + 3 * u * u * t * (src.x + dx) + 3 * u * t * t * (tgt.x - dx) + t * t * t * tgt.x
                val y = u * u * u * src.y + 3 * u * u * t * src.y + 3 * u * t * t * tgt.y + t * t * t * tgt.y
                if ((canvasPos - Offset(x, y)).getDistance() <= threshold) return edge.id
            }
        }
        return null
    }

    // 长按连线待删除的边（弹确认框防误删）
    var edgePendingDelete by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = modifier
            .background(cc.canvasBg)
            .onSizeChanged { canvasSize = it }
            // 平移/缩放手势：用 detectTransformGestures 而非 transformable，因为只有前者
            // 回调里带 centroid（双指中心），缩放要以它为焦点；平移按 屏幕px/(zoom×density) 换算
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoomChange, _ ->
                    val oldZoom = currentZoom
                    val newZoom = (oldZoom * zoomChange).coerceIn(0.3f, 3f)
                    val worldAtCentroid = currentOffset + centroid / (oldZoom * density)
                    var newOffset = worldAtCentroid - centroid / (newZoom * density)
                    newOffset -= pan / (newZoom * density)
                    onZoomChange(newZoom)
                    onCanvasOffsetChange(newOffset)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    // 命中节点时让节点自己的 tap（选中）生效，只在空白处点才取消选中
                    onTap = { pos -> if (findNodeAt(pos) == null) onDeselect() },
                    // 长按连线 → 弹确认框删除（节点区域不响应，防误删）
                    onLongPress = { pos ->
                        if (findNodeAt(pos) == null) {
                            findEdgeAt(pos)?.let { edgePendingDelete = it }
                        }
                    }
                )
            }
    ) {
        // 网格 + 连线层（Canvas 绘制）
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val z = zoom
            // 世界单位（dp）→ 屏幕像素：(world × zoom).dp.toPx() = world × zoom × density
            fun px(worldValue: Float): Float = (worldValue * z).dp.toPx()

            // 绘制网格
            val gridStep = px(GRID_SIZE)
            if (gridStep > 4f) {
                val startX = px(-(canvasOffset.x % GRID_SIZE))
                val startY = px(-(canvasOffset.y % GRID_SIZE))
                var x = startX
                while (x < w) {
                    drawLine(cc.grid, Offset(x, 0f), Offset(x, h), strokeWidth = 0.5f)
                    x += gridStep
                }
                var y = startY
                while (y < h) {
                    drawLine(cc.grid, Offset(0f, y), Offset(w, y), strokeWidth = 0.5f)
                    y += gridStep
                }
            }

            // 绘制连线（端点 = 端口圆点中心，与 PortDot 视觉对齐）
            edges.forEach { edge ->
                val srcNode = nodes.find { it.id == edge.sourceNodeId } ?: return@forEach
                val tgtNode = nodes.find { it.id == edge.targetNodeId } ?: return@forEach
                val src = portCenterWorld(srcNode, edge.sourcePortId, true)?.let { worldToScreen(it) }
                    ?: return@forEach
                val tgt = portCenterWorld(tgtNode, edge.targetPortId, false)?.let { worldToScreen(it) }
                    ?: return@forEach

                val dx = kotlin.math.abs(tgt.x - src.x) * 0.4f
                val path = Path().apply {
                    moveTo(src.x, src.y)
                    cubicTo(src.x + dx, src.y, tgt.x - dx, tgt.y, tgt.x, tgt.y)
                }
                drawPath(path, cc.edge, style = Stroke(width = px(2f)))
            }

            // 绘制临时连线（拖拽中）：起点 = 被拖端口圆点中心，终点 = 当前指针位置
            connectingFrom?.let { from ->
                val srcNode = nodes.find { it.id == from.nodeId } ?: return@let
                val src = portCenterWorld(srcNode, from.portId, from.isOutput)?.let { worldToScreen(it) }
                    ?: return@let

                val dx = kotlin.math.abs(connectingTo.x - src.x) * 0.4f
                val path = Path().apply {
                    moveTo(src.x, src.y)
                    cubicTo(src.x + dx, src.y, connectingTo.x - dx, connectingTo.y, connectingTo.x, connectingTo.y)
                }
                drawPath(path, cc.edgeActive, style = Stroke(width = px(2.5f)))
            }

            // 拖动节点的落点投影：半透明圆角矩形描边画在实际落点（节点本体被抬升到指尖上方）
            draggingNodeId?.let { dragId ->
                currentNodes.find { it.id == dragId }?.let { n ->
                    val tl = worldToScreen(n.position)
                    val nw = NODE_WIDTH * currentZoom * density
                    val nh = nodeHeightOf(n) * currentZoom * density
                    drawRoundRect(
                        color = cc.nodeSelected.copy(alpha = 0.4f),
                        topLeft = tl,
                        size = Size(nw, nh),
                        cornerRadius = CornerRadius(8f * currentZoom * density),
                        style = Stroke(width = 2f * currentZoom * density)
                    )
                }
            }
        }

        // 节点层
        nodes.forEach { node ->
            val def = nodeDefs[node.nodeId]
            CanvasNodeCard(
                node = node,
                def = def,
                isSelected = node.id == selectedNodeId,
                isDragging = node.id == draggingNodeId,
                edges = edges,
                zoom = zoom,
                canvasOffset = canvasOffset,
                onTap = { onSelectNode(node.id) },
                onDragStart = {
                    draggingNodeId = node.id
                    // 记录拖拽起始时的节点位置（读最新值，手势块可能持有旧的组合快照）
                    dragOffset = currentNodes.find { it.id == node.id }?.position ?: node.position
                },
                onDrag = { worldDelta ->
                    if (draggingNodeId == node.id) {
                        // worldDelta 已在 CanvasNodeCard 里换算成世界单位（总位移，非帧增量）
                        onMoveNode(node.id, dragOffset + worldDelta)
                    }
                },
                onDragEnd = { draggingNodeId = null },
                onPortDragStart = { portId, isOutput ->
                    connectingFrom = PortInfo(node.id, portId, isOutput)
                    // 临时连线起点 = 被拖端口的圆点中心（几何计算，与绘制层一致；节点读最新位置）
                    val freshNode = currentNodes.find { it.id == node.id } ?: node
                    connectingTo = portCenterWorld(freshNode, portId, isOutput)?.let { worldToScreen(it) }
                        ?: Offset.Zero
                },
                onPortDrag = { dragAmount ->
                    // dragAmount 是屏幕像素位移，画布层与屏幕同向同尺度，直接累加
                    connectingTo += dragAmount
                },
                onPortDragEnd = {
                    // 松手命中测试：落到对侧端口圆点附近才建边（输出→输入 或 输入→输出）
                    val from = connectingFrom
                    if (from != null) {
                        val target = findPortAt(connectingTo, excludeNodeId = from.nodeId)
                        if (target != null && from.isOutput != target.isOutput) {
                            if (from.isOutput) {
                                onAddEdge(from.nodeId, from.portId, target.nodeId, target.portId)
                            } else {
                                onAddEdge(target.nodeId, target.portId, from.nodeId, from.portId)
                            }
                        }
                    }
                    connectingFrom = null
                },
                onPortDragCancel = { connectingFrom = null }
            )
        }

        // 长按连线的删除确认（防误删）
        edgePendingDelete?.let { edgeId ->
            GlassDialog(
                onDismissRequest = { edgePendingDelete = null },
                title = { Text("删除连线") },
                text = { Text("删除这条节点连线？") },
                confirmButton = {
                    TextButton(onClick = {
                        onDeleteEdge(edgeId)
                        edgePendingDelete = null
                    }) { Text("删除") }
                },
                dismissButton = {
                    TextButton(onClick = { edgePendingDelete = null }) { Text("取消") }
                }
            )
        }
    }
}

/** 端口拖拽信息。 */
private data class PortInfo(val nodeId: String, val portId: String, val isOutput: Boolean)

// ══════════════════════════════════════════════════════════════
// 节点卡片
// ══════════════════════════════════════════════════════════════

@Composable
private fun CanvasNodeCard(
    node: CanvasNode,
    def: NodeDef?,
    isSelected: Boolean,
    isDragging: Boolean,
    edges: List<CanvasEdge>,
    zoom: Float,
    canvasOffset: Offset,
    onTap: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onPortDragStart: (String, Boolean) -> Unit,
    onPortDrag: (Offset) -> Unit,
    onPortDragEnd: () -> Unit,
    onPortDragCancel: () -> Unit
) {
    val inputs = def?.inputs ?: emptyList()
    val outputs = def?.outputs ?: emptyList()
    val nodeHeight = NODE_HEADER_HEIGHT +
        (maxOf(inputs.size, outputs.size).coerceAtLeast(1)) * PORT_ROW_HEIGHT +
        NODE_FOOTER_HEIGHT
    val cc = CanvasTokens.current()
    val borderColor = if (isSelected) cc.nodeSelected else cc.nodeBorder
    // 坐标系约定同 WorkflowCanvas：1 世界单位 = 1dp，位移 px ÷ (zoom × density) 换算
    val density = LocalDensity.current.density
    // pointerInput(node.id) 手势块只随 node.id 重启，用 rememberUpdatedState 保证 zoom 读最新值
    val currentZoom by rememberUpdatedState(zoom)
    val currentDensity by rememberUpdatedState(density)

    /**
     * 40dp 命中盒与相邻端口行（24dp 行高）上下重叠：把按下点相对命中盒中心的像素偏移
     * 换算成世界单位 y，四舍五入到最近的端口行，避免重叠区按到错误的端口。
     */
    fun nearestPortId(rowIndex: Int, pressYPx: Float, ports: List<PortDef>, fallback: String): String {
        if (ports.size <= 1) return fallback
        val boxCenterPx = PORT_HIT_BOX * currentZoom * currentDensity / 2f
        val offWorld = (pressYPx - boxCenterPx) / (currentZoom * currentDensity)
        val idx = (rowIndex + kotlin.math.round(offWorld / PORT_ROW_HEIGHT).toInt())
            .coerceIn(0, ports.size - 1)
        return ports[idx].id
    }

    Box(
        modifier = Modifier
            .offset(
                x = ((node.position.x - canvasOffset.x) * zoom).dp,
                y = ((node.position.y - canvasOffset.y) * zoom).dp
            )
            .width((NODE_WIDTH * zoom).dp)
            .height((nodeHeight * zoom).dp)
            // 拖动时节点相对手指上移（落点逻辑位置不变，松手自然归位；投影标在落点）
            .graphicsLayer { translationY = if (isDragging) -DRAG_LIFT * zoom * density else 0f }
            .clip(RoundedCornerShape((8 * zoom).dp))
            .border((2 * zoom).dp, borderColor, RoundedCornerShape((8 * zoom).dp))
            .background(cc.nodeBg)
            // 手势：按下→移动=拖拽节点，按下→松开(无移动)=点击选中
            .pointerInput(node.id) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var isDrag = false
                        val startPos = down.position
                        drag(down.id) { change ->
                            val totalDelta = change.position - startPos
                            if (!isDrag && (kotlin.math.abs(totalDelta.x) > 3f || kotlin.math.abs(totalDelta.y) > 3f)) {
                                isDrag = true
                                onDragStart()
                            }
                            if (isDrag) {
                                change.consume()
                                // totalDelta 是按下以来的总位移（屏幕 px），÷ (zoom × density) 得世界单位位移
                                onDrag(totalDelta / (currentZoom * density))
                            }
                        }
                        if (!isDrag) {
                            onTap()
                        } else {
                            onDragEnd()
                        }
                    }
                }
            }
    ) {
        Column {
            // 头部
            val headerColor = typeColor(node.type, cc)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height((NODE_HEADER_HEIGHT * zoom).dp)
                    .background(headerColor.copy(alpha = 0.2f))
                    .padding(horizontal = (8 * zoom).dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = typeIcon(node.type),
                        fontSize = (11 * zoom).sp
                    )
                    Spacer(modifier = Modifier.width((4 * zoom).dp))
                    Text(
                        text = def?.name ?: "节点 #${node.nodeId}",
                        color = cc.nodeTitle,
                        fontSize = (11 * zoom).sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 端口行
            val maxPorts = maxOf(inputs.size, outputs.size, 1)
            for (i in 0 until maxPorts) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((PORT_ROW_HEIGHT * zoom).dp)
                        .padding(horizontal = (6 * zoom).dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 输入端口
                    if (i < inputs.size) {
                        val port = inputs[i]
                        val connected = edges.any { it.targetNodeId == node.id && it.targetPortId == port.id }
                        PortDot(
                            connected = connected,
                            zoom = zoom,
                            modifier = Modifier.pointerInput(node.id, port.id, "in") {
                                detectDragGestures(
                                    onDragStart = { down ->
                                        onPortDragStart(nearestPortId(i, down.y, inputs, port.id), false)
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        onPortDrag(dragAmount)
                                    },
                                    onDragEnd = { onPortDragEnd() },
                                    onDragCancel = { onPortDragCancel() }
                                )
                            }
                        )
                        Spacer(modifier = Modifier.width((4 * zoom).dp))
                        Text(
                            text = port.label,
                            fontSize = (9 * zoom).sp,
                            color = cc.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    // 输出端口
                    if (i < outputs.size) {
                        val port = outputs[i]
                        val connected = edges.any { it.sourceNodeId == node.id && it.sourcePortId == port.id }
                        Text(
                            text = port.label,
                            fontSize = (9 * zoom).sp,
                            color = cc.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width((4 * zoom).dp))
                        PortDot(
                            connected = connected,
                            zoom = zoom,
                            modifier = Modifier.pointerInput(node.id, port.id, "out") {
                                detectDragGestures(
                                    onDragStart = { down ->
                                        onPortDragStart(nearestPortId(i, down.y, outputs, port.id), true)
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        onPortDrag(dragAmount)
                                    },
                                    onDragEnd = { onPortDragEnd() },
                                    onDragCancel = { onPortDragCancel() }
                                )
                            }
                        )
                    }
                }
            }

            // 底部
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height((NODE_FOOTER_HEIGHT * zoom).dp)
                    .padding(horizontal = (8 * zoom).dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = def?.category ?: "",
                    fontSize = (8 * zoom).sp,
                    color = cc.textMuted
                )
            }
        }
    }
}

/** 端口圆点：视觉 12dp 不变，pointerInput 改挂在 40dp 透明命中盒上（手指易点）。 */
@Composable
private fun PortDot(connected: Boolean, zoom: Float, modifier: Modifier = Modifier) {
    val cc = CanvasTokens.current()
    Box(
        modifier = modifier.size((PORT_HIT_BOX * zoom).dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size((PORT_DOT_RADIUS * 2 * zoom).dp)
                .clip(CircleShape)
                .background(if (connected) cc.portConnected else cc.port)
        )
    }
}

// ══════════════════════════════════════════════════════════════
// 属性面板
// ══════════════════════════════════════════════════════════════

@Composable
private fun PropertyPanel(
    node: CanvasNode,
    nodeDef: NodeDef?,
    edges: List<CanvasEdge>,
    onUpdateConfig: (String, String) -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier
) {
    val cc = CanvasTokens.current()
    Surface(
        modifier = modifier,
        color = cc.panelBg,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 头部
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = nodeDef?.name ?: node.id,
                    style = MaterialTheme.typography.titleSmall,
                    color = cc.nodeSelected,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onClose, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = cc.textSecondary, modifier = Modifier.size(16.dp))
                }
            }

            HorizontalDivider()

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 节点信息
                InfoRow("ID", node.id)
                InfoRow("类型", node.type)
                if (nodeDef?.description?.isNotEmpty() == true) {
                    InfoRow("描述", nodeDef.description)
                }

                // 端口信息
                if (nodeDef != null && (nodeDef.inputs.isNotEmpty() || nodeDef.outputs.isNotEmpty())) {
                    Text("端口", style = MaterialTheme.typography.labelSmall, color = cc.sectionTitle)
                    nodeDef.inputs.forEach { port ->
                        val connected = edges.any { it.targetNodeId == node.id && it.targetPortId == port.id }
                        InfoRow("\u2190 ${port.label}", "${port.type}${if (port.required) " *" else ""}${if (connected) " \u2713" else ""}")
                    }
                    nodeDef.outputs.forEach { port ->
                        val connected = edges.any { it.sourceNodeId == node.id && it.sourcePortId == port.id }
                        InfoRow("\u2192 ${port.label}", "${port.type}${if (connected) " \u2713" else ""}")
                    }
                }

                // 配置字段
                val fields = nodeDef?.configFields ?: emptyList()
                if (fields.isNotEmpty()) {
                    Text("配置", style = MaterialTheme.typography.labelSmall, color = cc.sectionTitle)
                    fields.forEach { field ->
                        val value = node.config[field.key] ?: field.default
                        ConfigFieldEditor(field, value) { newValue ->
                            onUpdateConfig(field.key, newValue)
                        }
                    }
                }
            }

            HorizontalDivider()

            // 删除按钮
            Button(
                onClick = onDelete,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = cc.danger)
            ) {
                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("删除节点", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val cc = CanvasTokens.current()
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = cc.textSecondary,
            modifier = Modifier.width(60.dp)
        )
        Text(
            text = value,
            fontSize = 11.sp,
            color = cc.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ConfigFieldEditor(field: ConfigField, value: String, onChange: (String) -> Unit) {
    val cc = CanvasTokens.current()
    Column {
        Text(
            text = field.label + if (field.required) " *" else "",
            fontSize = 10.sp,
            color = cc.textSecondary
        )
        Spacer(modifier = Modifier.height(2.dp))
        when (field.type) {
            "select" -> {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    field.options.forEach { option ->
                        FilterChip(
                            selected = value == option,
                            onClick = { onChange(option) },
                            label = { Text(option, fontSize = 10.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }
            }
            "boolean" -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(
                        checked = value == "true",
                        onCheckedChange = { onChange(if (it) "true" else "false") }
                    )
                    Text(field.label, fontSize = 11.sp, color = cc.textPrimary)
                }
            }
            "code" -> {
                OutlinedTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    ),
                    maxLines = 5
                )
            }
            "number" -> {
                OutlinedTextField(
                    value = value,
                    onValueChange = { onChange(it.filter { c -> c.isDigit() || c == '.' || c == '-' }) },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    singleLine = true
                )
            }
            else -> {
                OutlinedTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    singleLine = true
                )
            }
        }
    }
}

@Composable
private fun HorizontalDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

// ══════════════════════════════════════════════════════════════
// 节点选择器
// ══════════════════════════════════════════════════════════════

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun NodePickerSheet(
    nodeDefList: List<NodeDef>,
    onSelect: (NodeDef) -> Unit,
    onDismiss: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    val cc = CanvasTokens.current()

    val categories = remember(nodeDefList) {
        nodeDefList.map { it.category }.distinct().sorted()
    }

    val filtered = remember(nodeDefList, searchQuery, selectedCategory) {
        nodeDefList.filter { def ->
            (selectedCategory == null || def.category == selectedCategory) &&
                (searchQuery.isEmpty() || def.name.contains(searchQuery, ignoreCase = true) ||
                    def.description.contains(searchQuery, ignoreCase = true))
        }
    }

    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Text(
                "添加节点",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = cc.textPrimary
            )
            Spacer(modifier = Modifier.height(12.dp))

            // 搜索框
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索节点...", fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(8.dp))

            // 分类 Chips
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { selectedCategory = null },
                    label = { Text("全部", fontSize = 11.sp) },
                    modifier = Modifier.height(28.dp)
                )
                categories.forEach { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                        label = { Text(cat, fontSize = 11.sp) },
                        modifier = Modifier.height(28.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            // 节点列表
            LazyColumn(
                modifier = Modifier.heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filtered, key = { it.id }) { def ->
                    NodePickerItem(def = def, onClick = { onSelect(def) })
                }
                if (filtered.isEmpty()) {
                    item {
                        Text(
                            "没有匹配的节点",
                            style = MaterialTheme.typography.bodySmall,
                            color = cc.textMuted,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun NodePickerItem(def: NodeDef, onClick: () -> Unit) {
    val cc = CanvasTokens.current()
    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        containerColor = typeBg(def.nodeType, cc).copy(alpha = 0.5f)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(typeColor(def.nodeType, cc).copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Text(typeIcon(def.nodeType), fontSize = 14.sp)
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    def.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = cc.textPrimary
                )
                if (def.description.isNotEmpty()) {
                    Text(
                        def.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = cc.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                "${def.inputs.size}\u2193 ${def.outputs.size}\u2191",
                fontSize = 10.sp,
                color = cc.textMuted
            )
        }
    }
}

// ══════════════════════════════════════════════════════════════
// 日志面板
// ══════════════════════════════════════════════════════════════

@Composable
private fun LogPanel(
    logLines: List<String>,
    latestRun: WorkflowRunEntity?,
    onClear: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier
) {
    // 执行日志控制台：语义深色区（跟随主题），错误/成功走语义色
    Surface(
        modifier = modifier.clip(RoundedCornerShape(8.dp)),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("执行日志", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text("清空", fontSize = 11.sp)
                }
                IconButton(onClick = onClose, modifier = Modifier.size(20.dp)) {
                    Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                }
            }
            // 最近运行状态回显：数据源 Room workflow_runs（latestRun），运行中 → 终态实时刷新
            latestRun?.let { run ->
                val statusText = when (run.status) {
                    "RUNNING" -> "运行中 #${run.id} …"
                    "SUCCESS" -> "✓ 运行成功 #${run.id}（耗时 ${"%.1f".format((run.finishedAt - run.startedAt) / 1000f)}s）"
                    "FAILED" -> "✗ 运行失败 #${run.id}"
                    "KILLED" -> "✗ 运行被终止 #${run.id}"
                    "TIMEOUT" -> "✗ 运行超时 #${run.id}"
                    else -> "运行结束 #${run.id}（${run.status}）"
                }
                val statusColor = when (run.status) {
                    "RUNNING" -> MaterialTheme.colorScheme.primary
                    "SUCCESS" -> StatusColors.success
                    else -> MaterialTheme.colorScheme.error
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (run.status == "RUNNING") {
                            CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = statusText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = statusColor
                        )
                    }
                    // 失败醒目给出错误信息；有节点输出时展示输出尾部
                    if (run.status != "RUNNING" && run.error.isNotEmpty()) {
                        Text(
                            text = run.error.take(200),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (run.status != "RUNNING" && run.nodeOutputs.isNotBlank() && run.nodeOutputs != "{}") {
                        Text(
                            text = "输出: ${if (run.nodeOutputs.length > 200) "…" + run.nodeOutputs.takeLast(200) else run.nodeOutputs}",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                HorizontalDivider()
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                items(logLines) { line ->
                    Text(
                        text = line,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (line.contains("ERR") || line.contains("失败")) MaterialTheme.colorScheme.error
                        else if (line.contains("成功") || line.contains("SUCCESS")) StatusColors.success
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 1.dp)
                    )
                }
            }
        }
    }
}

// ══════════════════════════════════════════════════════════════
// 节点规范弹窗
// ══════════════════════════════════════════════════════════════

@Composable
private fun NodeSpecDialog(onDismiss: () -> Unit) {
    val runFuncCode = "def run(inputs: dict, config: dict, ctx) -> dict:\n" +
        "    # inputs: 上游连线传入的数据\n" +
        "    # config: 用户在属性面板填写的配置\n" +
        "    # ctx:    运行时上下文\n" +
        "    # 返回:   输出字典（key 与输出端口 id 对应）\n" +
        "    value = inputs.get(\"input\", \"\")\n" +
        "    return {\"result\": value}"

    val manifestCode = "{\n" +
        "  \"id\": \"node_xxx\",\n" +
        "  \"name\": \"显示名\",\n" +
        "  \"category\": \"分类\",\n" +
        "  \"nodeType\": \"action\",\n" +
        "  \"ports\": {\n" +
        "    \"inputs\": [\n" +
        "      {\"id\": \"city\", \"label\": \"城市\", \"type\": \"string\", \"required\": true}\n" +
        "    ],\n" +
        "    \"outputs\": [\n" +
        "      {\"id\": \"temperature\", \"label\": \"温度\", \"type\": \"float\"}\n" +
        "    ]\n" +
        "  },\n" +
        "  \"config\": {\n" +
        "    \"fields\": [\n" +
        "      {\"key\": \"timeout\", \"label\": \"超时\", \"type\": \"number\", \"default\": \"10\"}\n" +
        "    ]\n" +
        "  }\n" +
        "}"

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("节点开发规范") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("每个节点是一个 Python 脚本，必须导出 run 函数：", style = MaterialTheme.typography.bodySmall)
                Text(
                    runFuncCode,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .padding(8.dp)
                )

                Text("manifest JSON 结构：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text(
                    manifestCode,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .padding(8.dp)
                )

                Text("字段类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("text / number / select / boolean / code", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("节点类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("action / trigger / control / data", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("端口类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("string / int / float / boolean / dict / list / any", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("ctx 上下文方法：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("ctx.log(msg) - 输出日志", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.get_var(key) - 读变量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.set_var(key, val) - 写变量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.node_outputs[node_id] - 读其他节点输出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    )
}
