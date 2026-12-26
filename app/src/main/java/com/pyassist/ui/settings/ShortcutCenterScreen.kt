package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.db.ScriptEntity
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 「快捷入口」管理页（Step 45）：集中管理快速设置磁贴（3 槽位）与桌面小组件的脚本绑定，
 * 附其他手动入口（桌面快捷方式/悬浮球/系统分享）的指引。磁贴未绑定点击也深链到本页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShortcutCenterScreen(
    onBack: () -> Unit,
    viewModel: ShortcutCenterViewModel = hiltViewModel()
) {
    val scripts by viewModel.scripts.collectAsState()
    val tileSlots by viewModel.tileSlots.collectAsState()
    val widgets by viewModel.widgets.collectAsState()

    /** 待改绑目标：first=槽位号或 widgetId，second=true 表示磁贴槽位。 */
    var pickerTarget by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }

    // 回到前台重扫一次小组件（可能在后台被添加/移除）
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) viewModel.reload()
            }
        )
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "快捷入口",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // ─── 快速设置磁贴 ───
            item { SettingsGroupHeader("快速设置磁贴") }
            items(tileSlots, key = { "tile_${it.first}" }) { (slot, scriptId) ->
                val script = scripts.firstOrNull { it.id == scriptId }
                EntryRow(
                    icon = Icons.Default.Build,
                    title = "磁贴 $slot",
                    subtitle = when {
                        scriptId <= 0 -> "未绑定，点按选择脚本"
                        script == null -> "绑定脚本加载中…"
                        else -> script.name
                    },
                    trailing = viewModel.lastRunText(scriptId),
                    onClick = { pickerTarget = slot to true }
                )
            }
            item {
                HintText("下拉状态栏 → 编辑快捷设置 → 把 PyAssist 磁贴拖进激活区（共 3 个槽位）。点按磁贴即运行绑定脚本；未绑定的磁贴点按会直接打开本页。")
            }

            // ─── 桌面小组件 ───
            item { SettingsGroupHeader("桌面小组件") }
            if (widgets.isEmpty()) {
                item {
                    HintText("还没有单脚本小组件：桌面长按空白处 → 小组件 → 找到 PyAssist → 拖出「脚本运行」，添加时会先让你选脚本。（另有「PyAssist 收藏」列表小组件：展示全部收藏脚本，无需绑定。）")
                }
            } else {
                items(widgets, key = { "widget_${it.first}" }) { (widgetId, scriptId) ->
                    val script = scripts.firstOrNull { it.id == scriptId }
                    EntryRow(
                        icon = Icons.Default.Home,
                        title = "小组件 #$widgetId",
                        subtitle = when {
                            scriptId <= 0 -> "未绑定，点按选择脚本"
                            script == null -> "绑定脚本加载中…"
                            else -> script.name
                        },
                        trailing = viewModel.lastRunText(scriptId),
                        onClick = { pickerTarget = widgetId to false }
                    )
                }
            }

            // ─── 更多入口（指引） ───
            item { SettingsGroupHeader("更多入口") }
            item {
                EntryRow(
                    icon = Icons.Default.Star,
                    title = "桌面快捷方式",
                    subtitle = "在 脚本 → 触发器 → 桌面快捷方式 添加，桌面图标一键运行",
                    trailing = null,
                    onClick = {}
                )
            }
            item {
                EntryRow(
                    icon = Icons.Default.Info,
                    title = "悬浮球",
                    subtitle = "在 设置 → 自动化能力 开启，全局悬浮一键运行",
                    trailing = null,
                    onClick = {}
                )
            }
            item {
                EntryRow(
                    icon = Icons.Default.Share,
                    title = "系统分享",
                    subtitle = "任意 App 分享文本/图片 → 选 PyAssist，弹窗选脚本接收",
                    trailing = null,
                    onClick = {}
                )
            }
        }
    }

    pickerTarget?.let { (id, isTile) ->
        val currentScriptId = if (isTile) {
            tileSlots.firstOrNull { it.first == id }?.second ?: -1L
        } else {
            widgets.firstOrNull { it.first == id }?.second ?: -1L
        }
        ScriptPickerDialog(
            title = if (isTile) "磁贴 $id 绑定脚本" else "小组件 #$id 绑定脚本",
            scripts = scripts,
            bound = currentScriptId > 0,
            onPick = { scriptId ->
                if (isTile) viewModel.bindTile(id, scriptId) else viewModel.bindWidget(id, scriptId)
                pickerTarget = null
            },
            onDismiss = { pickerTarget = null }
        )
    }
}

/** 绑定选择弹窗：脚本列表 + （已绑定时）解除绑定。 */
@Composable
private fun ScriptPickerDialog(
    title: String,
    scripts: List<ScriptEntity>,
    bound: Boolean,
    onPick: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (scripts.isEmpty() && !bound) {
                Text("还没有脚本，请先新建一个脚本")
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    if (bound) {
                        item(key = "unbind") {
                            Text(
                                "解除绑定",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(-1L) }
                                    .padding(vertical = 12.dp)
                            )
                            HorizontalDivider()
                        }
                    }
                    items(scripts, key = { it.id }) { script ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(script.id) }
                                .padding(vertical = 10.dp)
                        ) {
                            Text(script.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "运行 ${script.runCount} 次",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 入口行：图标 + 标题/说明 + 右侧上次运行摘要。 */
@Composable
private fun EntryRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailing: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (trailing != null) {
            Text(
                trailing,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 说明性小字段落。 */
@Composable
private fun HintText(text: String) {
    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
