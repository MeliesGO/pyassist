package com.pyassist.ui.workspace

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LeadingIconBadge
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 工作区浏览页（一级 Tab）：目录下钻式列表（目录在前按名称排序，排除 .snapshots/隐藏目录），
 * 点文件进查看页，长按删除（二次确认；非空目录拒删——与 Python 侧 ws_delete 同语义）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun WorkspaceScreen(
    onOpenFile: (String) -> Unit,
    onBack: (() -> Unit)? = null,
    viewModel: WorkspaceViewModel = hiltViewModel()
) {
    val entries by viewModel.entries.collectAsState()
    val currentDir by viewModel.currentDir.collectAsState()
    val context = LocalContext.current
    var deleteTarget by remember { mutableStateOf<WsEntry?>(null) }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "工作区",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 子目录时的返回上级行（面包屑：当前相对路径）
            if (currentDir.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                ) {
                    GlassIconButton(onClick = { viewModel.goUp() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上级",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        "workspace / $currentDir",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (entries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            if (currentDir.isBlank()) "工作区为空" else "空目录",
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (currentDir.isBlank()) {
                            Text(
                                "工作区为空——去 AI 页让它帮你建个项目",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp, end = 16.dp, top = 8.dp,
                        bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
                    ),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(entries, key = { it.rel }) { entry ->
                        EntryRow(
                            entry = entry,
                            onClick = {
                                if (entry.isDir) viewModel.enterDir(entry.rel)
                                else onOpenFile(entry.rel)
                            },
                            onLongClick = { deleteTarget = entry }
                        )
                    }
                }
            }
        }
    }

    // 删除确认
    deleteTarget?.let { e ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除${if (e.isDir) "目录" else "文件"}「${e.name}」？") },
            text = {
                Text(if (e.isDir) "仅可删空目录；非空目录会拒绝。" else "此操作不可撤销（工作区 UI 直删不留快照）。")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(e.rel) { msg ->
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                    deleteTarget = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 目录条目行（类型图标 + 名称 + 大小/修改时间）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(entry: WsEntry, onClick: () -> Unit, onLongClick: () -> Unit) {
    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LeadingIconBadge(
                icon = if (entry.isDir) Icons.Default.List else Icons.Default.List,
                tint = if (entry.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    (if (entry.isDir) "目录" else formatSize(entry.size)) + " · " + formatTime(entry.mtime),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 字节 → 可读大小。 */
internal fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun formatTime(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))
