package com.pyassist.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.SmartTaskTemplates
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「智能任务」管理页（工具页入口）：定时型智能任务（带 cron 的技能）的清单与运维——
 * 启停开关 / cron 人类可读 / 上次运行状态与时间 / 立即运行 / 删除；顶部「从模板创建」一键建 4 个常用任务。
 */
@Composable
fun SmartTaskScreen(
    onBack: () -> Unit,
    viewModel: SmartTaskViewModel = hiltViewModel()
) {
    val tasks by viewModel.tasks.collectAsState()
    val notice by viewModel.notice.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var pendingDelete by remember { mutableStateOf<SmartTaskViewModel.TaskUi?>(null) }

    notice?.let { msg ->
        LaunchedEffect(msg) {
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.consumeNotice()
        }
    }

    Scaffold(topBar = { LiquidTopBar(title = "智能任务", onBack = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = 16.dp, vertical = 8.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ─── 从模板创建（一键：技能 + cron 触发器自动同步排程） ───
            item {
                Text(
                    "从模板创建",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp, start = 4.dp)
                )
            }
            itemsIndexed(SmartTaskTemplates.ALL, key = { i, t -> "tpl_$i" }) { i, tpl ->
                ContentCard(
                    modifier = Modifier.fillMaxWidth().clickable { viewModel.createFromTemplate(i) }
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tpl.name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                tpl.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            SmartTaskTemplates.cronHuman(tpl.scheduleCron),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }

            // ─── 我的智能任务 ───
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    "我的任务 ${tasks.size}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp, start = 4.dp)
                )
            }
            if (tasks.isEmpty()) {
                item {
                    Text(
                        "还没有定时智能任务——点上面模板一键创建，或对助手说「沉淀为技能」并带 cron",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
                    )
                }
            }
            items(tasks, key = { it.row.skillId }) { task ->
                SmartTaskCard(
                    task = task,
                    onToggle = { enabled -> viewModel.setEnabled(task, enabled) },
                    onRunNow = { viewModel.runNow(task) },
                    onDelete = { pendingDelete = task }
                )
            }
        }
    }

    pendingDelete?.let { target ->
        GlassDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除智能任务「${target.row.name}」？") },
            text = { Text("技能与它的定时触发器将一并删除（历史运行记录保留）。此操作不可恢复。") },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(target)
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
}

/** 单个智能任务卡片：名称/cron 人类可读/启停开关/上次运行/立即运行/删除。 */
@Composable
private fun SmartTaskCard(
    task: SmartTaskViewModel.TaskUi,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onDelete: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(task.row.name, style = MaterialTheme.typography.titleSmall)
                    if (task.row.description.isNotBlank()) {
                        Text(
                            task.row.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Switch(checked = task.row.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    SmartTaskTemplates.cronHuman(task.row.cron),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        task.lastRunAt > 0 -> "上次 ${task.lastStatus ?: ""} " +
                            SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(task.lastRunAt))
                        task.row.lastFiredAt > 0 -> "上次触发 " +
                            SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(task.row.lastFiredAt))
                        else -> "从未运行"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (task.lastStatus != null && task.lastStatus != "SUCCESS")
                        MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = onRunNow) { Text("立即运行") }
                TextButton(onClick = onDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
