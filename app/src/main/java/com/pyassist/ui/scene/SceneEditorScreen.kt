package com.pyassist.ui.scene

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.scene.SceneAction
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 场景编辑页：名称 + 图标（候选 emoji 点选）+ 动作列表（增删/上下移动/类型切换）。
 * 每动作按类型渲染编辑控件：script=脚本下拉+params JSON；panel_card=面板下拉+卡片 id/label；
 * notify=标题+内容；event=topic+data。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SceneEditorScreen(
    sceneId: Long,
    onBack: () -> Unit,
    viewModel: SceneViewModel = hiltViewModel()
) {
    val allScripts by viewModel.allScripts.collectAsState()
    val panels by viewModel.panels.collectAsState()

    var loaded by remember { mutableStateOf(sceneId <= 0L) }
    var name by remember { mutableStateOf("") }
    var icon by remember { mutableStateOf("") }
    var actions by remember { mutableStateOf(listOf<SceneAction>()) }

    // 编辑既有场景：加载一次填充表单
    LaunchedEffect(sceneId) {
        if (sceneId > 0) {
            viewModel.getScene(sceneId)?.let { s ->
                name = s.name
                icon = s.icon
                actions = SceneAction.parseList(s.actionsJson)
            }
            loaded = true
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = if (sceneId > 0) "编辑场景" else "新建场景",
                onBack = onBack,
                actions = {
                    TextButton(
                        enabled = name.isNotBlank() && actions.all { it.isValid() },
                        onClick = {
                            viewModel.save(
                                com.pyassist.data.db.SceneEntity(
                                    id = if (sceneId > 0) sceneId else 0,
                                    name = name.trim(),
                                    icon = icon,
                                    actionsJson = SceneAction.toJsonArray(actions),
                                    createdAt = 0, updatedAt = 0   // VM 落库时补齐
                                ),
                                onSaved = onBack
                            )
                        }
                    ) { Text("保存") }
                }
            )
        }
    ) { padding ->
        if (!loaded) return@Scaffold
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("场景名称") }, singleLine = true,
                placeholder = { Text("如：回家模式") },
                modifier = Modifier.fillMaxWidth()
            )

            // 图标：候选 emoji 点选（无=不显示图标）
            Text("图标", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ICON_CANDIDATES.forEach { e ->
                    val selected = icon == e
                    Text(
                        e.ifBlank { "无" },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clickable { icon = e }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
            }

            // 动作列表
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("动作（顺序执行，失败不中断）", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                TextButton(onClick = { actions = actions + SceneAction(SceneAction.TYPE_NOTIFY) }) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text("添加动作")
                }
            }
            if (actions.isEmpty()) {
                Text("还没有动作，点「添加动作」开始编排",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            actions.forEachIndexed { index, action ->
                ActionCard(
                    action = action,
                    allScripts = allScripts.map { it.id to it.name },
                    panels = panels,
                    onChange = { updated -> actions = actions.toMutableList().also { it[index] = updated } },
                    onMoveUp = if (index > 0) {
                        { actions = actions.toMutableList().also { it.add(index - 1, it.removeAt(index)) } }
                    } else null,
                    onMoveDown = if (index < actions.lastIndex) {
                        { actions = actions.toMutableList().also { it.add(index + 1, it.removeAt(index)) } }
                    } else null,
                    onDelete = { actions = actions.toMutableList().also { it.removeAt(index) } }
                )
            }
        }
    }
}

/** 图标候选（空串=无图标）。 */
private val ICON_CANDIDATES = listOf("", "🎬", "🌙", "☀️", "🏠", "🚗", "📢", "⏰", "🛠️")

/** 单个动作编辑卡：类型切换（LiquidSegmented）+ 类型专属控件 + 排序/删除。 */
@Composable
private fun ActionCard(
    action: SceneAction,
    allScripts: List<Pair<Long, String>>,
    panels: List<Pair<String, String>>,
    onChange: (SceneAction) -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onDelete: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LiquidSegmented(
                    options = SceneAction.ALL_TYPES.map { SceneAction.labelOf(it) },
                    selectedIndex = SceneAction.ALL_TYPES.indexOf(action.type).coerceAtLeast(0),
                    onSelect = { i ->
                        // 切类型重置字段（类型间字段不通用）
                        onChange(SceneAction(SceneAction.ALL_TYPES[i]))
                    },
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { onMoveUp?.invoke() }, enabled = onMoveUp != null) {
                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = "上移")
                }
                IconButton(onClick = { onMoveDown?.invoke() }, enabled = onMoveDown != null) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "下移")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "删除动作",
                        tint = MaterialTheme.colorScheme.error)
                }
            }
            when (action.type) {
                SceneAction.TYPE_SCRIPT -> {
                    DropdownField(
                        label = "脚本",
                        current = allScripts.firstOrNull { it.first == action.scriptId }?.second ?: "",
                        placeholder = "选择脚本",
                        options = allScripts.map { it.second },
                        onSelect = { name ->
                            onChange(action.copy(scriptId = allScripts.firstOrNull { it.second == name }?.first ?: 0))
                        }
                    )
                    OutlinedTextField(
                        value = action.params,
                        onValueChange = { onChange(action.copy(params = it)) },
                        label = { Text("参数（JSON 对象，可空）") },
                        placeholder = { Text("{\"key\":\"value\"}") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                SceneAction.TYPE_PANEL_CARD -> {
                    DropdownField(
                        label = "面板",
                        current = panels.firstOrNull { it.second == action.panel }?.first ?: action.panel,
                        placeholder = "选择面板",
                        options = panels.map { it.first },
                        onSelect = { display ->
                            onChange(action.copy(panel = panels.firstOrNull { it.first == display }?.second ?: display))
                        }
                    )
                    OutlinedTextField(
                        value = action.card,
                        onValueChange = { onChange(action.copy(card = it)) },
                        label = { Text("卡片 id 或 label") },
                        placeholder = { Text("如：light_main 或 主灯") },
                        supportingText = { Text("toggle 卡自动取反，action 卡直接执行") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                SceneAction.TYPE_NOTIFY -> {
                    OutlinedTextField(
                        value = action.title,
                        onValueChange = { onChange(action.copy(title = it)) },
                        label = { Text("通知标题") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    OutlinedTextField(
                        value = action.text,
                        onValueChange = { onChange(action.copy(text = it)) },
                        label = { Text("通知内容") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                SceneAction.TYPE_EVENT -> {
                    OutlinedTextField(
                        value = action.topic,
                        onValueChange = { onChange(action.copy(topic = it)) },
                        label = { Text("事件 topic") },
                        placeholder = { Text("如：home.arrived（支持中文）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    OutlinedTextField(
                        value = action.data,
                        onValueChange = { onChange(action.copy(data = it)) },
                        label = { Text("事件数据（可空）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

/** 下拉选择控件（GlassDropdownMenu + 触发文本；列表编辑通用）。 */
@Composable
private fun DropdownField(
    label: String,
    current: String,
    placeholder: String,
    options: List<String>,
    onSelect: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .padding(vertical = 10.dp)
        ) {
            Text(
                current.ifBlank { placeholder },
                style = MaterialTheme.typography.bodyLarge,
                color = if (current.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            Icon(Icons.Default.ArrowDropDown, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (options.isEmpty()) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("（暂无可选项）") }, onClick = { open = false })
            }
            options.forEach { opt ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(opt) },
                    onClick = { open = false; onSelect(opt) }
                )
            }
        }
    }
}
