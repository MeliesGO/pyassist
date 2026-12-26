package com.pyassist.webapp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.schedule.ScheduleConfig
import com.pyassist.trigger.schedule.ScheduleCoordinator
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WebApp 定时运行对话框：容器内 .py/.js 脚本挂 SCHEDULE 触发器（targetType=WEBAPP + targetPath=容器相对路径）。
 * 触发链：AlarmReceiver/ScheduleWorker 按 targetType 分流 TriggerManager.fireWebapp → 容器状态上下文注入。
 * 列表实时流（observeForWebapp），增删改启停后 ScheduleCoordinator.apply 重排程。
 */
@Composable
fun WebAppTriggersDialog(appId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ep = remember { EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java) }
    val triggerDao = remember { ep.triggerDao() }
    val calc = remember { ep.nextRunCalculator() }

    // 容器脚本候选（.py/.js 文本文件）
    val scriptFiles = remember(appId) {
        listEditableFiles(WebAppStore.appDir(context, appId))
            .filter { it.endsWith(".py") || it.endsWith(".js") }
    }

    val triggers by remember(appId) {
        triggerDao.observeForWebapp("webapps/$appId/")
    }.collectAsState(initial = null)

    var selFile by remember { mutableStateOf(scriptFiles.firstOrNull() ?: "") }
    var fileMenu by remember { mutableStateOf(false) }
    var cron by remember { mutableStateOf("0 * * * *") }
    var lowPower by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("定时运行 · $appId") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // 现有触发器
                val list = triggers
                if (list == null) {
                    Text("读取中…", style = MaterialTheme.typography.bodySmall)
                } else {
                    if (list.isEmpty()) {
                        Text("还没有定时任务", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    list.forEach { t ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(t.targetPath.substringAfter("webapps/$appId/"),
                                    style = MaterialTheme.typography.bodySmall)
                                val cfg = ScheduleConfig.parse(t.configJson)
                                Text(
                                    "cron: ${cfg?.cron ?: "?"} · 下次: ${fmtTs(t.nextRunAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = t.enabled,
                                onCheckedChange = { on ->
                                    scope.launch(Dispatchers.IO) {
                                        triggerDao.update(t.copy(enabled = on))
                                        ScheduleCoordinator.apply(context, t.copy(enabled = on), calc)
                                    }
                                }
                            )
                            IconButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    ScheduleCoordinator.cancel(context, t.id)
                                    triggerDao.delete(t)
                                }
                            }) {
                                Icon(Icons.Default.Delete, "删除", modifier = Modifier.padding(2.dp))
                            }
                        }
                    }
                }

                // 新增表单
                Text("新增定时任务", style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { fileMenu = true }, modifier = Modifier.weight(1f)) {
                        Text(selFile.ifBlank { "选择脚本" }, maxLines = 1,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    GlassDropdownMenu(expanded = fileMenu, onDismissRequest = { fileMenu = false }) {
                        scriptFiles.forEach { f ->
                            DropdownMenuItem(text = { Text(f) }, onClick = { selFile = f; fileMenu = false })
                        }
                    }
                }
                OutlinedTextField(
                    value = cron, onValueChange = { cron = it; error = null },
                    label = { Text("cron（分 时 日 月 周）") },
                    supportingText = { Text("如 0 9 * * * = 每天 9 点；*/30 * * * * = 每 30 分钟") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("省电模式（WorkManager 低精度）", style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f))
                    Switch(checked = lowPower, onCheckedChange = { lowPower = it })
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(
                    onClick = {
                        if (selFile.isBlank()) {
                            error = "先选脚本"
                            return@TextButton
                        }
                        // calc.eval 是挂起函数：校验与落库都在协程里，完成回主线程关弹窗
                        scope.launch(Dispatchers.IO) {
                            val eval = calc.eval(cron.trim())
                            if (!eval.valid) {
                                error = "cron 表达式不合法"
                                return@launch
                            }
                            val entity = TriggerEntity(
                                scriptId = 0, type = TriggerManager.TYPE_SCHEDULE,
                                configJson = ScheduleConfig(cron.trim(), lowPower).toJson(),
                                enabled = true, targetType = "WEBAPP",
                                targetPath = "webapps/$appId/$selFile",
                                createdAt = System.currentTimeMillis()
                            )
                            val id = triggerDao.insert(entity)
                            ScheduleCoordinator.apply(context, entity.copy(id = id), calc)
                            withContext(Dispatchers.Main) { onDismiss() }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                ) { Text("添加") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

private fun fmtTs(ts: Long): String =
    if (ts <= 0) "未排程"
    else SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ts))
