package com.pyassist.ui.tools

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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.ActionAudit
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.GlassChip
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusChip
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 行动审计页（缺口① Step2）：agent 逐笔写操作留痕（dspace actions）时间线——
 * 按天分组、来源/摘要可复核，白名单族人手一键撤销（停用优先，确认弹窗），撤销态对账徽标。
 * 入口：自主账本页顶部链接卡。撤销仅人手 UI（不进 agent 桥，与 Watch 删除同安全边界）。
 */
@Composable
fun ActionAuditScreen(
    onBack: () -> Unit,
    viewModel: ActionAuditViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    var pendingUndo by remember { mutableStateOf<ActionAudit.Entry?>(null) }

    state.notice?.let { msg ->
        LaunchedEffect(msg) {
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.consumeNotice()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "行动审计",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.refresh() }) {
                        Icon(
                            Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + LiquidTabBarClearance
            )
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChip(
                        "全部 ${state.total}",
                        onClick = { viewModel.setFilter(ActionAudit.FILTER_ALL) },
                        selected = state.filter == ActionAudit.FILTER_ALL
                    )
                    GlassChip(
                        "可撤销",
                        onClick = { viewModel.setFilter(ActionAudit.FILTER_UNDOABLE) },
                        selected = state.filter == ActionAudit.FILTER_UNDOABLE
                    )
                    GlassChip(
                        "已撤销",
                        onClick = { viewModel.setFilter(ActionAudit.FILTER_DONE) },
                        selected = state.filter == ActionAudit.FILTER_DONE
                    )
                }
            }
            item { Spacer(Modifier.height(4.dp)) }

            if (state.days.isEmpty()) {
                item {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text(
                                if (state.loading) "读取留痕中…"
                                else if (state.filter == ActionAudit.FILTER_ALL)
                                    "近 30 天无写操作留痕（agent 建触发器/改脚本/写记忆等成功后自动记账）"
                                else "当前筛选无记录",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            state.days.forEach { (day, entries) ->
                item(key = "h_$day") { ContentSectionHeader(dayLabel(day)) }
                item(key = "s_$day") {
                    ContentSection {
                        entries.forEachIndexed { i, e ->
                            if (i > 0) ContentSectionDivider()
                            ActionRow(
                                entry = e,
                                undoState = ActionAudit.undoState(e, state.undos),
                                undoError = ActionAudit.undoError(e, state.undos),
                                undoable = ActionAudit.isUndoable(e, state.undos),
                                onUndo = { pendingUndo = e }
                            )
                        }
                    }
                }
            }
        }
    }

    // 撤销确认（人手二次确认；停用优先全可恢复，弹窗明示操作语义与目标）
    pendingUndo?.let { target ->
        val ref = target.ref
        GlassDialog(
            onDismissRequest = { pendingUndo = null },
            title = { Text("撤销这笔动作？") },
            text = {
                Column {
                    Text(
                        if (ref != null) ActionAudit.opLabel(ref.kind) else "撤销",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("${target.label}：${target.brief}", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "来源 ${target.source} · ${timeLabel(target.ts)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (ref?.kind == "memory") {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "删除记忆不可恢复（其余撤销均为停用/归档/回滚，可恢复）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.undo(target)
                    pendingUndo = null
                }) { Text("撤销", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingUndo = null }) { Text("取消") }
            }
        )
    }
}

/** 单笔留痕行：工具标签 + 撤销态徽标 / 参数摘要 / 时间·来源；右侧撤销按钮（失败态=重试）。 */
@Composable
private fun ActionRow(
    entry: ActionAudit.Entry,
    undoState: String,
    undoError: String,
    undoable: Boolean,
    onUndo: () -> Unit
) {
    ContentSectionRow {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.label.ifEmpty { entry.tool },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                when (undoState) {
                    ActionAudit.STATE_DONE -> {
                        Spacer(Modifier.width(8.dp))
                        StatusChip("已撤销", MaterialTheme.colorScheme.primary)
                    }
                    ActionAudit.STATE_FAILED -> {
                        Spacer(Modifier.width(8.dp))
                        StatusChip("撤销失败", MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (entry.brief.isNotBlank()) {
                Text(
                    entry.brief,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                "${timeLabel(entry.ts)} · ${entry.source}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (undoState == ActionAudit.STATE_FAILED && undoError.isNotBlank()) {
                Text(
                    undoError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (undoable) {
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onUndo) {
                Text(
                    if (undoState == ActionAudit.STATE_FAILED) "重试" else "撤销",
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

private fun timeLabel(ts: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

/** 日界标签：今天 / 昨天 / MM-dd（周几）。 */
private fun dayLabel(dayStartMs: Long): String {
    val today = ActionAudit.dayStartOf(System.currentTimeMillis())
    val dayMs = 24L * 60 * 60 * 1000
    return when (dayStartMs) {
        today -> "今天"
        today - dayMs -> "昨天"
        else -> {
            val c = Calendar.getInstance().apply { timeInMillis = dayStartMs }
            val week = "日一二三四五六"[c.get(Calendar.DAY_OF_WEEK) - 1]
            "%02d-%02d 周$week".format(c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        }
    }
}