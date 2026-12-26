package com.pyassist.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.SpaceQuota
import com.pyassist.data.SpaceQuotaInfo
import com.pyassist.data.VectorMemoryEntry
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * 向量记忆库查看页（工具页入口）：查看/检索 Agent 知识积累（zvec 引擎，降级时读旧 SQLite agent_memory.db），
 * 支持分类筛选、内容搜索、单条删除、手动刷新；另有引擎状态/强制 SQLite 开关、召回基准、
 * 记忆蒸馏卡片（P3 定时压缩的开关/间隔/时刻 + 立即蒸馏）、全空间配额配置（P3）。向量本身不展示（调试语义见 memdb.py）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VectorMemoryScreen(
    onBack: () -> Unit,
    viewModel: VectorMemoryViewModel = hiltViewModel()
) {
    val stats by viewModel.stats.collectAsState()
    val entries by viewModel.entries.collectAsState()
    val kindFilter by viewModel.kindFilter.collectAsState()
    val search by viewModel.search.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val error by viewModel.error.collectAsState()
    val engineInfo by viewModel.engineInfo.collectAsState()
    val quotas by viewModel.quotas.collectAsState()
    val spaces by viewModel.spaces.collectAsState()
    val bindings by viewModel.bindings.collectAsState()
    val rebuildSpace by viewModel.rebuildSpace.collectAsState()
    val rebuildText by viewModel.rebuildText.collectAsState()
    val spaceFilter by viewModel.spaceFilter.collectAsState()
    val sources by viewModel.sources.collectAsState()
    val sourceFilter by viewModel.sourceFilter.collectAsState()
    val benchmarkRunning by viewModel.benchmarkRunning.collectAsState()
    val benchmarkText by viewModel.benchmarkText.collectAsState()
    val distillEnabled by viewModel.distillEnabled.collectAsState()
    val distillIntervalDays by viewModel.distillIntervalDays.collectAsState()
    val distillTime by viewModel.distillTime.collectAsState()
    val distillRunning by viewModel.distillRunning.collectAsState()
    val distillText by viewModel.distillText.collectAsState()

    var pendingDelete by remember { mutableStateOf<VectorMemoryEntry?>(null) }
    var pendingRebuild by remember { mutableStateOf<String?>(null) }
    // 引擎切换确认（危险五件套：全局降级/升级，确认后才执行）
    var pendingEngineToggle by remember { mutableStateOf<Boolean?>(null) }
    var showBenchmark by remember { mutableStateOf(false) }
    var showDistill by remember { mutableStateOf(false) }
    var editDistillTime by remember { mutableStateOf(false) }
    var quotaExpanded by remember { mutableStateOf(false) }
    var editingQuota by remember { mutableStateOf<SpaceQuotaInfo?>(null) }
    // 主列表态提升：顶栏 scroll edge 进度源
    val memListState = androidx.compose.foundation.lazy.rememberLazyListState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "向量记忆库",
                onBack = onBack,
                scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(memListState),
                actions = {
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.padding(12.dp).width(24.dp))
                    }
                    GlassIconButton(onClick = { viewModel.refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            // 引擎状态行：当前引擎/版本 + 强制 SQLite 开关 + 召回基准入口
            engineInfo?.let { info ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                ) {
                    Text(
                        when {
                            info.effective -> "向量引擎（快）v${info.version}" +
                                if (info.semEnabled) " · 语义库 ${info.semDims} 维" +
                                    (if (info.semReady) "" else "（未建库）") else ""
                            info.disabled -> "兼容模式（快速引擎已手动关闭）"
                            else -> "兼容模式（快速引擎不可用，已自动降级）"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (info.nativeOk) {
                        Text(
                            if (info.disabled) "启用快速引擎" else "切到兼容模式",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { pendingEngineToggle = !info.disabled }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        "召回基准",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !benchmarkRunning) {
                                showBenchmark = true
                                viewModel.runBenchmark()
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // 记忆蒸馏卡片（P3：开关/间隔/时刻读写 MemDistillScheduler prefs，改动即重排程）
            ContentCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "记忆蒸馏",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f)
                        )
                        androidx.compose.material3.Switch(
                            checked = distillEnabled,
                            onCheckedChange = { viewModel.setDistillEnabled(it) }
                        )
                    }
                    Text(
                        "每 $distillIntervalDays 天 %02d:%02d 自动清理私有记忆".format(
                            distillTime.first, distillTime.second
                        ) + "（去重 + 过期快照清理，事前自动备份可恢复）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (distillEnabled) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 6.dp)
                        ) {
                            Text("间隔", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                onClick = { viewModel.setDistillIntervalDays(distillIntervalDays - 1) },
                                enabled = distillIntervalDays > 1
                            ) { Text("−") }
                            Text("$distillIntervalDays 天", style = MaterialTheme.typography.labelLarge)
                            TextButton(
                                onClick = { viewModel.setDistillIntervalDays(distillIntervalDays + 1) },
                                enabled = distillIntervalDays < 14
                            ) { Text("＋") }
                            Text(
                                "时刻 %02d:%02d".format(distillTime.first, distillTime.second),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { editDistillTime = true }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Text(
                        if (distillRunning) "蒸馏运行中…" else "立即蒸馏",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (distillRunning) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !distillRunning) {
                                showDistill = true
                                viewModel.runDistillNow()
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // 空间配额区（默认折叠）：每空间条目上限 + 超限策略，点「调整」弹编辑框
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { quotaExpanded = !quotaExpanded }
                        .padding(vertical = 4.dp)
                ) {
                    Text(
                        "空间配额（${quotas.size} 个空间）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (quotaExpanded) "收起 ▲" else "展开 ▼",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (quotaExpanded && spaces.isNotEmpty()) {
                    // 分布可视化：每空间条数 bar（相对最大值）+ 主库/语义库拆分
                    val maxCount = spaces.maxOf { it.second }.coerceAtLeast(1)
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        spaces.forEach { (sp, n) ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(vertical = 2.dp)) {
                                Text(
                                    sp, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.width(150.dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(10.dp)
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(n.toFloat() / maxCount)
                                            .height(10.dp)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(MaterialTheme.colorScheme.primary)
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("$n", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                }
                if (quotaExpanded) {
                    quotas.forEach { q ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { editingQuota = q }
                                .padding(vertical = 6.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    q.space,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${if (q.count >= 0) q.count.toString() else "—"}/${q.maxEntries} 条 · " +
                                        quotaPolicyLabel(q.policy) + if (q.customized) "" else "（默认）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                // P5 空间→后端绑定：语义空间显示绑定后端+维度（未绑定按当前默认路由）；
                                // agent/script 恒本地哈希 256 维（离线保底，不参与语义后端切换）
                                Text(
                                    bindings[q.space]?.let { "绑定 ${it.backendLabel} · ${it.dims} 维" }
                                        ?: if (q.space.startsWith("webapp:") || q.space.startsWith("shared:"))
                                            "未绑定 · 按当前默认后端"
                                        else "本地哈希 · 256 维",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            // 语义空间提供迁移出口：用当前默认后端重建此空间（条目重嵌+搬库+改绑定）；
                            // 分钟级长任务，先弹确认（pendingRebuild）再触发
                            if (q.space.startsWith("webapp:") || q.space.startsWith("shared:")) {
                                Text(
                                    if (rebuildSpace == q.space) "重建中…" else "重建",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (rebuildSpace == null) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = rebuildSpace == null) {
                                            pendingRebuild = q.space
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Text(
                                "调整",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        }
                    }
                    rebuildText?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }

            // 空间筛选 chips（多库视图：全部 / 各空间，条数来自双库扫描真值）
            if (spaces.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = spaceFilter == null,
                        onClick = { viewModel.setSpace(null) },
                        label = { Text("全部空间 ${spaces.sumOf { it.second }}") }
                    )
                    spaces.forEach { (sp, n) ->
                        FilterChip(
                            selected = spaceFilter == sp,
                            onClick = { viewModel.setSpace(if (spaceFilter == sp) null else sp) },
                            label = { Text("$sp $n") }
                        )
                    }
                }
            }

            // 分类统计 + 筛选 chips（点击切换过滤）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = kindFilter == null,
                    onClick = { viewModel.setKind(null) },
                    label = { Text("全部 ${stats?.total ?: 0}") }
                )
                listOf("knowledge", "experience", "preference").forEach { kind ->
                    FilterChip(
                        selected = kindFilter == kind,
                        onClick = { viewModel.setKind(if (kindFilter == kind) null else kind) },
                        label = { Text("$kind ${stats?.byKind?.get(kind) ?: 0}") }
                    )
                }
            }

            // 来源筛选 chips（meta.source：全部 / agent=机内助手 / mcp=外部 AI / 其他动态收集；有来源数据才显示）
            if (sources.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = sourceFilter == null,
                        onClick = { viewModel.setSource(null) },
                        label = { Text("全部来源") }
                    )
                    sources.forEach { src ->
                        FilterChip(
                            selected = sourceFilter == src,
                            onClick = { viewModel.setSource(if (sourceFilter == src) null else src) },
                            label = { Text(src) }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = search,
                onValueChange = { viewModel.setSearch(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                label = { Text("搜索记忆内容") },
                singleLine = true
            )

            if (!loading && entries.isEmpty() && error == null) {
                Text(
                    if (stats?.total == 0) "记忆库还是空的——Agent 每完成一个任务会自动沉淀经验；"
                        + "对助手说「记住…」或让它调 memory_save 也会写入"
                    else "没有匹配的记忆",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }

            LazyColumn(
                state = memListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 16.dp, vertical = 8.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(entries, key = { it.id }) { entry ->
                    MemoryEntryCard(
                        entry = entry,
                        onDelete = { pendingDelete = entry }
                    )
                }
            }
        }
    }

    // 空间重建确认：分钟级长任务（全空间重嵌+搬库+改绑定），确认前不得触发
    pendingRebuild?.let { space ->
        GlassDialog(
            onDismissRequest = { pendingRebuild = null },
            title = { Text("重建空间「$space」？") },
            text = {
                Text("将用当前默认后端重建此空间：全部条目重新嵌入、搬入新库并改写后端绑定。" +
                    "耗时可能数分钟，期间该空间的检索结果可能不完整。")
            },
            dismissButton = {
                TextButton(onClick = { pendingRebuild = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.rebuildSpace(space)
                    pendingRebuild = null
                }) { Text("重建", color = MaterialTheme.colorScheme.error) }
            }
        )
    }

    // 引擎切换确认（危险五件套：全局向量引擎降级/升级，全部向量读写立即切换）
    pendingEngineToggle?.let { disable ->
        GlassDialog(
            onDismissRequest = { pendingEngineToggle = null },
            title = { Text(if (disable) "切到兼容模式？" else "启用快速引擎？") },
            text = {
                Text(
                    if (disable) "将从「向量引擎（快）」切到「兼容模式」。影响：全局向量引擎降级，全部向量读写立即切换；兼容模式更慢但最稳妥。"
                    else "将从「兼容模式」切回「向量引擎（快）」。影响：全局向量引擎升级，全部向量读写立即切换。"
                )
            },
            dismissButton = {
                TextButton(onClick = { pendingEngineToggle = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setEngineDisabled(disable)
                    pendingEngineToggle = null
                }) { Text("切换") }
            }
        )
    }

    pendingDelete?.let { target ->
        GlassDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条记忆？") },
            text = { Text(target.content, maxLines = 4, overflow = TextOverflow.Ellipsis) },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(target.id)
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }

    // 空间配额编辑弹窗：条目上限 + 超限策略（淘汰最旧/超限拒写）；自定义过的可恢复默认
    editingQuota?.let { target ->
        var maxText by remember(target.space) { mutableStateOf(target.maxEntries.toString()) }
        var policy by remember(target.space) { mutableStateOf(target.policy) }
        var err by remember(target.space) { mutableStateOf<String?>(null) }
        GlassDialog(
            onDismissRequest = { editingQuota = null },
            title = { Text("空间配额") },
            text = {
                Column {
                    Text(
                        target.space,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedTextField(
                        value = maxText,
                        onValueChange = { maxText = it.filter(Char::isDigit); err = null },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        label = { Text("条目上限") },
                        singleLine = true
                    )
                    Row(
                        modifier = Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = policy == SpaceQuota.POLICY_EVICT_LRU,
                            onClick = { policy = SpaceQuota.POLICY_EVICT_LRU },
                            label = { Text(quotaPolicyLabel(SpaceQuota.POLICY_EVICT_LRU)) }
                        )
                        FilterChip(
                            selected = policy == SpaceQuota.POLICY_REJECT,
                            onClick = { policy = SpaceQuota.POLICY_REJECT },
                            label = { Text(quotaPolicyLabel(SpaceQuota.POLICY_REJECT)) }
                        )
                    }
                    err?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Text(
                        "当前 ${if (target.count >= 0) target.count.toString() else "—"} 条；" +
                            "淘汰最旧=超限时按命中少/最旧自动淘汰，超限拒写=写入方收到配额已满错误",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            dismissButton = {
                Row {
                    if (target.customized) {
                        TextButton(onClick = {
                            viewModel.resetQuota(target.space)
                            editingQuota = null
                        }) { Text("恢复默认") }
                    }
                    TextButton(onClick = { editingQuota = null }) { Text("取消") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = maxText.toIntOrNull()
                    if (n == null || n <= 0) {
                        err = "上限必须是正整数"
                    } else {
                        viewModel.setQuota(target.space, n, policy)
                        editingQuota = null
                    }
                }) { Text("保存") }
            }
        )
    }

    // 召回基准报告弹窗（新旧引擎同语料 A/B 对比）
    if (showBenchmark) {
        GlassDialog(
            onDismissRequest = { if (!benchmarkRunning) showBenchmark = false },
            title = { Text("召回质量基准") },
            text = {
                Text(
                    benchmarkText ?: "准备中…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !benchmarkRunning,
                    onClick = { showBenchmark = false }
                ) { Text("关闭") }
            }
        )
    }

    // 记忆蒸馏结果弹窗（立即蒸馏的输出汇总）
    if (showDistill) {
        GlassDialog(
            onDismissRequest = { if (!distillRunning) showDistill = false },
            title = { Text("记忆蒸馏") },
            text = {
                Text(
                    distillText ?: "准备中…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !distillRunning,
                    onClick = { showDistill = false }
                ) { Text("关闭") }
            }
        )
    }

    // 蒸馏时刻编辑（小时/分钟数字输入，非法值钳位由 Scheduler 钳制）
    if (editDistillTime) {
        var hourText by remember { mutableStateOf("%02d".format(distillTime.first)) }
        var minuteText by remember { mutableStateOf("%02d".format(distillTime.second)) }
        GlassDialog(
            onDismissRequest = { editDistillTime = false },
            title = { Text("蒸馏时刻") },
            text = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hourText, onValueChange = { hourText = it.filter(Char::isDigit).take(2) },
                        label = { Text("时") }, singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = minuteText, onValueChange = { minuteText = it.filter(Char::isDigit).take(2) },
                        label = { Text("分") }, singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setDistillTime(hourText.toIntOrNull() ?: 3, minuteText.toIntOrNull() ?: 30)
                    editDistillTime = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { editDistillTime = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun MemoryEntryCard(entry: VectorMemoryEntry, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ContentCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                KindLabel(kind = entry.kind)
                Spacer(Modifier.width(8.dp))
                Text(
                    "#${entry.id} · " +
                        (if (entry.library == "sem") "语义库 " else if (entry.library == "legacy") "旧库 " else "") +
                        (if (entry.space != "agent") "${entry.space} · " else "") +
                        "命中 ${entry.hits} 次 · " +
                        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                            .format(Date(entry.updatedAt * 1000)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .clickable(onClick = onDelete)
                )
            }
            Text(
                entry.content,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable { expanded = !expanded }
            )
            val metaText = compactMeta(entry.meta)
            if (metaText.isNotEmpty()) {
                Text(
                    metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun KindLabel(kind: String) {
    val (label, color) = when (kind) {
        "knowledge" -> "知识" to MaterialTheme.colorScheme.tertiaryContainer
        "experience" -> "经验" to MaterialTheme.colorScheme.primaryContainer
        "preference" -> "偏好" to MaterialTheme.colorScheme.secondaryContainer
        else -> kind to MaterialTheme.colorScheme.surfaceVariant
    }
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier
            .background(color, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    )
}

/** 超限策略中文标签。 */
private fun quotaPolicyLabel(policy: String): String = when (policy) {
    SpaceQuota.POLICY_REJECT -> "超限拒写"
    else -> "淘汰最旧"
}

/** meta JSON 压缩成 k=v 摘要（experience 的 completed/rounds/tools 优先，便于一眼看轨迹）。 */
private fun compactMeta(meta: String): String = try {
    if (meta.isBlank()) "" else {
        val o = JSONObject(meta)
        val parts = mutableListOf<String>()
        if (o.has("completed")) parts += if (o.optBoolean("completed")) "✓ 完成" else "✗ 未完成"
        if (o.has("rounds")) parts += "${o.optInt("rounds")} 轮"
        if (o.has("fail_tools") && o.optJSONArray("fail_tools")?.length() ?: 0 > 0) {
            parts += "失败 ${o.optJSONArray("fail_tools")!!.length()} 次"
        }
        if (o.has("source")) parts += "来源 ${o.optString("source")}"
        parts.joinToString(" · ")
    }
} catch (_: Exception) {
    meta.take(60)
}
