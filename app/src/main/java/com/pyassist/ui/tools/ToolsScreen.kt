package com.pyassist.ui.tools

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Warning
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.ui.common.SearchCapsule
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink

/** 工具条目（数据驱动：分组宫格 + 搜索 + 最近使用都从这表投影）。 */
internal data class ToolItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val group: String,
    val icon: ImageVector
)

/** 搜索过滤（命中标题或副标题；ASCII 忽略大小写，中文直接子串；空词=全部）。纯函数，单测直调。 */
internal fun filterTools(items: List<ToolItem>, query: String): List<ToolItem> {
    val q = query.trim()
    if (q.isEmpty()) return items
    return items.filter {
        it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
    }
}

/** 最近使用压栈：去重、最新在前、截断 cap。纯函数，单测直调。 */
internal fun recentsPush(list: List<String>, id: String, cap: Int = 4): List<String> =
    (listOf(id) + list.filter { it != id }).take(cap)

/** 工具页：搜索 + 最近使用横排 + 分组 3 列宫格（方案 A；跳转行为不变）。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ToolsScreen(
    onOpenNodeLibrary: () -> Unit,
    onOpenPackages: () -> Unit,
    onOpenData: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenRemoteExecute: () -> Unit = {},
    onOpenRemoteFiles: () -> Unit = {},
    onOpenTriggerOverview: () -> Unit = {},
    onOpenScenes: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenSkills: () -> Unit = {},
    onOpenVectorMemory: () -> Unit = {},
    onOpenKnowledgeBase: () -> Unit = {},
    onOpenNotifyCenter: () -> Unit = {},
    onOpenGoals: () -> Unit = {},
    onOpenSmartTasks: () -> Unit = {},
    onOpenWatchlist: () -> Unit = {},
    onOpenWatch: () -> Unit = {},
    onOpenTimeline: () -> Unit = {},
    onOpenTimeMachine: () -> Unit = {},
    onOpenWorkspace: () -> Unit = {},
    onOpenUbuntu: () -> Unit = {},
    onOpenCapability: () -> Unit = {},
    onOpenAutonomyLedger: () -> Unit = {}
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("pyassist_prefs", android.content.Context.MODE_PRIVATE) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var recents by remember {
        mutableStateOf(
            prefs.getString(KEY_RECENTS, "").orEmpty().split(",").filter { it.isNotBlank() }
        )
    }
    // 长按宫格项的原副标题气泡
    var tipTarget by remember { mutableStateOf<ToolItem?>(null) }

    /** id → 跳转回调（数据表的回调映射；跳转行为与旧版一一对应）。 */
    // 主列表态提升：顶栏 scroll edge + 底栏滚动收放上报
    val toolsListState = androidx.compose.foundation.lazy.rememberLazyListState()
    fun actionOf(id: String): (() -> Unit)? = when (id) {
        "devices" -> onOpenDevices
        "remote_execute" -> onOpenRemoteExecute
        "remote_files" -> onOpenRemoteFiles
        "packages" -> onOpenPackages
        "ubuntu" -> onOpenUbuntu
        "logs" -> onOpenLogs
        "workspace" -> onOpenWorkspace
        "node_library" -> onOpenNodeLibrary
        "trigger_overview" -> onOpenTriggerOverview
        "scenes" -> onOpenScenes
        "skills" -> onOpenSkills
        "vector_memory" -> onOpenVectorMemory
        "knowledge_base" -> onOpenKnowledgeBase
        "timeline" -> onOpenTimeline
        "time_machine" -> onOpenTimeMachine
        "notify_center" -> onOpenNotifyCenter
        "data" -> onOpenData
        "goals" -> onOpenGoals
        "smart_tasks" -> onOpenSmartTasks
        "watchlist" -> onOpenWatchlist
        "watch" -> onOpenWatch
        "capability" -> onOpenCapability
        "autonomy_ledger" -> onOpenAutonomyLedger
        else -> null
    }

    fun open(item: ToolItem) {
        val act = actionOf(item.id) ?: return
        recents = recentsPush(recents, item.id)
        prefs.edit().putString(KEY_RECENTS, recents.joinToString(",")).apply()
        act()
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "工具", scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(toolsListState)) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 搜索框（公共件：常驻搜索胶囊）
            SearchCapsule(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索工具…"
            )

            val searching = searchQuery.isNotBlank()
            val shown = filterTools(TOOL_ITEMS, searchQuery)

            LazyColumn(
                state = toolsListState,
                modifier = Modifier.fillMaxSize().bottomBarScrollSink(),
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp, top = 8.dp,
                    bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (searching) {
                    // 搜索态：不分组、无最近区，结果宫格平铺
                    if (shown.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "无匹配工具\n服务管家 / MCP 客户端 / 插件 / Shizuku 在「设置 → 运行环境」",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        }
                    } else {
                        items(shown.chunked(3).size) { row ->
                            ToolGridRow(shown.chunked(3)[row], onOpen = ::open, onTip = { tipTarget = it })
                        }
                    }
                } else {
                    // 最近使用横排（有记录才渲染）
                    if (recents.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                recents.mapNotNull { id -> TOOL_ITEMS.firstOrNull { it.id == id } }
                                    .forEach { item -> RecentChip(item, onOpen = ::open) }
                            }
                        }
                    }
                    // 分组宫格
                    TOOL_GROUPS.forEach { group ->
                        val items = shown.filter { it.group == group }
                        if (items.isNotEmpty()) {
                            item { SectionHeader(group) }
                            items(items.chunked(3).size) { row ->
                                ToolGridRow(items.chunked(3)[row], onOpen = ::open, onTip = { tipTarget = it })
                            }
                            item { Spacer(Modifier.height(6.dp)) }
                        }
                    }
                }
            }
        }
    }

    // 长按气泡：显示完整标题 + 副标题（实现最简的玻璃弹窗）
    tipTarget?.let { item ->
        GlassDialog(
            onDismissRequest = { tipTarget = null },
            title = { Text(item.title) },
            text = { Text(item.subtitle) },
            confirmButton = { TextButton(onClick = { tipTarget = null }) { Text("知道了") } }
        )
    }
}

