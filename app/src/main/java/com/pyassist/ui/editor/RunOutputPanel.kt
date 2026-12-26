package com.pyassist.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.data.LogRepository
import com.pyassist.data.db.RunLogEntity
import com.pyassist.engine.ErrorLocator
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.StatusChip
import com.pyassist.ui.theme.StatusColors

/**
 * 编辑器底部运行输出面板：按 logId 精确绑定本次执行，等宽输出实时滚动（贴底时追加自动滚底）；
 * 头部含状态标签 + 运行中的"停止"按钮 + 关闭按钮；输出含 traceback 时头部给出
 * 「⚠ 摘要 · 跳到第 N 行」一键定位（[onJumpToLine] 由编辑器页定位光标并滚动）。log 为 null 表示启动中。
 */
@Composable
fun RunOutputPanel(
    log: RunLogEntity?,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onJumpToLine: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    // traceback 定位：末帧行号 + 异常摘要（输出变化时重解析）
    val errorLine = remember(log?.output) { log?.output?.let { ErrorLocator.lineOf(it) } }
    val errorSummary = remember(log?.output) { log?.output?.let { ErrorLocator.summaryOf(it) } }
    val scrollState = rememberScrollState()
    // 贴底跟随：仅当用户已处于底部时，输出追加才自动滚到底（与日志详情页同款策略）；
    // 用户上翻回看不打断，自己滚回底部后恢复跟随
    var stickToBottom by remember { mutableStateOf(true) }
    val stickThreshold = with(LocalDensity.current) { 8.dp.toPx() }
    LaunchedEffect(scrollState) {
        // 只监听 value：追加只会撑大 maxValue、不动 value，避免追加瞬间被误判为"不在底部"
        snapshotFlow { scrollState.value }.collect {
            stickToBottom = scrollState.maxValue - scrollState.value <= stickThreshold
        }
    }
    LaunchedEffect(log?.output?.length) {
        if (stickToBottom) scrollState.scrollTo(scrollState.maxValue)
    }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RunStatusChip(log?.status ?: LogRepository.STATUS_RUNNING)
            Text(
                "本次运行输出",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (log?.status == LogRepository.STATUS_RUNNING) {
                TextButton(onClick = onStop) {
                    Text("停止", color = MaterialTheme.colorScheme.error)
                }
            }
            GlassIconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "关闭输出面板",
                    modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // 报错一键跳：输出含 traceback 时在头部给出行号定位入口
        if (errorLine != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp)
            ) {
                TextButton(onClick = { onJumpToLine(errorLine) }) {
                    Text(
                        "⚠ ${errorSummary ?: "运行出错"} · 跳到第 $errorLine 行",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        SelectionContainer(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
        ) {
            Text(
                log?.output?.ifEmpty { "（暂无输出）" } ?: "正在启动…",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

/** 状态小标签：RUNNING 蓝 / SUCCESS 绿 / FAILED 红 / KILLED、TIMEOUT 橙（配色与日志页一致）。 */
@Composable
private fun RunStatusChip(status: String) {
    val (label, color) = when (status) {
        LogRepository.STATUS_RUNNING -> "运行中" to MaterialTheme.colorScheme.primary
        LogRepository.STATUS_SUCCESS -> "成功" to StatusColors.success
        LogRepository.STATUS_FAILED -> "失败" to MaterialTheme.colorScheme.error
        LogRepository.STATUS_TIMEOUT -> "超时" to StatusColors.warning
        else -> "已停止" to StatusColors.warning
    }
    StatusChip(label, color)
}
