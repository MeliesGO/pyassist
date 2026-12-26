package com.pyassist.ui.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * AI 聊天页技能快捷面板（AiChatScreen 拆分件）：✨ 底部弹层，分组快捷入口。
 * 窗口 1 = 技能（我的技能 + 内置分类），窗口 2 = MCP 服务工具快捷方式（inputSchema → ParamForm）。
 * 技能项副标题带触发词；MCP 工具清单空表视为加载失败、不缓存，展开态给重试入口。
 */

/** 我的技能投影（✨ 面板与抽屉共用）：启用且模板非空。纯函数，单测直调。 */
internal fun activeSkills(skills: List<com.pyassist.data.db.SkillEntity>): List<com.pyassist.data.db.SkillEntity> =
    skills.filter { it.enabled && it.promptTemplate.isNotBlank() }

/** 技能项：图标（PanelIcons 矢量键名）+ 名称 + 提示词模板。 */
private data class SkillEntry(val icon: String, val name: String, val prompt: String)

/** 技能分类（图标用 PanelIcons 矢量键名，禁 emoji）。 */
private data class SkillCategory(val icon: String, val name: String, val skills: List<SkillEntry>)

/** 技能分类（主流 AI 应用分类 + PyAssist 自动化特色；图标全部用 PanelIcons 矢量键名，禁 emoji）。 */
private val SKILL_CATEGORIES = listOf(
    SkillCategory("bolt", "自动化", listOf(
        SkillEntry("bolt", "写脚本", "帮我写一个脚本，"),
        SkillEntry("clock", "定时任务", "帮我设置一个定时任务："),
        SkillEntry("robot", "自动化", "帮我设置一个自动化："),
        SkillEntry("grid", "做面板", "帮我做一个控制面板：")
    )),
    SkillCategory("palette", "创作", listOf(
        SkillEntry("sparkle", "写文案", "帮我写一段"),
        SkillEntry("antenna", "翻译", "翻译成英文："),
        SkillEntry("chart", "总结", "帮我总结："),
        SkillEntry("bulb", "点子", "帮我想想：")
    )),
    SkillCategory("star", "学习", listOf(
        SkillEntry("sun", "解释概念", "用简单的语言解释："),
        SkillEntry("sparkle", "学新知", "教我"),
        SkillEntry("robot", "答疑", "我不明白")
    )),
    SkillCategory("phone", "设备", listOf(
        SkillEntry("chart", "查状态", "查看我的设备状态、电量和正在运行的脚本"),
        SkillEntry("plug", "查配对", "查看我配对了哪些设备，都在线吗"),
        SkillEntry("grid", "找脚本", "我的脚本里有没有关于"),
        SkillEntry("wrench", "装依赖", "帮我安装 Python 包 ")
    ))
)

/** 快捷面板分组（可扩展架构：加分组 = 此表加一行 + SkillPanelSheet 内容 when 加一分支）。 */
private data class QuickPanelGroup(val key: String, val title: String, val icon: String)

/** 分组登记表：窗口 1 = 技能快捷入口（已有全部），窗口 2 = MCP 服务快捷方式；后续分组往后排即可。 */
private val QUICK_PANEL_GROUPS = listOf(
    QuickPanelGroup("skills", "技能", "sparkle"),
    QuickPanelGroup("mcp", "MCP 服务", "plug")
)

