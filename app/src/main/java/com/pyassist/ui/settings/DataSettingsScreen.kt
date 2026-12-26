package com.pyassist.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.WorkspaceManager
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 存储与用量页：工作区位置摘要 + 云端用量（明细在 AI 引擎页）+ filesDir 顶层目录体积扫描
 * （IO 协程，结果缓存 60s，页内手动刷新）。备份与工作区位置的入口在设置主页「数据与存储」组直达。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataSettingsScreen(
    onBack: () -> Unit,
    onOpenAiEngine: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val ws = remember { entryPoint.workspaceManager() }

    var rootLabel by remember { mutableStateOf<String?>(null) }
    var usageHint by remember { mutableStateOf("统计意图解析/代码生成的云端 token 用量") }
    var storageRows by remember { mutableStateOf<List<Pair<String, Long>>?>(null) }
    var scanning by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            // 门面标签含 IPC（SAF 未映射根），体积扫描走 IO——同一协程内串行
            rootLabel = runCatching { ws.familyIo().rootLabel }.getOrNull()
                ?: ws.root().absolutePath
            usageHint = withContext(Dispatchers.IO) {
                if (File(context.filesDir, "ai_usage.jsonl").exists()) "已有云端调用记录（明细在 AI 引擎页）"
                else "暂无云端调用记录（首次调用后自动统计）"
            }
            if (StorageUsageScanner.expired()) {
                scanning = true
                storageRows = withContext(Dispatchers.IO) { StorageUsageScanner.scan(context.filesDir) }
                scanning = false
            }
        }
    }

    // 首进拉一次（缓存 60s 内直接吃缓存）
    LaunchedEffect(Unit) { refresh() }

    val scrollState = rememberScrollState()
    Scaffold(
        topBar = {
            LiquidTopBar(title = "存储与用量", onBack = onBack, scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(scrollState))
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .bottomBarScrollSink()
                .padding(bottom = com.pyassist.ui.theme.LiquidTabBarClearance)
        ) {
            SettingsContentScope {
                SettingsGroupHeader("概况")
                SettingsCard {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text("工作区位置", style = MaterialTheme.typography.titleMedium)
                        Text(
                            rootLabel ?: "读取中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                    // 用量明细与清零在 AI 引擎页（ai_usage.jsonl 统计区）
                    SettingsEntryRow(
                        title = "云端用量",
                        subtitle = usageHint,
                        icon = Icons.Default.Star,
                        onClick = onOpenAiEngine
                    )
                }

                SettingsGroupHeader("存储占用")
                SettingsCard {
                    val rows = storageRows
                    if (rows == null) {
                        Text(
                            if (scanning) "扫描中…" else "加载中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else if (rows.isEmpty()) {
                        Text(
                            "暂无可统计目录",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        rows.forEach { (name, size) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    StorageUsageScanner.formatSize(size),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                            TextButton(onClick = {
                                StorageUsageScanner.invalidate()
                                refresh()
                            }) { Text("刷新") }
                        }
                    }
                }
                Text(
                    "体积为应用内部目录的估算值（含脚本、模型、向量库等），缓存 60 秒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
}

/** filesDir 顶层目录体积扫描器：递归求和 + 60s 进程内缓存（best-effort，单目录失败跳过）。 */
private object StorageUsageScanner {

    @Volatile private var cachedAtMs: Long = 0
    @Volatile private var cached: List<Pair<String, Long>>? = null
    private const val CACHE_TTL_MS = 60_000

    fun expired(): Boolean = cached == null || System.currentTimeMillis() - cachedAtMs > CACHE_TTL_MS

    fun invalidate() { cachedAtMs = 0 }

    /** 扫描 filesDir 顶层（目录与散文件各一行），按体积降序。 */
    fun scan(filesDir: File): List<Pair<String, Long>> {
        cached?.let { if (!expired()) return it }
        val rows = filesDir.listFiles()?.mapNotNull { f ->
            runCatching { f.name to dirSize(f) }.getOrNull()
        }?.sortedByDescending { it.second }.orEmpty()
        cached = rows
        cachedAtMs = System.currentTimeMillis()
        return rows
    }

    private fun dirSize(f: File): Long {
        if (f.isFile) return f.length()
        return f.listFiles()?.sumOf { dirSize(it) } ?: 0L
    }

    /** 体积格式化（B/KB/MB/GB，一位小数）。 */
    fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / 1073741824.0)
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
