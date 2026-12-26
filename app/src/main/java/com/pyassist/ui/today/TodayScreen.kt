package com.pyassist.ui.today

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.HeroCard
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.topBarScrollProgress
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 最近动态条目（对话与运行混排的单行 feed 投影；只存数据，颜色/点击/时间文案渲染期再决）。 */
private data class ActivityEntry(
    val uid: String,
    val sessionId: Long?,
    val logFailed: Boolean,
    val unread: Int,
    val ts: Long,
    val title: String
)

/**
 * 「今日」首页 = 单屏状态头版：头区（问候+数据条）→ 待处理状态胶囊 → 最紧急目标单行 →
 * 最近动态 ≤3 条单行 → 横排快捷磁贴；细节列表沉到二级页，一屏答完"怎么样/要处理/下一步"。
 */
@Composable
fun TodayScreen(
    onOpenSession: (Long) -> Unit,
    onOpenAssistant: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenSmartTasks: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenTriggers: () -> Unit,
    viewModel: TodayViewModel = hiltViewModel()
) {
    val sessions by viewModel.sessions.collectAsState()
    val stats by viewModel.stats.collectAsState()
    val recentLogs by viewModel.recentLogs.collectAsState()
    val runningName by viewModel.runningScriptName.collectAsState()
    val goals by viewModel.goals.collectAsState()
    var confirmClearFailed by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { viewModel.refreshGoals() }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshGoals()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val now = System.currentTimeMillis()
    val hour = remember(now) { Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY) }
    val dateLabel = remember(now) { SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(Date(now)) }
    val unreadTotal = sessions.sumOf { it.unread }
    val failed = stats.failed
    val topGoal = goals.minWithOrNull(
        compareByDescending<GoalBrief> { it.blocker.isNotBlank() }
            .thenByDescending { it.nextAction.isNotBlank() }
    )
    val dotUnread = MaterialTheme.colorScheme.primary
    val dotNeutral = MaterialTheme.colorScheme.onSurfaceVariant
    val dotFailed = MaterialTheme.colorScheme.error
    val dotOk = StatusColors.success
    // 投影只键于数据源：时间流逝不重建列表（相对时间由叶子 RelativeTimeText 自走分钟节拍）
    val activity = remember(sessions, recentLogs) {
        val entries = sessions.map { s ->
            ActivityEntry(
                uid = "s${s.id}",
                sessionId = s.id,
                logFailed = false,
                unread = s.unread,
                ts = s.updatedAt,
                title = s.title
            )
        } + recentLogs.map { log ->
            val line = log.outputTail.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            ActivityEntry(
                uid = "l${log.id}",
                sessionId = null,
                logFailed = log.status == "FAILED" || log.status == "TIMEOUT",
                unread = 0,
                ts = log.startedAt,
                title = if (line.length > 24) line.take(24) + "…" else line.ifBlank { "运行记录" }
            )
        }
        entries.sortedByDescending { it.ts }.take(3)
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "今日", scrollProgress = topBarScrollProgress(listState)) }
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .bottomBarScrollSink(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "hero") {
                HeroCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
                        Text(
                            dateLabel,
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.4.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(greetingForHour(hour), style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(4.dp))
                        val summary = when {
                            runningName != null -> "正在运行：$runningName"
                            unreadTotal > 0 -> "有 $unreadTotal 条未读消息在等你"
                            failed > 0 -> "有 $failed 次失败运行待查看"
                            goals.isNotEmpty() -> "进行中的目标 ${goals.size} 个，按计划推进"
                            else -> "今天暂时没有待处理事项"
                        }
                        Text(
                            summary,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(10.dp))
                        ContentSectionDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            HeroMetric("近 7 天运行", stats.total.toString())
                            HeroMetricRule()
                            HeroMetric("成功", stats.success.toString())
                            HeroMetricRule()
                            HeroMetric(
                                "失败", stats.failed.toString(),
                                valueColor = if (stats.failed > 0) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            item(key = "pending") {
                ContentSectionHeader("待处理")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (runningName != null) {
                        StatusPill(
                            icon = Icons.Default.PlayArrow,
                            tint = MaterialTheme.colorScheme.primary,
                            label = runningName.orEmpty(),
                            modifier = Modifier.weight(1f, fill = false),
                            onClick = onOpenLogs
                        )
                    }
                    if (unreadTotal > 0) {
                        val target = sessions.firstOrNull { it.unread > 0 } ?: sessions.firstOrNull()
                        StatusPill(
                            icon = Icons.Default.Notifications,
                            tint = MaterialTheme.colorScheme.primary,
                            label = "未读 $unreadTotal",
                            onClick = { if (target != null) onOpenSession(target.id) else onOpenAssistant() }
                        )
                    }
                    if (failed > 0) {
                        FailedPill(
                            count = failed,
                            onOpen = onOpenLogs,
                            onClear = { confirmClearFailed = true }
                        )
                    }
                    if (runningName == null && unreadTotal == 0 && failed == 0) {
                        Icon(
                            Icons.Default.CheckCircle, contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = StatusColors.success
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "目前一切正常",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item(key = "goal") {
                ContentSectionHeader("进行中的目标", action = "查看全部", onAction = onOpenGoals)
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    if (topGoal == null) {
                        CompactRow(
                            icon = Icons.Default.Star,
                            title = "还没有进行中的目标",
                            meta = "立一个",
                            onClick = onOpenGoals
                        )
                    } else {
                        CompactRow(
                            icon = Icons.Default.Star,
                            title = topGoal.title,
                            meta = when {
                                topGoal.blocker.isNotBlank() -> "卡点：${topGoal.blocker}"
                                topGoal.nextAction.isNotBlank() -> "下一步：${topGoal.nextAction}"
                                topGoal.total > 0 -> "进度 ${topGoal.done}/${topGoal.total}"
                                else -> "等待拆分步骤"
                            },
                            onClick = onOpenGoals
                        )
                    }
                }
            }

            item(key = "activity") {
                ContentSectionHeader("最近动态", action = "全部", onAction = onOpenLogs)
                if (activity.isEmpty()) {
                    ContentSection(modifier = Modifier.fillMaxWidth()) {
                        CompactRow(
                            icon = Icons.Default.DateRange,
                            title = "今天还没有运行与对话",
                            meta = "",
                            onClick = null
                        )
                    }
                } else {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            activity.forEachIndexed { index, entry ->
                                key(entry.uid) {
                                    if (index > 0) ContentSectionDivider(startIndent = 16.dp)
                                    ContentSectionRow(
                                        onClick = {
                                            if (entry.sessionId != null) onOpenSession(entry.sessionId)
                                            else onOpenLogs
                                        },
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                                    ) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    when {
                                                        entry.sessionId != null ->
                                                            if (entry.unread > 0) dotUnread else dotNeutral
                                                        entry.logFailed -> dotFailed
                                                        else -> dotOk
                                                    }
                                                )
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            entry.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        if (entry.sessionId != null && entry.unread > 0) {
                                            Text(
                                                "${entry.unread} 未读",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                maxLines = 1,
                                                textAlign = TextAlign.End,
                                                modifier = Modifier.widthIn(min = 52.dp)
                                            )
                                        } else {
                                            RelativeTimeText(entry.ts)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "quick") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QuickTile(Icons.Default.Add, "新对话", Modifier.weight(1f)) {
                        viewModel.createNew(onOpenSession)
                    }
                    QuickTile(Icons.Default.PlayArrow, "触发器", Modifier.weight(1f), onOpenTriggers)
                    QuickTile(Icons.Default.DateRange, "智能任务", Modifier.weight(1f), onOpenSmartTasks)
                    QuickTile(Icons.Default.List, "日志", Modifier.weight(1f), onOpenLogs)
                }
            }
        }
    }

    if (confirmClearFailed) {
        GlassDialog(
            onDismissRequest = { confirmClearFailed = false },
            title = { Text("清除失败运行") },
            text = { Text("将删除全部 $failed 条失败运行日志，成功运行日志不受影响。此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearFailed = false
                    viewModel.clearFailedRuns()
                }) { Text("清除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearFailed = false }) { Text("取消") }
            }
        )
    }
}

/** 头版数据条单项：过线小标 + 表格数字（编辑式数据排版，无卡片壳）。 */
@Composable
private fun HeroMetric(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Column(modifier = Modifier.padding(end = 20.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            value,
            style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            color = valueColor,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/** 数据条竖向发丝隔线。 */
@Composable
private fun HeroMetricRule() {
    Box(
        Modifier
            .padding(end = 20.dp)
            .width(0.5.dp)
            .height(30.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/** 待处理状态胶囊：实底+发丝边单行信号件，点按直达对应二级页。 */
@Composable
private fun StatusPill(
    icon: ImageVector,
    tint: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = tint)
        Spacer(Modifier.width(6.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}

/** 失败胶囊：主体点按进日志，内嵌「清除」独立点按走确认弹窗。 */
@Composable
private fun FailedPill(count: Int, onOpen: () -> Unit, onClear: () -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.10f))
            .border(0.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f), shape)
            .clickable(onClick = onOpen)
            .padding(start = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Warning, contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "失败 $count",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .width(0.5.dp)
                .height(14.dp)
                .background(MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
        )
        Text(
            "清除",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .clickable(onClick = onClear)
                .padding(horizontal = 10.dp, vertical = 0.dp)
        )
    }
}

/** 单行紧凑行（≈36dp）：裸图标 + 标题 + 尾随元信息，各占半宽省略。 */
@Composable
private fun CompactRow(
    icon: ImageVector,
    title: String,
    meta: String,
    onClick: (() -> Unit)?
) {
    ContentSectionRow(
        onClick = onClick,
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        Icon(
            icon, contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(10.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (meta.isNotBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
        }
    }
}

/** 快捷入口磁贴：平面实底小卡 + 图标 + 单字标，横排等宽四枚。 */
@Composable
private fun QuickTile(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    ContentCard(onClick = onClick, modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                icon, contentDescription = label,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

/** 相对时间叶子件：自走分钟节拍只重组本 Text，时间跳变不波及整卡（修「时间更新时闪烁」）。 */
@Composable
private fun RelativeTimeText(ts: Long) {
    var now by remember(ts) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ts) {
        while (true) {
            val d = (System.currentTimeMillis() - ts).coerceAtLeast(0)
            val next = when {
                d < 60_000 -> 60_000 - d
                d < 3_600_000 -> 60_000 - d % 60_000
                d < 86_400_000 -> 3_600_000 - d % 3_600_000
                else -> 60_000
            }
            kotlinx.coroutines.delay(next.coerceAtLeast(1_000))
            now = System.currentTimeMillis()
        }
    }
    Text(
        relTime(ts, now),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        textAlign = TextAlign.End,
        modifier = Modifier.widthIn(min = 52.dp)
    )
}

/** 相对时间（刚刚/N 分钟前/N 小时前/日期）。 */
private fun relTime(ts: Long, now: Long): String {
    val d = (now - ts).coerceAtLeast(0)
    return when {
        d < 60_000 -> "刚刚"
        d < 3_600_000 -> "${d / 60_000} 分钟前"
        d < 86_400_000 -> "${d / 3_600_000} 小时前"
        else -> SimpleDateFormat("M月d日", Locale.CHINA).format(Date(ts))
    }
}