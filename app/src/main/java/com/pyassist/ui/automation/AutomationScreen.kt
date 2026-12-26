package com.pyassist.ui.automation

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pyassist.ui.navigation.TabConfig
import com.pyassist.ui.scripts.ScriptListScreen
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.workflow.WorkflowListScreen

/**
 * 「自动化」一级 Tab 宿主（信息架构 P2：总览｜脚本｜工作流）：
 * 三段共用同一顶栏身份与分段控件——切段=页内 Crossfade 换内容，不产生跳页观感；
 * 设置页可关掉脚本/工作流某一段（单页配置时分段控件自动只剩可见段）；
 * 两段全关则整个 Tab 隐藏（见 TabConfig.visibleRoutes）。
 */
@Composable
fun AutomationScreen(
    showScripts: Boolean,
    showWorkflows: Boolean,
    onOpenEditor: (Long) -> Unit,
    onOpenTriggers: (Long) -> Unit,
    onOpenLogs: (Long) -> Unit,
    onOpenPanel: (String, String) -> Unit,
    onOpenWorkflowEditor: (Long) -> Unit,
    onOpenTriggerOverview: () -> Unit = {},
    onOpenScenes: () -> Unit = {},
    onOpenNodeLibrary: () -> Unit = {},
    onOpenAllLogs: () -> Unit = {}
) {
    val segments = TabConfig.automationHostSegments(showScripts, showWorkflows)
    if (segments.isEmpty()) return   // 理论不可达（Tab 已整体隐藏），防御
    var seg by rememberSaveable { mutableStateOf(TabConfig.SEG_OVERVIEW) }
    val current = if (seg in segments) seg else segments.first()

    Box(modifier = Modifier.fillMaxSize()) {
        Crossfade(targetState = current, animationSpec = tween(220), label = "automationSegment") { target ->
            when (target) {
                TabConfig.SEG_OVERVIEW -> AutomationOverviewScreen(
                    segments = segments,
                    selectedSegment = current,
                    onSelectSegment = { seg = it },
                    onOpenTriggerOverview = onOpenTriggerOverview,
                    onOpenScenes = onOpenScenes,
                    onOpenNodeLibrary = onOpenNodeLibrary,
                    onOpenAllLogs = onOpenAllLogs
                )
                TabConfig.SEG_WORKFLOWS -> WorkflowListScreen(
                    onOpenEditor = onOpenWorkflowEditor,
                    segments = segments,
                    selectedSegment = current,
                    onSelectSegment = { seg = it }
                )
                else -> ScriptListScreen(
                    onOpenEditor = onOpenEditor,
                    onOpenTriggers = onOpenTriggers,
                    onOpenLogs = onOpenLogs,
                    onOpenPanel = onOpenPanel,
                    segments = segments,
                    selectedSegment = current,
                    onSelectSegment = { seg = it }
                )
            }
        }
    }
}

/** 自动化三段共用分段控件（总览｜脚本｜工作流）：各段内容首行同款同位置，切段不跳页。 */
@Composable
internal fun AutomationSegmentHeader(
    segments: List<String>?,
    selectedSegment: String?,
    onSelectSegment: ((String) -> Unit)?,
    topPadding: Dp = 0.dp,
    horizontalPadding: Dp = 0.dp
) {
    if (segments == null || onSelectSegment == null) return
    LiquidSegmented(
        options = segments.map { id ->
            when (id) {
                TabConfig.SEG_SCRIPTS -> "脚本"
                TabConfig.SEG_WORKFLOWS -> "工作流"
                else -> "总览"
            }
        },
        selectedIndex = segments.indexOf(selectedSegment).coerceAtLeast(0),
        onSelect = { onSelectSegment(segments[it]) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalPadding, end = horizontalPadding,
                top = topPadding, bottom = 10.dp
            )
    )
}
