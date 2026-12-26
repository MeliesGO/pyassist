package com.pyassist.ui.tools

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 知识库页（E）：通用文档 → 向量库 → 可问答。
 * 导入（粘贴文本/本地文件 txt·md·pdf·epub/网页 URL）→ 段落切分+嵌入入 shared:kb；
 * 文档管理与语义搜索；agent/MCP 侧经 vdb_search(space=shared:kb) 天然可问。
 */
@Composable
fun KnowledgeBaseScreen(
    onBack: () -> Unit,
    onOpenSearch: (String) -> Unit = {},
    viewModel: KnowledgeBaseViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val docs by viewModel.docs.collectAsState()
    val importing by viewModel.importing.collectAsState()
    val message by viewModel.message.collectAsState()

    var query by remember { mutableStateOf("") }
    var showUrlDialog by remember { mutableStateOf(false) }
    var showTextDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<KnowledgeBaseViewModel.KbDoc?>(null) }

    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val name = runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                }
            }.getOrNull() ?: "导入文档.txt"
            viewModel.importFile(uri, name)
        }
    }

    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.consumeMessage()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "知识库",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.loadDocs() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // ─── 搜索（进独立检索结果页：可展开全文 + 出处） ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = query, onValueChange = { query = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text("问知识库：乡村振兴、增长率比较…") },
                                singleLine = true
                            )
                            Spacer(Modifier.width(8.dp))
                            GlassIconButton(onClick = {
                                if (query.isNotBlank()) onOpenSearch(query.trim())
                            }) {
                                Icon(Icons.Default.Search, contentDescription = "搜索",
                                    modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Text(
                            "搜索会打开结果页：全文可展开、带出处（文档/段号/题号）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 导入 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("导入文档", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "支持 txt / md / pdf / epub / 网页链接 / 粘贴文本；自动段落切分 + 语义嵌入",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        if (importing != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "正在导入「$importing」（大文档需几分钟）…",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ImportButton("粘文本") { showTextDialog = true }
                                ImportButton("选文件") {
                                    try {
                                        fileLauncher.launch("*/*")
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "无可用文件管理器", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                ImportButton("输网址") { showUrlDialog = true }
                            }
                        }
                    }
                }
            }

            // ─── 文档列表 ───
            item {
                Text(
                    "已导入 ${docs.size} 篇",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
            if (docs.isEmpty()) {
                item {
                    Text(
                        "还没有文档。导入后，AI 页/外部 AI 都能就这些内容问答",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
            items(docs, key = { it.docId }) { doc ->
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(doc.name, style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${doc.segments} 段 · ${doc.chars / 1000}k 字 · " +
                                    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                                        .format(Date(doc.importedAt * 1000)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (doc.source.isNotBlank()) {
                                Text(
                                    doc.source, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(onClick = { deleteTarget = doc }) {
                            Icon(Icons.Default.Delete, contentDescription = "删除",
                                tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    // ─── 网址导入对话框 ───
    if (showUrlDialog) {
        var url by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        GlassDialog(
            onDismissRequest = { showUrlDialog = false },
            title = { Text("从网址导入") },
            text = {
                Column {
                    OutlinedTextField(value = url, onValueChange = { url = it },
                        label = { Text("网址（http(s)://）") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = name, onValueChange = { name = it },
                        label = { Text("文档名（可空，自动取网址）") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (url.startsWith("http")) {
                        showUrlDialog = false
                        viewModel.importUrl(name.trim(), url.trim())
                    }
                }) { Text("导入") }
            },
            dismissButton = { TextButton(onClick = { showUrlDialog = false }) { Text("取消") } }
        )
    }

    // ─── 文本导入对话框 ───
    if (showTextDialog) {
        var name by remember { mutableStateOf("") }
        var text by remember { mutableStateOf("") }
        GlassDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text("粘贴文本导入") },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it },
                        label = { Text("文档名") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        label = { Text("正文（微信文章/笔记直接粘）") },
                        modifier = Modifier.height(160.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isNotBlank() && text.isNotBlank()) {
                        showTextDialog = false
                        viewModel.importText(name.trim(), text)
                    }
                }) { Text("导入") }
            },
            dismissButton = { TextButton(onClick = { showTextDialog = false }) { Text("取消") } }
        )
    }

    // ─── 删除确认 ───
    deleteTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除文档「${target.name}」？") },
            text = { Text("将从向量库删除全部 ${target.segments} 个分段（不可恢复），agent 与外部 AI 随即无法再检索到它。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    viewModel.deleteDoc(target)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun ImportButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Add, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(2.dp))
            Text(label, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}
