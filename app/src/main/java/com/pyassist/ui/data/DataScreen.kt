package com.pyassist.ui.data

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 数据页（底部导航一级 tab）：按脚本展示 pyext.dstore 写入的结构化数据。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataScreen(
    onBack: () -> Unit = {},
    viewModel: DataViewModel = hiltViewModel()
) {
    val summaries by viewModel.summaries.collectAsState()
    val names by viewModel.scriptNames.collectAsState()
    var detailId by remember { mutableStateOf(-1L) }
    var entries by remember { mutableStateOf<List<DataViewModel.DataEntry>>(emptyList()) }
    var clearTarget by remember { mutableStateOf<Long?>(null) }
    var deleteKeyTarget by remember { mutableStateOf<DataViewModel.DataEntry?>(null) }

    // 回到本页自动刷新（脚本可能刚写过数据）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 进入详情时加载键值
    androidx.compose.runtime.LaunchedEffect(detailId, summaries) {
        entries = if (detailId > 0) viewModel.entries(detailId) else emptyList()
    }

    Scaffold(
        topBar = {
            if (detailId > 0) {
                LiquidTopBar(
                    title = names[detailId] ?: "#$detailId",
                    onBack = { detailId = -1L }
                )
            } else {
                LiquidTopBar(
                    title = "脚本数据",
                    onBack = onBack,
                    actions = {
                        GlassIconButton(onClick = { viewModel.refresh() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新",
                                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                )
            }
        }
    ) { padding ->
        if (detailId > 0) {
            // 详情：键值列表，长按删单键
            if (entries.isEmpty()) {
                CenterHint("这个脚本还没有数据", padding)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(16.dp)
                ) {
                    items(entries, key = { it.key }) { entry ->
                        EntryCard(entry, onLongClick = { deleteKeyTarget = entry })
                    }
                }
            }
        } else {
            // 列表：有数据的脚本，长按清空该脚本数据
            if (summaries.isEmpty()) {
                CenterHint("还没有脚本写入数据\n脚本里用 from pyext import dstore; dstore.set(key, value)", padding)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(16.dp)
                ) {
                    items(summaries, key = { it.scriptId }) { s ->
                        SummaryCard(
                            summary = s,
                            scriptName = names[s.scriptId] ?: "#${s.scriptId}",
                            onClick = { detailId = s.scriptId },
                            onLongClick = { clearTarget = s.scriptId }
                        )
                    }
                }
            }
        }
    }

    // 清空某脚本数据的确认
    clearTarget?.let { id ->
        GlassDialog(
            onDismissRequest = { clearTarget = null },
            title = { Text("清空数据") },
            text = { Text("确定清空「${names[id] ?: "#$id"}」的全部存储数据吗？") },
            confirmButton = {
                TextButton(onClick = { viewModel.deleteScriptData(id); clearTarget = null }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { clearTarget = null }) { Text("取消") } }
        )
    }

    // 删除单键的确认
    deleteKeyTarget?.let { entry ->
        GlassDialog(
            onDismissRequest = { deleteKeyTarget = null },
            title = { Text("删除键") },
            text = { Text("确定删除键「${entry.key}」吗？") },
            confirmButton = {
                // deleteKey 内部会触发 refresh → summaries 变化 → LaunchedEffect 自动重载键值列表
                TextButton(onClick = {
                    viewModel.deleteKey(detailId, entry.key)
                    deleteKeyTarget = null
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteKeyTarget = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun CenterHint(text: String, padding: PaddingValues) {
    Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 脚本概览卡片：脚本名、键数量、最近更新时间。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SummaryCard(
    summary: DataViewModel.ScriptDataSummary,
    scriptName: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(scriptName, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${summary.keyCount} 个键",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Text(
                formatTime(summary.updatedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 键值卡片：key + 格式化 value + 写入时间；点击查看完整值（超长截断 + 可复制），长按删单键。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryCard(entry: DataViewModel.DataEntry, onLongClick: () -> Unit) {
    var showDetail by remember { mutableStateOf(false) }
    ContentCard(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = { showDetail = true }, onLongClick = onLongClick)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(entry.key, style = MaterialTheme.typography.titleSmall)
                Text(
                    formatTime(entry.ts),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                entry.value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
    // 值详情弹窗（死点击修复：原 onClick 为空，卡片唯一入口是长按删除）：
    // 完整值超长截断展示 + 一键复制
    if (showDetail) {
        val clipboard = LocalClipboardManager.current
        GlassDialog(
            onDismissRequest = { showDetail = false },
            title = { Text(entry.key) },
            text = {
                Text(
                    entry.value,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 12,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(entry.value))
                    showDetail = false
                }) { Text("复制") }
            },
            dismissButton = { TextButton(onClick = { showDetail = false }) { Text("关闭") } }
        )
    }
}

private fun formatTime(millis: Long): String =
    if (millis <= 0) "—" else SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