private const val KEY_RECENTS = "tools_recents"   // pyassist_prefs：逗号分隔 id（新→旧，上限 4）

/** 分组顺序：自动化 → 脚本与环境 → 记忆与数据 → AI 自主 → 设备互联。 */
private val TOOL_GROUPS = listOf("自动化", "脚本与环境", "记忆与数据", "AI 自主", "设备互联")

/**
 * 条目登记表（23 项）。工具页只放「打开就用」的功能页；纯配置型入口（服务管家/MCP 客户端/插件/Shizuku）
 * 只在「设置 → 连接与扩展 → 运行环境」出现一次，不在这里重复。图标在本组内不重复。
 */
private val TOOL_ITEMS = listOf(
    ToolItem("trigger_overview", "触发器总览", "全部脚本/工作流的自动化一览，支持全局启停", "自动化", Icons.Default.PlayArrow),
    ToolItem("scenes", "场景模式", "命名动作组合：脚本/面板卡/通知/事件，一键顺序执行", "自动化", Icons.Default.Home),
    ToolItem("skills", "技能管理", "自定义 AI 任务模板：触发词 + 指令模板 + 工具白名单", "自动化", Icons.Default.ThumbUp),
    ToolItem("node_library", "节点库", "浏览/搜索/创建工作流自定义节点", "自动化", Icons.Default.AddCircle),
    ToolItem("logs", "运行日志", "脚本/工作流/AI 任务的执行记录与输出", "自动化", Icons.Default.List),
    ToolItem("workspace", "工作区", "多文件项目、数据处理器、文档（AI 编码作品在这里）", "脚本与环境", Icons.Default.Create),
    ToolItem("packages", "包管理", "安装/卸载 Python 第三方包", "脚本与环境", Icons.Default.ShoppingCart),
    ToolItem("ubuntu", "Ubuntu", "内置 Linux 环境：终端、命令、Docker", "脚本与环境", Icons.Default.Build),
    ToolItem("vector_memory", "向量记忆库", "Agent 长期记忆：查看 / 检索 / 按来源筛选 / 清理", "记忆与数据", Icons.Default.Favorite),
    ToolItem("knowledge_base", "知识库", "导入文档/网页成私人知识，AI 可检索问答", "记忆与数据", Icons.Default.Search),
    ToolItem("timeline", "时间线", "你的数字足迹：App 使用/位置轨迹/通知，按小时回看", "记忆与数据", Icons.Default.DateRange),
    ToolItem("time_machine", "时光机", "看过的屏幕内容，可问 AI 回忆", "记忆与数据", Icons.Default.Refresh),
    ToolItem("notify_center", "通知中心", "通知聚合 / AI 摘要 / 高频噪音一键静音", "记忆与数据", Icons.Default.Notifications),
    ToolItem("data", "共享数据", "查看脚本间共享的状态数据（PyBus State）", "记忆与数据", Icons.Default.AccountBox),
    ToolItem("goals", "目标", "立长期目标，AI 每天自动推进并汇报进展", "AI 自主", Icons.Default.CheckCircle),
    ToolItem("smart_tasks", "智能任务", "定时 AI 任务：晨报/复盘/周报模板一键创建，启停与立即运行", "AI 自主", Icons.Default.Email),
    ToolItem("watchlist", "关注列表", "悬而未决的问题，有答案主动告诉你", "AI 自主", Icons.Default.Info),
    ToolItem("watch", "Watch 观察", "盯住设备/数据状态，满足条件自动行动（对 AI 说「帮我盯着…」创建）", "AI 自主", Icons.Default.Warning),
    ToolItem("capability", "能力目录", "AI 可用能力一览：工具组/MCP 服务/脚本/WebApp/worker", "AI 自主", Icons.Default.Menu),
    ToolItem("autonomy_ledger", "自主账本", "AI 自主开销对账：token 开销/无头任务/提案采纳/技能触发榜", "AI 自主", Icons.Default.AccountCircle),
    ToolItem("devices", "设备管理", "添加/配对/管理已绑定设备", "设备互联", Icons.Default.Phone),
    ToolItem("remote_execute", "远程执行", "调用其他设备暴露的脚本，实时查看输出", "设备互联", Icons.Default.Send),
    ToolItem("remote_files", "远程文件", "浏览其他设备文件系统，下载文件到本机", "设备互联", Icons.Default.Share),
)

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp, start = 4.dp)
    )
}

/** 宫格一行（3 列；不足补权重空位）。点按跳转，长按出副标题气泡。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolGridRow(items: List<ToolItem>, onOpen: (ToolItem) -> Unit, onTip: (ToolItem) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { item ->
            ContentCard(
                modifier = Modifier
                    .weight(1f)
                    .combinedClickable(
                        onClick = { onOpen(item) },
                        onLongClick = { onTip(item) }
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 76.dp)   // 触控目标 ≥64dp
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        item.title,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        repeat(3 - items.size) { Spacer(Modifier.weight(1f)) }
    }
}

/** 最近使用小卡（图标 + 标题，横排）。 */
@Composable
private fun RecentChip(item: ToolItem, onOpen: (ToolItem) -> Unit) {
    ContentCard(modifier = Modifier.clickable { onOpen(item) }) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(6.dp))
            Text(item.title, style = MaterialTheme.typography.labelMedium)
        }
    }
}
