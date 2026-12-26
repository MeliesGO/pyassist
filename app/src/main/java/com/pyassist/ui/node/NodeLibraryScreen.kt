package com.pyassist.ui.node

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import com.pyassist.ui.theme.LiquidGlassFab
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.pyassist.ui.theme.LiquidTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.NodeEntity
import com.pyassist.ui.theme.ContentCard
import org.json.JSONObject

/** 节点库页面：浏览/搜索/筛选已注册节点 + 创建自定义节点 + 节点规范。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NodeLibraryScreen(
    onBack: () -> Unit = {},
    viewModel: NodeLibraryViewModel = hiltViewModel()
) {
    val filteredNodes by viewModel.filteredNodes.collectAsState()
    val categories by viewModel.categories.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val selectedCategory by viewModel.selectedCategory.collectAsState()
    val message by viewModel.message.collectAsState()
    var detailNode by remember { mutableStateOf<NodeEntity?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showSpecDialog by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    // 主列表态提升：顶栏 scroll edge 进度源
    val nodeListState = androidx.compose.foundation.lazy.rememberLazyListState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "节点库",
                onBack = onBack,
                scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(nodeListState),
                actions = {
                    Box {
                        GlassIconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.Menu, contentDescription = "菜单",
                                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        GlassDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("创建自定义节点") },
                                onClick = { menuExpanded = false; showCreateDialog = true },
                                leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) }
                            )
                            DropdownMenuItem(
                                text = { Text("节点开发规范") },
                                onClick = { menuExpanded = false; showSpecDialog = true },
                                leadingIcon = { Icon(Icons.Default.Menu, contentDescription = null) }
                            )
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            LiquidGlassFab(
                text = "创建节点",
                onClick = { showCreateDialog = true },
                icon = Icons.Default.Add,
                backdrop = com.pyassist.ui.theme.LocalLiquidGlassBackdrop.current
                    ?: com.kyant.backdrop.backdrops.emptyBackdrop()
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 搜索框
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索节点...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true
            )

            // 分类筛选 Chips
            FlowRow(
                modifier = Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { viewModel.setSelectedCategory(null) },
                    label = { Text("全部") }
                )
                categories.forEach { category ->
                    FilterChip(
                        selected = selectedCategory == category,
                        onClick = { viewModel.setSelectedCategory(if (selectedCategory == category) null else category) },
                        label = { Text(category) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 节点列表
            LazyColumn(
                state = nodeListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredNodes, key = { it.id }) { node ->
                    NodeCard(
                        node = node,
                        onClick = { detailNode = node },
                        onDelete = if (!node.isBuiltIn) {
                            { viewModel.deleteNode(node.id) }
                        } else null
                    )
                }
            }
        }
    }

    // 详情弹窗
    detailNode?.let { node ->
        NodeDetailDialog(node = node, onDismiss = { detailNode = null })
    }

    // 创建自定义节点弹窗
    if (showCreateDialog) {
        CreateNodeDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name, category, nodeType, description, script, manifest ->
                viewModel.createNode(name, category, nodeType, description, script, manifest)
                showCreateDialog = false
            }
        )
    }

    // 节点规范弹窗
    if (showSpecDialog) {
        NodeSpecDialog(onDismiss = { showSpecDialog = false })
    }
}

@Composable
private fun NodeCard(node: NodeEntity, onClick: () -> Unit, onDelete: (() -> Unit)?) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        containerColor = when (node.nodeType) {
            "trigger" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            "control" -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
            "data" -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        }
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = node.category,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (onDelete != null) {
                    IconButton(onClick = { showDeleteConfirm = true }, modifier = Modifier.padding(start = 4.dp)) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "删除",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(0.dp)
                        )
                    }
                }
            }
            if (node.description.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = node.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            val portLabel = remember(node.manifestJson, node.isBuiltIn) {
                try {
                    val manifest = JSONObject(node.manifestJson)
                    val ports = manifest.optJSONObject("ports")
                    val inputs = ports?.optJSONArray("inputs")?.length() ?: 0
                    val outputs = ports?.optJSONArray("outputs")?.length() ?: 0
                    "输入: $inputs  输出: $outputs  ${if (node.isBuiltIn) "· 内置" else "· 自定义"}"
                } catch (_: Exception) { "" }
            }
            if (portLabel.isNotEmpty()) {
                Text(
                    text = portLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }

    if (showDeleteConfirm) {
        GlassDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除节点") },
            text = { Text("确定删除「${node.name}」？使用此节点的工作流将受影响。") },
            confirmButton = {
                TextButton(onClick = { onDelete?.invoke(); showDeleteConfirm = false }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun NodeDetailDialog(node: NodeEntity, onDismiss: () -> Unit) {
    val portInfo = try {
        val manifest = JSONObject(node.manifestJson)
        val ports = manifest.optJSONObject("ports")
        val inputs = ports?.optJSONArray("inputs")
        val outputs = ports?.optJSONArray("outputs")

        buildString {
            appendLine("【输入端口】")
            if (inputs != null && inputs.length() > 0) {
                for (i in 0 until inputs.length()) {
                    val p = inputs.getJSONObject(i)
                    val req = if (p.optBoolean("required", false)) " *" else ""
                    appendLine("  ${p.getString("id")}: ${p.optString("type", "any")}$req")
                }
            } else {
                appendLine("  （无）")
            }
            appendLine()
            appendLine("【输出端口】")
            if (outputs != null && outputs.length() > 0) {
                for (i in 0 until outputs.length()) {
                    val p = outputs.getJSONObject(i)
                    appendLine("  ${p.getString("id")}: ${p.optString("type", "any")}")
                }
            } else {
                appendLine("  （无）")
            }
        }
    } catch (_: Exception) { "解析失败" }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(node.name) },
        text = {
            Column {
                Text(node.description, style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(12.dp))
                Text(portInfo, style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "类型: ${node.nodeType}  ${if (node.isBuiltIn) "内置" else "自定义"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
                if (!node.isBuiltIn) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "脚本路径: ${node.scriptPath}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

// ══════════════════════════════════════════════════════════════
// 创建自定义节点弹窗
// ══════════════════════════════════════════════════════════════

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateNodeDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, category: String, nodeType: String, description: String, script: String, manifest: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("自定义") }
    var nodeType by remember { mutableStateOf("action") }
    var description by remember { mutableStateOf("") }
    var inputsJson by remember { mutableStateOf("""[{"id":"input","label":"输入","type":"any","required":true}]""") }
    var outputsJson by remember { mutableStateOf("""[{"id":"result","label":"结果","type":"any"}]""") }
    var scriptContent by remember { mutableStateOf("def run(inputs, config, ctx):\n    \"\"\"节点逻辑\"\"\"\n    value = inputs.get(\"input\", \"\")\n    return {\"result\": value}\n") }
    var showError by remember { mutableStateOf<String?>(null) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("创建自定义节点") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("节点名称 *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("如：天气查询") }
                )

                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("分类") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("自定义") }
                )

                // 节点类型选择
                Text("节点类型", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("action" to "动作", "trigger" to "触发器", "control" to "控制", "data" to "数据").forEach { (type, label) ->
                        FilterChip(
                            selected = nodeType == type,
                            onClick = { nodeType = type },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("描述") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = inputsJson,
                    onValueChange = { inputsJson = it },
                    label = { Text("输入端口 (JSON)") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    maxLines = 4
                )

                OutlinedTextField(
                    value = outputsJson,
                    onValueChange = { outputsJson = it },
                    label = { Text("输出端口 (JSON)") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    maxLines = 4
                )

                OutlinedTextField(
                    value = scriptContent,
                    onValueChange = { scriptContent = it },
                    label = { Text("Python 脚本 *") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    maxLines = 15
                )

                if (showError != null) {
                    Text(showError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (name.isBlank()) {
                        showError = "请输入节点名称"
                        return@TextButton
                    }
                    if (scriptContent.isBlank()) {
                        showError = "请输入 Python 脚本"
                        return@TextButton
                    }
                    try {
                        // 验证 JSON 格式
                        org.json.JSONArray(inputsJson)
                        org.json.JSONArray(outputsJson)
                    } catch (e: Exception) {
                        showError = "端口 JSON 格式错误: ${e.message}"
                        return@TextButton
                    }

                    val manifest = JSONObject()
                        .put("id", "node_${name.replace(" ", "_")}")
                        .put("name", name)
                        .put("category", category.ifEmpty { "自定义" })
                        .put("nodeType", nodeType)
                        .put("description", description)
                        .put("ports", JSONObject()
                            .put("inputs", org.json.JSONArray(inputsJson))
                            .put("outputs", org.json.JSONArray(outputsJson))
                        )
                        .put("config", JSONObject().put("fields", org.json.JSONArray()))
                        .toString()

                    onCreate(name, category.ifEmpty { "自定义" }, nodeType, description, scriptContent, manifest)
                },
                enabled = name.isNotBlank() && scriptContent.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

// ══════════════════════════════════════════════════════════════
// 节点规范弹窗
// ══════════════════════════════════════════════════════════════

@Composable
private fun NodeSpecDialog(onDismiss: () -> Unit) {
    val runFuncCode = "def run(inputs: dict, config: dict, ctx) -> dict:\n" +
        "    # inputs: 上游连线传入的数据\n" +
        "    # config: 用户在属性面板填写的配置\n" +
        "    # ctx:    运行时上下文\n" +
        "    # 返回:   输出字典（key 与输出端口 id 对应）\n" +
        "    value = inputs.get(\"input\", \"\")\n" +
        "    return {\"result\": value}"

    val manifestCode = "{\n" +
        "  \"id\": \"node_xxx\",\n" +
        "  \"name\": \"显示名\",\n" +
        "  \"category\": \"分类\",\n" +
        "  \"nodeType\": \"action\",\n" +
        "  \"ports\": {\n" +
        "    \"inputs\": [\n" +
        "      {\"id\": \"city\", \"label\": \"城市\", \"type\": \"string\", \"required\": true}\n" +
        "    ],\n" +
        "    \"outputs\": [\n" +
        "      {\"id\": \"temperature\", \"label\": \"温度\", \"type\": \"float\"}\n" +
        "    ]\n" +
        "  },\n" +
        "  \"config\": {\n" +
        "    \"fields\": [\n" +
        "      {\"key\": \"timeout\", \"label\": \"超时\", \"type\": \"number\", \"default\": \"10\"}\n" +
        "    ]\n" +
        "  }\n" +
        "}"

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("节点开发规范") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("每个节点是一个 Python 脚本，必须导出 run 函数：", style = MaterialTheme.typography.bodySmall)
                SpecCodeBlock(runFuncCode)

                Text("manifest JSON 结构：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                SpecCodeBlock(manifestCode)

                Text("字段类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                SpecCodeBlock("text / number / select / boolean / code")

                Text("节点类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                SpecCodeBlock("action / trigger / control / data")

                Text("端口类型：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                SpecCodeBlock("string / int / float / boolean / dict / list / any")

                Text("ctx 上下文方法：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("ctx.log(msg) - 输出日志", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.get_var(key) - 读工作流变量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.set_var(key, val) - 写工作流变量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ctx.node_outputs[node_id] - 读其他节点输出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("pyassist 包可用 API：", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Text("from pyassist import notify, toast, clipboard, tts, device", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("from pyassist import accessibility, apps, media, comm, bt", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("from pyassist import sound, popup", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    )
}

@Composable
private fun SpecCodeBlock(code: String) {
    Text(
        text = code,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            .padding(8.dp)
    )
}
