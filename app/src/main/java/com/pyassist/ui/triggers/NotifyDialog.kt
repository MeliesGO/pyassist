package com.pyassist.ui.triggers

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.notify.NotifyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 已装应用条目：包名 + 应用名（通知触发器配置弹窗多选用）。 */
data class InstalledApp(val packageName: String, val label: String)

/** 已装应用列表（通知配置弹窗多选用），按应用名排序；IO 线程读取 PackageManager。 */
suspend fun loadInstalledApps(ctx: Context): List<InstalledApp> = withContext(Dispatchers.IO) {
    val pm = ctx.packageManager
    val infos = if (android.os.Build.VERSION.SDK_INT >= 33) {
        pm.getInstalledApplications(android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION") pm.getInstalledApplications(0)
    }
    infos.map { InstalledApp(it.packageName, pm.getApplicationLabel(it).toString()) }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
}

/** 通知触发器列表摘要："全部应用"/"3 个应用" + 关键词 + 限频间隔。 */
fun notifySummary(config: NotifyConfig): String {
    val scope = if (config.packages.isEmpty()) "全部应用" else "${config.packages.size} 个应用"
    val kw = config.keyword?.takeIf { it.isNotBlank() }?.let { " · 关键词：$it" }.orEmpty()
    val interval = if (config.minIntervalSec > 0) " · 间隔≥${config.minIntervalSec}s" else ""
    return scope + kw + interval
}

/** 通知监听配置弹窗：已装应用多选（不选 = 全部应用）+ 关键词输入 + 最小触发间隔。触发器开关在列表项上。脚本触发器与工作流触发器共用。 */
@Composable
fun NotifyDialog(
    initial: TriggerEntity?,
    onLoadApps: suspend () -> List<InstalledApp>,
    onSave: (packages: List<String>, keyword: String, minIntervalSec: Int) -> Unit,
    onDismiss: () -> Unit
) {
    val initialConfig = remember(initial) { initial?.let { NotifyConfig.parse(it.configJson) } }
    var selected by remember { mutableStateOf(initialConfig?.packages?.toSet() ?: emptySet()) }
    var keyword by remember { mutableStateOf(initialConfig?.keyword.orEmpty()) }
    var minInterval by remember {
        mutableStateOf(initialConfig?.minIntervalSec?.takeIf { it > 0 }?.toString().orEmpty())
    }
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var searchQuery by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { apps = onLoadApps() }

    // 留空等同 0（不限）；非法输入禁止保存
    val minIntervalValue = minInterval.trim().ifEmpty { "0" }.toIntOrNull()?.takeIf { it >= 0 }

    // 按搜索词过滤应用列表
    val filteredApps = remember(apps, searchQuery) {
        val list = apps ?: return@remember null
        if (searchQuery.isBlank()) list
        else list.filter {
            it.label.contains(searchQuery, ignoreCase = true) ||
                it.packageName.contains(searchQuery, ignoreCase = true)
        }
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加通知监听" else "编辑通知监听") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    singleLine = true,
                    label = { Text("关键词（留空 = 不过滤）") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = minInterval,
                    onValueChange = { minInterval = it },
                    singleLine = true,
                    label = { Text("最小触发间隔（秒，0=不限）") },
                    isError = minIntervalValue == null,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "监听应用（不选 = 全部应用）：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // 搜索框
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    label = { Text("搜索应用名或包名") },
                    modifier = Modifier.fillMaxWidth()
                )
                val list = filteredApps
                if (apps == null) {
                    Text(
                        "加载应用列表中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (list.isNullOrEmpty()) {
                    Text(
                        if (searchQuery.isBlank()) "无应用" else "未找到匹配的应用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(modifier = Modifier.height(240.dp)) {
                        items(list, key = { it.packageName }) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selected = if (app.packageName in selected)
                                            selected - app.packageName
                                        else
                                            selected + app.packageName
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = app.packageName in selected,
                                    onCheckedChange = null
                                )
                                Column {
                                    Text(app.label, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    "通知监听需在系统设置中授权（设置页有入口）；本 App 自己的通知永远不会触发脚本。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = minIntervalValue != null,
                onClick = { onSave(selected.toList(), keyword, minIntervalValue ?: 0) }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
