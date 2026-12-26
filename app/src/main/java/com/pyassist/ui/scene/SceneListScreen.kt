package com.pyassist.ui.scene

import android.widget.Toast
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import com.pyassist.ui.theme.LiquidGlassFab
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.pyassist.data.db.SceneEntity
import com.pyassist.scene.SceneAction
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 场景列表页：名称/图标/动作数 + 显式「运行」按钮（立即执行并 toast 结果摘要），
 * 点行进编辑页，删除按钮二次确认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SceneListScreen(
    onBack: () -> Unit,
    onEdit: (Long) -> Unit,
    viewModel: SceneViewModel = hiltViewModel()
) {
    val scenes by viewModel.scenes.collectAsState()
    val context = LocalContext.current
    var deleteTarget by remember { mutableStateOf<SceneEntity?>(null) }
    var runningIds by remember { mutableStateOf(setOf<Long>()) }

    Scaffold(
        topBar = { LiquidTopBar(title = "场景模式", onBack = onBack) },
        floatingActionButton = {
            LiquidGlassFab(
                text = "新建场景",
                onClick = { onEdit(0L) },
                icon = Icons.Default.Add,
                backdrop = com.pyassist.ui.theme.LocalLiquidGlassBackdrop.current
                    ?: com.kyant.backdrop.backdrops.emptyBackdrop()
            )
        }
    ) { padding ->
        if (scenes.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有场景", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "场景是一组动作的命名组合：脚本 / 面板卡 / 通知 / 事件，\n一键顺序执行，单个失败不中断后续",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(scenes, key = { it.id }) { scene ->
                    SceneRow(
                        scene = scene,
                        running = scene.id in runningIds,
                        onClick = { onEdit(scene.id) },
                        onRun = {
                            runningIds = runningIds + scene.id
                            viewModel.run(scene) { msg ->
                                runningIds = runningIds - scene.id
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        },
                        onDelete = { deleteTarget = scene }
                    )
                }
            }
        }
    }

    // 删除确认
    deleteTarget?.let { s ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除场景「${s.name}」？") },
            text = { Text("仅删除场景定义，动作引用的脚本/面板不受影响。此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(s.id); deleteTarget = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 单行场景：图标/名称/动作类型摘要 + 运行 + 删除。 */
@Composable
private fun SceneRow(
    scene: SceneEntity,
    running: Boolean,
    onClick: () -> Unit,
    onRun: () -> Unit,
    onDelete: () -> Unit
) {
    val actions = remember(scene.actionsJson) { SceneAction.parseList(scene.actionsJson) }
    ContentCard(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                scene.icon.ifBlank { "🎬" },
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(end = 12.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(scene.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${actions.size} 个动作" +
                        if (actions.isNotEmpty()) "：" + actions.joinToString(" → ") { SceneAction.labelOf(it.type) }
                        else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(12.dp).size(20.dp),
                    strokeWidth = 2.dp
                )
            } else {
                IconButton(onClick = onRun) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "运行", tint = MaterialTheme.colorScheme.primary)
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}
