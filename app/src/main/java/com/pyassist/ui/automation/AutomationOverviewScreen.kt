package com.pyassist.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.ui.navigation.TabConfig
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.HeroCard
import com.pyassist.ui.theme.LeadingIconBadge
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.topBarScrollProgress

private data class OverviewLink(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit
)

/** 自动化总览页：分段【总览｜脚本｜工作流】的状态面板与触发器/场景/节点库/日志入口。 */
@Composable
fun AutomationOverviewScreen(
    segments: List<String>,
    selectedSegment: String,
    onSelectSegment: (String) -> Unit,
    onOpenTriggerOverview: () -> Unit,
    onOpenScenes: () -> Unit,
    onOpenNodeLibrary: () -> Unit,
    onOpenAllLogs: () -> Unit,
    viewModel: AutomationOverviewViewModel = hiltViewModel()
) {
    val stats by viewModel.stats.collectAsState()
    val runningName by viewModel.runningScriptName.collectAsState()
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "自动化",
                scrollProgress = topBarScrollProgress(scrollState)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .bottomBarScrollSink()
                .padding(
                    start = 16.dp, end = 16.dp,
                    bottom = 16.dp + LiquidTabBarClearance
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AutomationSegmentHeader(
                segments = segments,
                selectedSegment = selectedSegment,
                onSelectSegment = onSelectSegment,
                topPadding = 8.dp
            )

            HeroCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)) {
                    Text(
                        "运行概览",
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.4.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .width(28.dp)
                            .height(3.dp)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("自动化中枢", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(10.dp))
                    val summary = when {
                        runningName != null -> "正在运行：$runningName"
                        stats.failedRuns > 0 -> "有 ${stats.failedRuns} 次失败运行待查看"
                        stats.scripts == 0 && stats.workflows == 0 -> "还没有脚本或工作流，点击下方开始创建"
                        else -> "脚本 ${stats.scripts} 个 · 工作流 ${stats.workflows} 个（启用 ${stats.enabledWorkflows}）"
                    }
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                    )
                    Spacer(Modifier.height(18.dp))
                    ContentSectionDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OverviewMetric("脚本", stats.scripts.toString())
                        OverviewMetricRule()
                        OverviewMetric("工作流", stats.workflows.toString())
                        OverviewMetricRule()
                        OverviewMetric(
                            "失败运行", stats.failedRuns.toString(),
                            valueColor = if (stats.failedRuns > 0) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            ContentSectionHeader("脚本与工作流")
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                val taskLinks = buildList {
                    if (TabConfig.SEG_SCRIPTS in segments) {
                        add(
                            OverviewLink(
                                Icons.Default.PlayArrow,
                                "脚本",
                                "${stats.scripts} 个脚本 · 浏览/运行/编辑 Python 与 JS",
                            ) { onSelectSegment(TabConfig.SEG_SCRIPTS) }
                        )
                    }
                    if (TabConfig.SEG_WORKFLOWS in segments) {
                        add(
                            OverviewLink(
                                Icons.Default.Star,
                                "工作流",
                                "${stats.workflows} 个（启用 ${stats.enabledWorkflows}）· 可视化编排多步流程"
                            ) { onSelectSegment(TabConfig.SEG_WORKFLOWS) }
                        )
                    }
                }
                taskLinks.forEachIndexed { index, link ->
                    if (index > 0) ContentSectionDivider()
                    OverviewRow(link)
                }
            }

            ContentSectionHeader("自动化工具")
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                val toolLinks = listOf(
                    OverviewLink(
                        Icons.Default.PlayArrow,
                        "触发器总览",
                        "查看全部脚本与工作流的触发状态",
                        onOpenTriggerOverview
                    ),
                    OverviewLink(
                        Icons.Default.Star,
                        "场景模式",
                        "一键串联多步动作的场景",
                        onOpenScenes
                    ),
                    OverviewLink(
                        Icons.Default.Build,
                        "节点库",
                        "工作流自定义节点（.py）",
                        onOpenNodeLibrary
                    ),
                    OverviewLink(
                        Icons.Default.Refresh,
                        "运行日志",
                        if (stats.totalRuns > 0) "累计 ${stats.totalRuns} 次运行 · 失败 ${stats.failedRuns} 次"
                        else "最近执行记录与失败原因",
                        onOpenAllLogs
                    )
                )
                toolLinks.forEachIndexed { index, link ->
                    if (index > 0) ContentSectionDivider()
                    OverviewRow(link)
                }
            }
        }
    }
}

/** 头版数据条单项：过线小标 + 表格数字（编辑式数据排版，无卡片壳）。 */
@Composable
private fun OverviewMetric(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface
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
private fun OverviewMetricRule() {
    Box(
        Modifier
            .padding(end = 20.dp)
            .width(0.5.dp)
            .height(30.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

@Composable
private fun OverviewRow(link: OverviewLink) {
    ContentSectionRow(onClick = link.onClick) {
        LeadingIconBadge(icon = link.icon)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                link.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                link.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}
