package com.pyassist.ui.skills

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Star
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import com.pyassist.ui.theme.LiquidGlassFab
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.SkillEntity
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Skill 管理页：agent 任务模板的列表 + 启停 + 编辑 + 删除。
 * Skill = 名称/触发词/指令模板/工具白名单，agent 执行时注入并按白名单约束工具面。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillListScreen(
    onBack: () -> Unit,
    viewModel: SkillViewModel = hiltViewModel()
) {
    val skills by viewModel.skills.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var editTarget by remember { mutableStateOf<SkillEntity?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SkillEntity?>(null) }
    var showBuiltin by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    // 技能包文件导入（.md/.json）
    val importLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { viewModel.importFromFile(it, context) } }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "技能管理",
                onBack = onBack,
                actions = {
                    // AI 编写指南（PyAssist Skill 全文；从脚本页 ⋮ 收敛到技能管理）
                    GlassIconButton(onClick = { showGuide = true }) {
                        Icon(Icons.Default.Info, contentDescription = "AI 编写指南",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 导入技能包（SKILL.md / JSON 组合包，按内容自适应）
                    TextButton(onClick = {
                        try {
                            importLauncher.launch("*/*")
                        } catch (_: Exception) {
                        }
                    }) { Text("导入") }
                    // 内置技能模板（assets/skills）：一键导入开发助手
                    if (viewModel.builtinSkills.isNotEmpty()) {
                        GlassIconButton(onClick = { showBuiltin = true }) {
                            Icon(Icons.Default.Star, contentDescription = "内置技能模板",
                                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            LiquidGlassFab(
                text = "新建技能",
                onClick = { editTarget = null; showEditor = true },
                icon = Icons.Default.Add,
                backdrop = com.pyassist.ui.theme.LocalLiquidGlassBackdrop.current
                    ?: com.kyant.backdrop.backdrops.emptyBackdrop()
            )
        }
    ) { padding ->
        if (skills.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有技能", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "技能是可复用的任务模板：起个名字、写好指令模板、配好触发词，\n对伊迪丝说出触发词即按模板执行",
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
                item {
                    // 技能自生长候选池（state.db state_kv[skill_candidates] 只读，best-effort）
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    val cand = remember {
                        runCatching {
                            val arr = org.json.JSONArray(
                                com.pyassist.data.StateStore.get(ctx).getJson(
                                    com.pyassist.data.StateStore.domainSkillCandidates(),
                                    com.pyassist.data.StateStore.skillCandidatesFile(ctx),
                                    "[]"
                                )
                            )
                            var pending = 0
                            val top = ArrayList<String>()
                            (0 until arr.length()).forEach { i ->
                                val c = arr.optJSONObject(i) ?: return@forEach
                                if (c.optString("status") == "pending") {
                                    pending++
                                    if (top.size < 3) top.add("「%s」×%d".format(c.optString("task").take(16), c.optInt("hits", 1)))
                                }
                            }
                            pending to top
                        }.getOrDefault(Pair(0, emptyList<String>()))
                    }
                    if (cand.first > 0 || cand.second.isNotEmpty()) {
                        com.pyassist.ui.theme.ContentCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text("生长候选池（${cand.first} 条待编译）", style = MaterialTheme.typography.titleSmall)
                                cand.second.forEach {
                                    Text("· $it", style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("夜间 22:00 自动编译为技能（永不回退门把关）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                items(skills, key = { it.id }) { skill ->
                    SkillRow(
                        skill = skill,
                        onToggle = { viewModel.setEnabled(skill.id, it) },
                        onEdit = { editTarget = skill; showEditor = true },
                        onExport = { viewModel.exportSkill(skill.id, context) },
                        onDelete = { deleteTarget = skill }
                    )
                }
            }
        }
    }

    // 编辑器弹窗
    if (showEditor) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        SkillEditorDialog(
            initial = editTarget,
            allScripts = viewModel.allScripts.collectAsState().value,
            onDismiss = { showEditor = false },
            onSave = { viewModel.save(it); showEditor = false },
            onRollback = if (editTarget != null && editTarget!!.backupJson.isNotBlank()) {
                {
                    viewModel.rollback(editTarget!!.id) { ok ->
                        android.widget.Toast.makeText(
                            ctx, if (ok) "已回滚到上一版" else "回滚失败", android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    showEditor = false
                }
            } else null
        )
    }

    // 内置模板导入对话框
    if (showGuide) {
        SkillGuideDialog(onDismiss = { showGuide = false })
    }

    if (showBuiltin) {
        GlassDialog(
            onDismissRequest = { showBuiltin = false },
            title = { Text("内置技能模板") },
            text = {
                Column {
                    Text("一键导入开发助手（已导入的同名技能自动跳过）：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    viewModel.builtinSkills.forEach { (asset, name) ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { viewModel.importBuiltin(asset, context); showBuiltin = false }
                                .padding(vertical = 10.dp)
                        ) { Text("· $name") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showBuiltin = false }) { Text("关闭") } }
        )
    }

    // 删除确认
    deleteTarget?.let { s ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除技能「${s.name}」？") },
            text = { Text("删除后 agent 将不再按此模板执行，此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(s.id); deleteTarget = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 单行 skill：名称/描述/触发词/工具白名单数 + 启停 + 编辑/删除。 */
@Composable
private fun SkillRow(
    skill: SkillEntity,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(skill.name, style = MaterialTheme.typography.titleSmall)
                    if (skill.triggerPhrase.isNotBlank()) {
                        StatusChip(
                            "触发词「${skill.triggerPhrase}」",
                            MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
                if (skill.description.isNotBlank()) {
                    Text(
                        skill.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                }
                val tools = skill.allowedToolsJson
                Text(
                    "v${skill.version}" + (if (tools.isBlank()) " · 全部工具" else " · 限定 ${parseToolCount(tools)} 个工具"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = "编辑", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // 导出组合包（C2：模板+附带脚本 → JSON 文件分享）；icons-core 无 Share 图标，用文字按钮
            TextButton(onClick = onExport) { Text("导出") }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
            }
            Switch(checked = skill.enabled, onCheckedChange = onToggle)
        }
    }
}

private fun parseToolCount(json: String): Int = try {
    org.json.JSONArray(json).length()
} catch (_: Exception) {
    0
}

/** 技能编辑器弹窗：名称/描述/触发词/指令模板/工具白名单（逗号分隔）+ 有历史时可回滚。 */
@Composable
private fun SkillEditorDialog(
    initial: SkillEntity?,
    allScripts: List<com.pyassist.data.db.ScriptEntity>,
    onDismiss: () -> Unit,
    onSave: (SkillEntity) -> Unit,
    onRollback: (() -> Unit)? = null
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var description by remember { mutableStateOf(initial?.description ?: "") }
    var triggerPhrase by remember { mutableStateOf(initial?.triggerPhrase ?: "") }
    var promptTemplate by remember { mutableStateOf(initial?.promptTemplate ?: "") }
    var toolsInput by remember {
        mutableStateOf(
            initial?.allowedToolsJson?.let {
                try {
                    val arr = org.json.JSONArray(it)
                    (0 until arr.length()).joinToString(", ") { i -> arr.optString(i) }
                } catch (_: Exception) { "" }
            } ?: ""
        )
    }
    var scheduleCron by remember { mutableStateOf(initial?.scheduleCron ?: "") }
    // 附带脚本（C2 组合包）：选中的脚本 id 集
    var bundledIds by remember {
        mutableStateOf(
            initial?.bundledScriptsJson?.let { json ->
                try {
                    val arr = org.json.JSONArray(json)
                    (0 until arr.length()).mapNotNull { arr.getJSONObject(it).optLong("scriptId").takeIf { id -> id > 0 } }.toSet()
                } catch (_: Exception) { emptySet() }
            } ?: emptySet()
        )
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建技能" else "编辑技能") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("技能名称") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description, onValueChange = { description = it },
                    label = { Text("描述（干什么用）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = triggerPhrase, onValueChange = { triggerPhrase = it },
                    label = { Text("触发词（可选，说出即命中）") }, singleLine = true,
                    placeholder = { Text("如：每日晨报") },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = promptTemplate, onValueChange = { promptTemplate = it },
                    label = { Text("指令模板") },
                    placeholder = { Text("如：汇总今日日程和天气，用一句话播报。{{城市}} 会被用户输入替换") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = toolsInput, onValueChange = { toolsInput = it },
                    label = { Text("工具白名单（可选，逗号分隔）") },
                    placeholder = { Text("如：list_scripts, run_script；留空=全部工具") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = scheduleCron, onValueChange = { scheduleCron = it },
                    label = { Text("定时触发 cron（可选，后台自动执行）") },
                    placeholder = { Text("如：0 8 * * *（每天 8 点）") },
                    supportingText = { Text("留空=仅手动/语音触发；填了到点自动跑（静默执行，结果进运行日志）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                // 附带脚本（C2 组合包）：选中的脚本随 skill 导出分享，导入方自动建脚本
                Text(
                    "附带脚本（可选，分享时一并打包）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    allScripts.take(8).forEach { s ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(
                                checked = s.id in bundledIds,
                                onCheckedChange = { checked ->
                                    bundledIds = if (checked) bundledIds + s.id else bundledIds - s.id
                                }
                            )
                            Text(
                                s.name, style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.clickable {
                                    bundledIds = if (s.id in bundledIds) bundledIds - s.id else bundledIds + s.id
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                if (onRollback != null) {
                    TextButton(onClick = onRollback) { Text("回滚上一版", color = MaterialTheme.colorScheme.tertiary) }
                }
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        val toolsJson = toolsInput.split(",", "，")
                            .map { it.trim() }.filter { it.isNotEmpty() }
                            .let { list -> if (list.isEmpty()) "" else org.json.JSONArray(list).toString() }
                        val bundledJson = if (bundledIds.isEmpty()) "" else
                            org.json.JSONArray().apply {
                                bundledIds.forEach { id -> put(org.json.JSONObject().put("scriptId", id)) }
                            }.toString()
                        onSave(
                            (initial ?: SkillEntity(name = "")).copy(
                                name = name.trim(), description = description.trim(),
                                triggerPhrase = triggerPhrase.trim(),
                                promptTemplate = promptTemplate.trim(),
                                allowedToolsJson = toolsJson,
                                scheduleCron = scheduleCron.trim(),
                                bundledScriptsJson = bundledJson
                            )
                        )
                    }
                ) { Text("保存") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** AI 编写指南弹窗：展示 assets/pyassist_skill.md 全文，支持一键复制（贴到手机 AI 软件里写脚本）。 */
@Composable
internal fun SkillGuideDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf("加载中…") }
    LaunchedEffect(Unit) {
        text = withContext(Dispatchers.IO) {
            runCatching {
                context.assets.open("pyassist_skill.md").bufferedReader().use { it.readText() }
            }.getOrDefault("（指南文件缺失）")
        }
    }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("AI 编写指南（PyAssist Skill）") },
        text = {
            SelectionContainer {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxHeight(0.7f)
                        .verticalScroll(rememberScrollState())
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(text))
                android.widget.Toast.makeText(context, "已复制全文，去 AI 软件里粘贴吧", android.widget.Toast.LENGTH_SHORT).show()
            }) { Text("复制全文") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

