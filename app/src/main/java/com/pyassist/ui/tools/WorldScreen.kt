package com.pyassist.ui.tools

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.WorldModel
import com.pyassist.data.WorldModel.Entity
import com.pyassist.data.WorldModel.Graph
import com.pyassist.ui.theme.CanvasTokens
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.EmptyState
import com.pyassist.ui.theme.GlassChip
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.HeroCard
import com.pyassist.ui.theme.LeadingIconBadge
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusChip
import com.pyassist.ui.theme.topBarScrollProgress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 世界模型页（空间·足迹）：设备感知心智实体层的可视化——概览（构成/Top/活跃趋势）+
 * 实体目录（检索/分段）+ 社交共现弦图 + 屏内实体详情（状态/提及时间线/重命名锚定）。
 * 直读 world.db（WorldViewModel），内容层编辑式平面，弦图走 CanvasTokens 画布调色板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorldScreen(
    onBack: () -> Unit,
    viewModel: WorldViewModel = hiltViewModel()
) {
    val entities by viewModel.entities.collectAsState()
    val counts by viewModel.counts.collectAsState()
    val tops by viewModel.tops.collectAsState()
    val trend by viewModel.trend.collectAsState()
    val graph by viewModel.graph.collectAsState()
    val detail by viewModel.detail.collectAsState()
    val loaded by viewModel.loaded.collectAsState()
    val query by viewModel.query.collectAsState()

    var tab by rememberSaveable { mutableStateOf(0) }   // 0=概览 1=实体 2=关系
    var renameTarget by remember { mutableStateOf<Entity?>(null) }
    val scroll = rememberScrollState()
    val progress = topBarScrollProgress(scroll)
    val context = androidx.compose.ui.platform.LocalContext.current

    BackHandler(enabled = detail != null) { viewModel.closeDetail() }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = detail?.let { viewModel.display(it.entity) } ?: "世界模型",
                subtitle = detail?.let { WorldModel.typeLabel(it.entity.type) },
                onBack = { if (detail != null) viewModel.closeDetail() else onBack() },
                scrollProgress = if (detail != null) 0f else progress,
                actions = {
                    if (detail != null) {
                        GlassIconButton(onClick = { renameTarget = detail!!.entity }) {
                            Icon(
                                Icons.Default.Edit, contentDescription = "重命名",
                                tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (detail != null) {
                DetailPane(
                    detail = detail!!,
                    display = { viewModel.display(it) },
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                )
            } else {
                LiquidSegmented(
                    options = listOf("概览", "实体", "关系"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
                Spacer(Modifier.height(10.dp))
                if (!loaded) {
                    EmptyState(Icons.Default.Search, "正在读取世界模型…", modifier = Modifier.fillMaxWidth())
                } else when (tab) {
                    0 -> OverviewPane(
                        entities = entities, counts = counts, tops = tops, trend = trend,
                        display = { viewModel.display(it) },
                        onOpenDetail = { viewModel.openDetail(it) },
                        modifier = Modifier.fillMaxSize().verticalScroll(scroll)
                            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                    )
                    1 -> DirectoryPane(
                        entities = entities, query = query, onQuery = { viewModel.query.value = it },
                        display = { viewModel.display(it) },
                        onOpenDetail = { viewModel.openDetail(it) },
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                    )
                    else -> GraphPane(
                        graph = graph,
                        onOpenDetail = { viewModel.openDetail(it) },
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                    )
                }
            }
        }
    }

    renameTarget?.let { target ->
        RenameDialog(
            entity = target,
            currentName = viewModel.display(target),
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                viewModel.rename(target.id, newName) { ok, msg ->
                    renameTarget = null
                    if (!ok) android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

// ─── 概览 ───

@Composable
private fun OverviewPane(
    entities: List<Entity>,
    counts: List<Pair<String, Int>>,
    tops: List<Pair<String, List<Entity>>>,
    trend: List<Pair<Long, Int>>,
    display: (Entity) -> String,
    onOpenDetail: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val totalMentions = trend.sumOf { it.second }
        HeroCard(modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)) {
            Text(
                "世界实体", style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.4.sp),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "${entities.size}", style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "近 ${WorldViewModel.TREND_DAYS} 天 $totalMentions 次提及 · 会话/人物/组织/应用/地点",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        ContentSectionHeader("实体构成")
        ContentSection(modifier = Modifier.fillMaxWidth()) {
            val max = (counts.maxOfOrNull { it.second } ?: 1).coerceAtLeast(1)
            counts.forEachIndexed { i, (type, n) ->
                if (i > 0) ContentSectionDivider()
                ContentSectionRow {
                    LeadingIconBadge(icon = typeIcon(type), tint = typeTint(type))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                WorldModel.typeLabel(type), style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "$n", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(
                            Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        ) {
                            Box(
                                Modifier.fillMaxWidth(n.toFloat() / max).height(4.dp)
                                    .clip(RoundedCornerShape(2.dp)).background(typeTint(type))
                            )
                        }
                    }
                }
            }
        }

        ContentSectionHeader("近 ${WorldViewModel.TREND_DAYS} 天活跃")
        ContentSection(modifier = Modifier.fillMaxWidth()) {
            TrendBars(trend, Modifier.fillMaxWidth().padding(vertical = 12.dp))
        }

        tops.forEach { (type, rows) ->
            ContentSectionHeader(WorldModel.typeLabel(type) + " Top")
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                rows.forEachIndexed { i, e ->
                    if (i > 0) ContentSectionDivider()
                    EntityRow(e, display, onOpenDetail)
                }
            }
        }
    }
}

@Composable
private fun TrendBars(trend: List<Pair<Long, Int>>, modifier: Modifier = Modifier) {
    val max = (trend.maxOfOrNull { it.second } ?: 1).coerceAtLeast(1)
    val fmt = remember { SimpleDateFormat("M/d", Locale.getDefault()) }
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().height(72.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            trend.forEach { (_, n) ->
                val frac = n.toFloat() / max
                Box(
                    Modifier.weight(1f).fillMaxHeight(if (frac > 0f) frac.coerceAtLeast(0.04f) else 0.02f)
                        .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                        .background(
                            if (n > 0) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f + 0.45f * frac)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                trend.firstOrNull()?.let { fmt.format(Date(it.first)) } ?: "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                trend.lastOrNull()?.let { fmt.format(Date(it.first)) } ?: "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ─── 实体目录 ───

@Composable
private fun DirectoryPane(
    entities: List<Entity>,
    query: String,
    onQuery: (String) -> Unit,
    display: (Entity) -> String,
    onOpenDetail: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        GlassTextField(
            value = query, onValueChange = onQuery,
            placeholder = "检索名称/别名…",
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
        )
        val filtered = WorldModel.search(entities, query)
        val groups = WorldModel.groupByType(filtered)
        if (groups.isEmpty()) {
            EmptyState(
                Icons.Default.Search, if (query.isBlank()) "世界模型为空" else "无匹配实体",
                if (query.isBlank()) "agent 感知积累后这里会出现会话/人物/地点等实体" else "换个关键词试试",
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            groups.forEach { (type, rows) ->
                ContentSectionHeader("${WorldModel.typeLabel(type)} · ${rows.size}")
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    rows.forEachIndexed { i, e ->
                        if (i > 0) ContentSectionDivider()
                        EntityRow(e, display, onOpenDetail)
                    }
                }
            }
        }
    }
}

@Composable
private fun EntityRow(e: Entity, display: (Entity) -> String, onOpenDetail: (String) -> Unit) {
    val (unit, value) = WorldModel.primaryMetric(e)
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    ContentSectionRow(onClick = { onOpenDetail(e.id) }) {
        LeadingIconBadge(icon = typeIcon(e.type), tint = typeTint(e.type))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                display(e), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                "$value $unit · 最近 ${fmt.format(Date(e.lastSeen))}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

// ─── 社交共现弦图 ───

@Composable
private fun GraphPane(
    graph: Graph,
    onOpenDetail: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ContentSectionHeader("社交共现关系")
        Text(
            "边 = 同一事件里共现的次数（谁在哪个会话发言）；点节点看详情。仅会话/人物/组织。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        if (graph.nodes.isEmpty()) {
            EmptyState(
                Icons.Default.Person, "暂无共现关系",
                "社交实体在同一事件里共同出现后会在这里连成关系图",
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            ChordGraph(graph, onOpenDetail, Modifier.fillMaxWidth().aspectRatio(1f))
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorldModel.SOCIAL_TYPES.toList().sortedBy { WorldModel.TYPE_ORDER.indexOf(it) }.forEach { type ->
                    StatusChip(WorldModel.typeLabel(type), typeTint(type))
                }
            }
        }
    }
}

@Composable
private fun ChordGraph(graph: Graph, onTapNode: (String) -> Unit, modifier: Modifier = Modifier) {
    val pal = CanvasTokens.current()
    val density = LocalDensity.current
    val typeColor = mapOf(
        WorldModel.TYPE_CONVERSATION to pal.action,
        WorldModel.TYPE_PERSON to pal.control,
        WorldModel.TYPE_ORG to pal.trigger
    )
    BoxWithConstraints(modifier = modifier.background(pal.canvasBg, RoundedCornerShape(12.dp))) {
        val side = maxWidth
        val cx = with(density) { (side / 2).toPx() }
        val radius = with(density) { (side / 2 - 40.dp).toPx() }
        val centers = remember(graph, side) {
            graph.nodes.associate { it.id to Offset(cx + it.x * radius, cx + it.y * radius) }
        }
        val labelPaint = remember(pal) {
            android.graphics.Paint().apply {
                color = pal.textPrimary.toArgb()
                textSize = with(density) { 11.sp.toPx() }
                isAntiAlias = true
                textAlign = android.graphics.Paint.Align.CENTER
            }
        }
        Canvas(
            modifier = Modifier.fillMaxSize().pointerInput(graph, centers) {
                detectTapGestures { off ->
                    val hit = centers.entries.minByOrNull { (it.value - off).getDistance() }
                    if (hit != null && (hit.value - off).getDistance() < 30.dp.toPx()) onTapNode(hit.key)
                }
            }
        ) {
            val maxW = (graph.edges.maxOfOrNull { it.weight } ?: 1).coerceAtLeast(1)
            graph.edges.forEach { e ->
                val a = centers[e.a] ?: return@forEach
                val b = centers[e.b] ?: return@forEach
                val w = e.weight.toFloat() / maxW
                drawLine(
                    color = pal.edge.copy(alpha = 0.35f + 0.5f * w),
                    start = a, end = b, strokeWidth = (0.8f + 2.4f * w).dp.toPx()
                )
            }
            val maxDeg = (graph.nodes.maxOfOrNull { it.degree } ?: 1).coerceAtLeast(1)
            graph.nodes.forEach { n ->
                val c = centers[n.id] ?: return@forEach
                val r = (5f + 7f * (n.degree.toFloat() / maxDeg)).dp.toPx()
                drawCircle(color = typeColor[n.type] ?: pal.nodeSelected, radius = r, center = c)
                drawCircle(color = pal.nodeBorder, radius = r, center = c, style = Stroke(1.dp.toPx()))
            }
            drawIntoCanvas { canvas ->
                graph.nodes.forEach { n ->
                    val c = centers[n.id] ?: return@forEach
                    val r = (5f + 7f * (n.degree.toFloat() / maxDeg)).dp.toPx()
                    val label = if (n.name.length > 8) n.name.take(7) + "…" else n.name
                    canvas.nativeCanvas.drawText(label, c.x, c.y + r + labelPaint.textSize + 2.dp.toPx(), labelPaint)
                }
            }
        }
    }
}

// ─── 实体详情 ───

@Composable
private fun DetailPane(
    detail: WorldViewModel.Detail,
    display: (Entity) -> String,
    modifier: Modifier = Modifier
) {
    val e = detail.entity
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HeroCard(modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    display(e), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                StatusChip(WorldModel.typeLabel(e.type), typeTint(e.type))
            }
            if (e.aliases.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "别名：" + e.aliases.joinToString("、"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "身份 ${e.id}", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }

        if (e.state.isNotEmpty()) {
            ContentSectionHeader("状态")
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                val keys = e.state.keys.sortedBy { stateOrder(it) }
                keys.forEachIndexed { i, k ->
                    if (i > 0) ContentSectionDivider()
                    ContentSectionRow {
                        Text(
                            stateLabel(k), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(96.dp)
                        )
                        Text(
                            stateValue(k, e.state[k] ?: ""), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f),
                            maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        ContentSectionHeader("最近提及 · ${detail.mentions.size}")
        if (detail.mentions.isEmpty()) {
            EmptyState(Icons.Default.Email, "暂无提及记录", modifier = Modifier.fillMaxWidth())
        } else {
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                detail.mentions.forEachIndexed { i, m ->
                    if (i > 0) ContentSectionDivider()
                    ContentSectionRow {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusChip(
                                    if (m.space == "notify") "通知" else "时间线",
                                    MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    fmt.format(Date(m.ts)), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (m.brief.isNotBlank()) {
                                Text(
                                    m.brief, style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RenameDialog(
    entity: Entity,
    currentName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by remember { mutableStateOf(currentName) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名实体") },
        text = {
            Column {
                Text(
                    "把「${entity.name}」锚定为可读名称（如地点标成「家/公司」）。旧名自动进别名，身份与历史提及全保留。",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(16.dp))
                GlassTextField(
                    value = name, onValueChange = { name = it },
                    placeholder = "新名称", modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.trim().isNotEmpty()) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

// ─── 类型/状态 展示辅助 ───

@Composable
private fun typeTint(type: String): Color = when (type) {
    WorldModel.TYPE_CONVERSATION -> MaterialTheme.colorScheme.primary
    WorldModel.TYPE_PERSON -> MaterialTheme.colorScheme.tertiary
    WorldModel.TYPE_ORG -> MaterialTheme.colorScheme.secondary
    WorldModel.TYPE_APP -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun typeIcon(type: String) = when (type) {
    WorldModel.TYPE_CONVERSATION -> Icons.Default.Email
    WorldModel.TYPE_PERSON -> Icons.Default.Person
    WorldModel.TYPE_ORG -> Icons.Default.AccountBox
    WorldModel.TYPE_APP -> Icons.Default.Build
    else -> Icons.Default.Place
}

private fun stateOrder(key: String): Int = when (key) {
    "msg_count" -> 0; "dur_s" -> 0; "visits" -> 0; "open_count" -> 1
    "kind" -> 2; "last_sender" -> 3; "last_question" -> 4; "last_text" -> 5
    else -> 9
}

private fun stateLabel(key: String): String = when (key) {
    "msg_count" -> "消息数"; "dur_s" -> "使用时长"; "visits" -> "到访次数"
    "open_count" -> "打开次数"; "kind" -> "会话类型"; "last_sender" -> "最后发言"
    "last_question" -> "最后问题"; "last_text" -> "最后内容"; "last_coord" -> "坐标"
    else -> key
}

private fun stateValue(key: String, value: String): String = when (key) {
    "dur_s" -> {
        val s = value.toLongOrNull() ?: 0L
        "${s / 3600} 小时 ${(s % 3600) / 60} 分"
    }
    "kind" -> if (value == "group") "群聊" else if (value == "private") "私聊" else value
    else -> value
}