/** 技能快捷面板（底部弹层）：分组切换 + 对应分组内容；点按填充提示词，长按直接发送。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillPanelSheet(onOpenSkills: () -> Unit, onPick: (String) -> Unit, onSend: (String) -> Unit, onDismiss: () -> Unit) {
    var selectedGroup by remember { mutableStateOf(QUICK_PANEL_GROUPS.first().key) }
    com.pyassist.ui.theme.GlassModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
            Text(
                "快捷入口",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                "点按填词到输入框，长按直接发送",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 10.dp)
            )
            // 分组切换（可扩展：分组多了这一行横向滚动即可）
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(bottom = 12.dp)
            ) {
                QUICK_PANEL_GROUPS.forEach { g ->
                    val selected = g.key == selectedGroup
                    com.pyassist.ui.theme.GlassChip(
                        onClick = { selectedGroup = g.key },
                        selected = selected
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.pyassist.ui.panel.PanelGlyph(
                                g.icon, size = 14.dp,
                                tint = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                g.title,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }
                    }
                }
            }
            when (selectedGroup) {
                "mcp" -> McpPanelContent(onPick, onSend)
                else -> SkillsPanelContent(onOpenSkills, onPick, onSend)
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

/** 窗口 1：技能分类网格——「我的技能」（用户自建，SkillDao 实时订阅）置顶 + 内置分类。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SkillsPanelContent(onOpenSkills: () -> Unit, onPick: (String) -> Unit, onSend: (String) -> Unit) {
    val context = LocalContext.current
    val skillDao = remember {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
        ).skillDao()
    }
    val userSkills by skillDao.observeAll().collectAsState(initial = emptyList())
    val mySkills = activeSkills(userSkills)   // 与 AI 中枢抽屉同一投影（activeSkills）
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 我的技能（用户自建技能，提示词模板一键填入/直发）
        if (mySkills.isNotEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)) {
                    com.pyassist.ui.panel.PanelGlyph(
                        "star", size = 16.dp,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "我的技能",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
            items(mySkills.chunked(2)) { rowSkills ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    rowSkills.forEach { skill ->
                        com.pyassist.ui.theme.GlassChip(
                            onClick = { onPick(skill.promptTemplate) },
                            onLongClick = { onSend(skill.promptTemplate) },
                            selected = true,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                com.pyassist.ui.panel.PanelGlyph(
                                    "star", size = 18.dp,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Column(modifier = Modifier.padding(start = 8.dp)) {
                                    Text(
                                        skill.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    // B17：副标题显示触发词（如有），可发现性兜底
                                    if (skill.triggerPhrase.isNotBlank()) {
                                        Text(
                                            skill.triggerPhrase,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (rowSkills.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        SKILL_CATEGORIES.forEach { category ->
            item {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)) {
                    // 分类图标：矢量（PanelIcons）
                    com.pyassist.ui.panel.PanelGlyph(
                        category.icon, size = 16.dp,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        category.name,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
            items(category.skills.chunked(2)) { rowSkills ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    rowSkills.forEach { skill ->
                        com.pyassist.ui.theme.GlassChip(
                            onClick = { onPick(skill.prompt) },
                            onLongClick = { onSend(skill.prompt) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // 技能图标：矢量（PanelIcons），主题色弱染色
                                com.pyassist.ui.panel.PanelGlyph(
                                    skill.icon, size = 18.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    skill.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }
                    }
                    if (rowSkills.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        // 管理入口（P2 技能打通：快捷面板只留快捷，管理收敛到技能管理页）
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenSkills)
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "管理技能 ›",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "新建 / 编辑 / 触发词 / 定时",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 窗口 2：MCP 服务快捷方式。已登记且启用的服务 → 展开拉取其工具清单（McpClientStore.listTools，
 * 结果会话内缓存；空表视为加载失败不缓存，展开态显示「加载失败 · 重试」重新拉取）；无参数工具
 * 点按直接填词/长按直发；带参数工具弹出参数表单（inputSchema → ParamForm），填完生成完整指令直接发送。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun McpPanelContent(onPick: (String) -> Unit, onSend: (String) -> Unit) {
    val context = LocalContext.current
    val servers = remember { com.pyassist.webide.McpClientStore.list(context).filter { it.enabled } }
    val scope = rememberCoroutineScope()
    // serverName → 工具表：键缺失=未加载/加载失败（B11：空表视为失败、不缓存）、value==null=加载中、非空=成功
    var toolsByServer by remember { mutableStateOf<Map<String, List<com.pyassist.webide.McpClientStore.McpToolInfo>?>>(emptyMap()) }
    // 拉取失败（含空表）的服务名集合：展开态显示「加载失败 · 重试」
    var failedServers by remember { mutableStateOf<Set<String>>(emptySet()) }
    var expandedServer by remember { mutableStateOf<String?>(null) }
    // 参数表单对话框状态：非空 = 正在填该工具的参数
    var formTarget by remember { mutableStateOf<Pair<com.pyassist.webide.McpClientStore.McpRemote, com.pyassist.webide.McpClientStore.McpToolInfo>?>(null) }
    var formValues by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    // 拉取某服务工具清单：成功非空才入缓存；空表视为失败（清占位 + 标失败供重试）
    suspend fun loadTools(name: String) {
        val srv = servers.firstOrNull { it.name == name } ?: return
        toolsByServer = toolsByServer + (name to null)  // 加载中占位（收起再展开不重复请求）
        failedServers = failedServers - name
        val tools = com.pyassist.webide.McpClientStore.listTools(srv)
        if (tools.isEmpty()) {
            toolsByServer = toolsByServer - name
            failedServers = failedServers + name
        } else {
            toolsByServer = toolsByServer + (name to tools)
        }
    }

    if (servers.isEmpty()) {
        Text(
            "还没有已登记的 MCP 服务。到 设置 → 互联设置 → MCP 客户端 添加后，这里的工具就能一键调用了。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 12.dp)
        )
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        servers.forEach { server ->
            item {
                Column {
                    // 服务行：点击展开/收起其工具清单（首次展开时拉取）
                    com.pyassist.ui.theme.GlassChip(
                        onClick = {
                            expandedServer = if (expandedServer == server.name) null else server.name
                        },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.pyassist.ui.panel.PanelGlyph(
                                "plug", size = 18.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(server.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    server.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                            Icon(
                                if (expandedServer == server.name) Icons.Default.KeyboardArrowUp
                                else Icons.Default.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    if (expandedServer == server.name) {
                        val tools = toolsByServer[server.name]
                        when {
                            // B11：拉取失败（含空表）→ 重试入口，不缓存空表
                            server.name in failedServers -> Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 12.dp, top = 6.dp)
                            ) {
                                Text(
                                    "工具清单加载失败",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { scope.launch { loadTools(server.name) } }) {
                                    Text("重试", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            tools == null -> Text(
                                "正在拉取工具清单…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 12.dp, top = 6.dp)
                            )
                            else -> Column(modifier = Modifier.padding(top = 6.dp)) {
                                tools.chunked(2).forEach { rowTools ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        rowTools.forEach { tool ->
                                            val params = remember(tool.name) { mcpSchemaToParams(tool.schemaJson) }
                                            // B12：description 为空时不拼「( )」
                                            val fillText = if (tool.description.isBlank())
                                                "调用外部服务「${server.name}」的「${tool.name}」工具。"
                                            else "调用外部服务「${server.name}」的「${tool.name}」工具（${tool.description}）。"
                                            com.pyassist.ui.theme.GlassChip(
                                                onClick = {
                                                    if (params.isEmpty()) {
                                                        onPick(fillText)
                                                    } else {
                                                        formValues = com.pyassist.ui.common.initialParamValues(params)
                                                        formTarget = server to tool
                                                    }
                                                },
                                                onLongClick = {
                                                    if (params.isEmpty()) onSend(fillText)
                                                    else {
                                                        formValues = com.pyassist.ui.common.initialParamValues(params)
                                                        formTarget = server to tool
                                                    }
                                                },
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    com.pyassist.ui.panel.PanelGlyph(
                                                        "wrench", size = 18.dp,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    Text(
                                                        tool.name,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        maxLines = 1,
                                                        modifier = Modifier.padding(start = 8.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (rowTools.size == 1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // 展开服务的工具拉取（会话内缓存；已有结果或加载中占位时不重复请求）
    LaunchedEffect(expandedServer) {
        val name = expandedServer ?: return@LaunchedEffect
        if (toolsByServer.containsKey(name)) return@LaunchedEffect
        loadTools(name)
    }

    // 带参数工具的表单对话框（inputSchema → ParamForm；确认即生成完整指令直接发送）
    formTarget?.let { (server, tool) ->
        val params = remember(tool.name) { mcpSchemaToParams(tool.schemaJson) }
        com.pyassist.ui.theme.GlassDialog(
            onDismissRequest = { formTarget = null },
            title = { Text("${server.name} · ${tool.name}") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (tool.description.isNotBlank()) {
                        Text(
                            tool.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    com.pyassist.ui.common.ParamForm(
                        params = params,
                        values = formValues,
                        onChange = { formValues = it }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = com.pyassist.ui.common.validateAll(params, formValues),
                    onClick = {
                        val argsJson = com.pyassist.ui.common.buildParamsJson(params, formValues)
                        onSend("调用外部服务「${server.name}」的「${tool.name}」工具，参数（JSON）：$argsJson")
                        formTarget = null
                    }
                ) { Text("发送") }
            },
            dismissButton = { TextButton(onClick = { formTarget = null }) { Text("取消") } }
        )
    }
}

/** MCP inputSchema（JSON Schema 子集）→ ParamSpec 表单元模型（str/int/float/bool/enum；description 作 label）。 */
private fun mcpSchemaToParams(schemaJson: String): List<com.pyassist.data.ParamSpec> {
    if (schemaJson.isBlank()) return emptyList()
    return runCatching {
        val root = org.json.JSONObject(schemaJson)
        val props = root.optJSONObject("properties") ?: return@runCatching emptyList()
        val required = root.optJSONArray("required")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.toSet()
        } ?: emptySet()
        props.keys().asSequence().map { key ->
            val p = props.optJSONObject(key) ?: org.json.JSONObject()
            val desc = p.optString("description")
            val enumArr = p.optJSONArray("enum")
            val type = when {
                enumArr != null -> "enum"
                p.optString("type") == "integer" -> "int"
                p.optString("type") == "number" -> "float"
                p.optString("type") == "boolean" -> "bool"
                else -> "str"
            }
            com.pyassist.data.ParamSpec(
                key = key,
                type = type,
                label = desc.ifBlank { key },
                default = if (p.has("default")) p.opt("default")?.toString() else null,
                required = key in required,
                options = enumArr?.let { arr -> (0 until arr.length()).map { arr.optString(it) } } ?: emptyList(),
                min = if (p.has("minimum")) p.optDouble("minimum") else null,
                max = if (p.has("maximum")) p.optDouble("maximum") else null
            )
        }.toList()
    }.getOrDefault(emptyList())
}
