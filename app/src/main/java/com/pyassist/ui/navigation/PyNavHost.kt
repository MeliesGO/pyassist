package com.pyassist.ui.navigation

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.kyant.backdrop.backdrops.layerBackdrop
import com.pyassist.ui.PermissionWatchdog
import com.pyassist.ui.data.DataScreen
import com.pyassist.ui.devices.DeviceScreen
import com.pyassist.ui.editor.EditorScreen
import com.pyassist.ui.logs.LogScreen
import com.pyassist.ui.packages.DocsScreen
import com.pyassist.ui.packages.PackageScreen
import com.pyassist.ui.node.NodeLibraryScreen
import com.pyassist.ui.scripts.ScriptListScreen
import com.pyassist.ui.settings.AiEngineSettingsScreen
import com.pyassist.ui.settings.ApiKeyManagerScreen
import com.pyassist.ui.settings.BodySettingsScreen
import com.pyassist.ui.settings.InterconnectSettingsScreen
import com.pyassist.ui.settings.KeepAliveGuideScreen
import com.pyassist.ui.settings.LlmEngineSettingsScreen
import com.pyassist.ui.settings.OpenAiProfilesScreen
import com.pyassist.ui.settings.PermissionsSettingsScreen
import com.pyassist.ui.settings.SettingsScreen
import com.pyassist.ui.settings.ShortcutCenterScreen
import com.pyassist.ui.settings.TtsEngineSettingsScreen
import com.pyassist.ui.settings.VoiceWakeSettingsScreen
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.tools.ToolsScreen
import com.pyassist.ui.tools.VectorMemoryScreen
import com.pyassist.ui.workflow.WorkflowEditorScreen
import com.pyassist.ui.workflow.WorkflowListScreen

/** 路由契约：一级 Tab（NavHost 并列顶级 destination）+ 入栈页。 */
object Routes {
    const val SCRIPTS = "scripts"
    const val EDITOR = "editor/{scriptId}?line={line}"
    const val LOGS = "logs"
    const val LOG_DETAIL = "log/{scriptId}"
    const val TRIGGERS = "triggers/{scriptId}"   // 已下线：入口统一走 trigger_overview?focus=script:N（P2 触发器统一）
    const val PACKAGES = "packages"
    const val DOCS = "docs"
    const val SETTINGS = "settings"
    /** 「我的 → 设置」二级页（设置主页收进我的页，不再直接占一级 Tab 正文）。 */
    const val MY_SETTINGS = "my_settings"
    const val DATA = "data"
    const val KEEPALIVE_GUIDE = "keepaliveGuide"
    const val VOICE_WAKE_SETTINGS = "voiceWakeSettings"
    const val AI_ENGINE_SETTINGS = "aiEngineSettings"
    const val AI_LLM_SETTINGS = "aiLlmSettings"
    const val AI_API_KEYS = "aiApiKeys"
    const val AI_TTS_SETTINGS = "aiTtsSettings"
    /** 小模型舰队军港：本地模型下载/配额/试听（assets/models.json 清单）。 */
    const val LOCAL_MODELS = "localModels"
    const val OPENAI_PROFILES = "openaiProfiles"
    const val PERMISSIONS_SETTINGS = "permissionsSettings"
    const val BODY_SETTINGS = "bodySettings"
    const val INTERCONNECT_SETTINGS = "interconnectSettings"
    const val BACKUP_SETTINGS = "backupSettings"
    const val WORKSPACE_SETTINGS = "workspaceSettings"
    const val MODEL_ROUTING = "modelRouting"
    const val UBUNTU_ENV = "ubuntuEnv"
    /** 运行环境聚合页（设置体系重构 P3：Ubuntu/服务管家/MCP/插件/Shizuku 配置入口归并）。 */
    const val ENV_SETTINGS = "envSettings"
    /** 存储与用量页（工作区位置摘要/云端用量/存储占用；备份与工作区位置在设置主页直达）。 */
    const val DATA_SETTINGS = "dataSettings"
    const val UBUNTU_TERMINAL = "ubuntuTerminal"
    const val UBUNTU_TOOLS = "ubuntuTools"
    /** 常驻服务管家（upy supervisor 管理面）。 */
    const val SERVICES = "services"
    const val MCP_CLIENT = "mcpClient"
    const val PLUGINS = "plugins"
    const val CAPABILITY = "capability"
    const val SHORTCUT_CENTER = "shortcutCenter"
    const val NODE_LIBRARY = "node_library"
    const val TRIGGER_OVERVIEW = "trigger_overview"
    /** 触发器总览（可选焦点：focus=script:<id> / workflow:<id>，预过滤到对应目标）。 */
    const val TRIGGER_OVERVIEW_ROUTE = "trigger_overview?focus={focus}"
    fun triggerOverview(focus: String? = null): String =
        if (focus.isNullOrBlank()) TRIGGER_OVERVIEW
        else "$TRIGGER_OVERVIEW?focus=" + java.net.URLEncoder.encode(focus, "UTF-8")
    const val SCENES = "scenes"
    const val SCENE_EDITOR = "sceneEditor/{sceneId}"
    const val WORKSPACE = "workspace"
    const val WORKSPACE_FILE = "workspaceFile/{relPath}"
    const val SKILLS = "skills"
    const val WORKFLOW_LIST = "workflows"
    const val WORKFLOW_EDITOR = "workflow/{workflowId}"
    const val TOOLS = "tools"
    /** AI 中枢（2026-10-05 AI 页重构）：AI Tab 的落地面——会话列表 + AI 功能入口。
     *  聊天页降为推入子页（Routes.AI_CHAT，带 ?s=会话id 可选参数，0=恢复最近会话）。 */
    const val AI_HUB = "ai_hub"
    const val AI_CHAT = "ai_chat?s={s}"

    /** 聊天页路由构造：sessionId>0 打开指定会话（中枢列表点入），0=恢复最近会话（深链/通知）。 */
    fun aiChat(sessionId: Long = 0L): String = if (sessionId > 0) "ai_chat?s=$sessionId" else "ai_chat"
    const val DEVICES = "devices"
    const val DEVICE_INBOX = "deviceInbox"
    const val REMOTE_FILES = "remote_files"
    const val REMOTE_EXECUTE = "remote_execute"
    const val VECTOR_MEMORY = "vector_memory"
    const val KNOWLEDGE_BASE = "knowledge_base"
    const val KB_SEARCH = "kbSearch/{query}"
    const val NOTIFY_CENTER = "notify_center"
    const val GOALS = "goals"
    const val TIMELINE = "timeline"
    const val TIMEMACHINE = "time_machine"
    /** 世界模型（空间·足迹）：设备感知心智实体层可视化（概览/目录/社交共现图/详情重命名）。 */
    const val WORLD = "world"
    const val SMART_TASKS = "smart_tasks"
    /** 关注列表（常驻问答）：悬而未决的问题定期巡查，有答案主动在 AI 页告知。 */
    const val WATCHLIST = "watchlist"
    /** Watch 观察（运行时原语）：持续观察资源→条件语义→动作的管理页（创建走 AI watch_create）。 */
    const val WATCH = "watch"
    /** 自主账本（S4b）：agent 自主开销对账（token/无头任务/提案/技能）。 */
    const val AUTONOMY_LEDGER = "autonomy_ledger"
    /** 行动审计（缺口① Step2）：agent 逐笔写操作留痕复核 + 人手撤销（入口=自主账本）。 */
    const val ACTION_AUDIT = "action_audit"
    const val FILE_PREVIEW = "file_preview"
    /** 文件预览（P2-5 修进程重建白屏：参数全进路由，不再走 FilePreviewArgs 单例）。
     *  空串段以空格占位（URLEncoder 编成 '+' 段非空，解码侧还原）。 */
    const val FILE_PREVIEW_ROUTE = "file_preview/{host}/{token}/{path}/{name}/{size}"
    fun filePreview(host: String, token: String, path: String, name: String, size: Long): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s.ifEmpty { " " }, "UTF-8")
        return "file_preview/${enc(host)}/${enc(token)}/${enc(path)}/${enc(name)}/$size"
    }
    /** 一级 Tab（5）：今日/助手/自动化/空间/我的。 */
    const val TODAY = "today"
    const val AUTOMATION = "automation"
    const val APPS = "apps"
    const val PANEL = "panel/{panelPath}/{scriptDir}"
    const val WEBAPP = "webapp/{appId}"
    const val WEBAPP_FILE = "webappFile/{appId}/{relPath}"
    const val DESIGNER = "designer"

    fun editor(id: Long, line: Int? = null) =
        if (line != null && line > 0) "editor/$id?line=$line" else "editor/$id"
    fun logOf(id: Long) = "log/$id"
    fun workflowEditor(id: Long) = "workflow/$id"
    fun sceneEditor(id: Long) = "sceneEditor/$id"
    fun workspaceFile(relPath: String) =
        "workspaceFile/${java.net.URLEncoder.encode(relPath, "UTF-8")}"
    fun webapp(appId: String) = "webapp/${java.net.URLEncoder.encode(appId, "UTF-8")}"
    fun webappFile(appId: String, relPath: String) =
        "webappFile/${java.net.URLEncoder.encode(appId, "UTF-8")}/${java.net.URLEncoder.encode(relPath, "UTF-8")}"
}

private const val PREFS_NAME = "pyassist_prefs"
private const val KEY_KEEPALIVE_GUIDE_SHOWN = "keepalive_guide_shown"
private const val KEY_SHOW_SCRIPTS = "show_scripts_tab"
private const val KEY_SHOW_WORKFLOWS = "show_workflows_tab"
private const val KEY_TAB_ORDER = "tab_order"  // Tab 自定义排序（长按拖拽重排持久化，逗号分隔路由）

/** 底部导航的一级目的地（新五 Tab：今日/助手/自动化/空间/我的）：icon=选中填充态，iconOutline=未选中描边态。
 *  自动化 Tab 可由设置整隐（页内分段显隐：脚本/工作流各一开关，见 TabConfig）。
 *  图标只取 material-icons-core 1.7.8（锁版本）。 */
private data class TopLevelDest(
    val route: String, val label: String,
    val icon: ImageVector, val iconOutline: ImageVector
)

private val topLevelDests = listOf(
    TopLevelDest(Routes.TODAY, "今日", Icons.Default.DateRange, Icons.Outlined.DateRange),
    TopLevelDest(Routes.AI_HUB, "助手", Icons.Default.Face, Icons.Outlined.Face),
    TopLevelDest(Routes.AUTOMATION, "自动化", Icons.Default.PlayArrow, Icons.Outlined.PlayArrow),
    TopLevelDest(Routes.APPS, "空间", Icons.Default.Home, Icons.Outlined.Home),
    TopLevelDest(Routes.SETTINGS, "我的", Icons.Default.Person, Icons.Outlined.Person),
)

/** App 导航宿主：一级 Tab = 今日/助手/自动化/空间/我的（自动化可由设置隐藏——页内两段全关时）；
 *  旧 tools 路由保留为隐藏兼容 destination（不入底栏）。deepLinkRoute 用于外部深链。 */
@Composable
fun PyNavHost(
    navController: NavHostController = rememberNavController(),
    deepLinkRoute: String? = null,
    onDeepLinkConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    // 界面显示设置
    var showScripts by remember { mutableStateOf(prefs.getBoolean(KEY_SHOW_SCRIPTS, true)) }
    var showWorkflows by remember { mutableStateOf(prefs.getBoolean(KEY_SHOW_WORKFLOWS, true)) }
    // 设置页改动当场生效（#L12：旧实现只在 remember 初始化读一次，开关拨完要等 Activity 重建才变）
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                KEY_SHOW_SCRIPTS -> showScripts = prefs.getBoolean(KEY_SHOW_SCRIPTS, true)
                KEY_SHOW_WORKFLOWS -> showWorkflows = prefs.getBoolean(KEY_SHOW_WORKFLOWS, true)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    // AI Tab 未读角标（2026-10-06 修复跨进程失效）：主动消息可能在 :py 进程写库——
    // prefs 计数跨进程收不到变更，改由 Room SUM(unread) 流驱动（invalidation 跨进程有效）
    val chatUnread by remember {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
        ).chatSessionDao().observeTotalUnread()
    }.collectAsState(initial = 0)
    // Tab 自定义排序（长按拖拽重排持久化）
    var tabOrder by remember {
        mutableStateOf(prefs.getString(KEY_TAB_ORDER, null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList())
    }

    // 根据设置过滤可见的 Tab，并按自定义顺序排列（旧 6 项 tab_order 自动迁移；迁移纯函数见 TabConfig）
    val visibleDests = remember(showScripts, showWorkflows, tabOrder) {
        val routes = TabConfig.visibleRoutes(tabOrder, showScripts, showWorkflows)
        routes.mapNotNull { r -> topLevelDests.firstOrNull { it.route == r } }
    }
    // 起始页在首次组合时固记住（进程内稳定，语义 = 进程启动时的可见首项）：必须放在 visibleDests
    // 首次计算之后、且 remember 不带 key——若直接消费 visibleDests.first()，设置页改显隐/排序会
    // 改变 startDestination → NavHost 重建整个 NavGraph、返回栈清空，用户被踢回一级页
    val startRoute = remember { visibleDests.first().route }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    // 当前所在一级 Tab 位次；-1 = 不在一级页（二级页入栈中 / 不可见 Tab 残留）→ 底栏不显示
    val currentTabIndex = visibleDests.indexOfFirst { it.route == currentRoute }

    /** 选中一级 Tab（点按/旋钮 release 共用入口）：经典底栏导航——popUpTo 起始 Tab 存状态、
     *  单顶、回恢复（切走再切回恢复滚动位）；目标不可见（自动化整隐等）兜底可见首项；
     *  已在该页则不动（底栏选中态回流会二次回调，导航幂等闸）。 */
    fun selectTab(route: String) {
        val target = TabConfig.resolveTabRoute(route, visibleDests.map { it.route })
        if (target == currentRoute) return
        navController.navigate(target) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    // 一级 Tab 返回 = 退桌面（Tab 间不回跳，与旧 Pager 宿主返回即 finish 行为一致）；
    // 注册早于 NavHost 页内 BackHandler（抽屉/多选/搜索/WebView 历史），优先级天然最低
    BackHandler(enabled = currentTabIndex >= 0) {
        (context as? android.app.Activity)?.finish()
    }

    LaunchedEffect(Unit) {
        if (!prefs.getBoolean(KEY_KEEPALIVE_GUIDE_SHOWN, false)) {
            prefs.edit().putBoolean(KEY_KEEPALIVE_GUIDE_SHOWN, true).apply()
            // 栈顶已是引导页（进程死亡恢复等）则跳过，防重复压栈
            if (navController.currentBackStackEntry?.destination?.route != Routes.KEEPALIVE_GUIDE) {
                navController.navigate(Routes.KEEPALIVE_GUIDE)
            }
        }
    }

    // Step 45：外部深链（磁贴未绑定点击拉起快捷入口页等），导航一次后消费掉
    LaunchedEffect(deepLinkRoute) {
        if (deepLinkRoute != null) {
            // launchSingleTop：pyassist://webapp|ai|designer 连点不再无限压栈
            navController.navigate(deepLinkRoute) { launchSingleTop = true }
            onDeepLinkConsumed()
        }
    }

    var missingPerms by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        if (PermissionWatchdog.shouldPromptToday(context)) {
            val missing = PermissionWatchdog.missing(context)
            if (missing.isNotEmpty()) {
                PermissionWatchdog.markPromptedToday(context)
                missingPerms = missing
            }
        }
    }
    if (missingPerms.isNotEmpty()) {
        GlassDialog(
            onDismissRequest = { missingPerms = emptyList() },
            title = { Text("权限缺失提醒") },
            text = {
                Text(
                    "以下授权缺失，对应功能可能不可用：\n" +
                        missingPerms.joinToString("\n") { "· $it" }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    missingPerms = emptyList()
                    navController.navigate(Routes.PERMISSIONS_SETTINGS)
                }) { Text("去处理") }
            },
            dismissButton = {
                TextButton(onClick = { missingPerms = emptyList() }) { Text("知道了") }
            }
        )
    }

    // AI 抽屉已移除（会话管理收口 AI 中枢，2026-10-05）：底栏不再有抽屉渐隐/滑出动画

    // P2-2 底栏随滚动收小/恢复（对应 M3 tabBarMinimizeBehavior）：一级 Tab 页主列表经
    // LocalBottomBarScrollSink 上报纵向增量；连续下滚 64px → 紧凑态（下沉 12dp + alpha→0.85 +
    // 微收 4%），回滚 32px → 弹簧恢复（弹簧族与底栏现有参数风格一致）；换向清零防抖；
    // 抽屉开/非一级页不收；切 Tab/抽屉开合瞬间 snapTo(0) 归位，防与渐隐/切换动画冲突。
    // （LiquidBottomTabs 拖钮手势在底栏自身上，不产生列表滚动增量，无冻结需求）
    val barMinimize = remember { androidx.compose.animation.core.Animatable(0f) }
    val barScope = androidx.compose.runtime.rememberCoroutineScope()
    val barAccum = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val sinkBarVisible = androidx.compose.runtime.rememberUpdatedState(currentTabIndex >= 0)
    val bottomBarScrollSink: (Float) -> Unit = remember {
        {
            if (sinkBarVisible.value) {
                val acc = barAccum
                if ((it > 0f) != (acc.floatValue > 0f)) acc.floatValue = 0f   // 换向清零
                acc.floatValue = (acc.floatValue + it).coerceIn(-48f, 72f)
                val target = when {
                    acc.floatValue >= 64f -> 1f
                    acc.floatValue <= -32f -> 0f
                    else -> null
                }
                if (target != null && target != barMinimize.targetValue) {
                    barScope.launch {
                        barMinimize.animateTo(
                            target,
                            androidx.compose.animation.core.spring(
                                dampingRatio = 0.8f,
                                stiffness = androidx.compose.animation.core.Spring.StiffnessMedium
                            )
                        )
                    }
                }
            }
        }
    }
    LaunchedEffect(currentTabIndex) {
        barAccum.floatValue = 0f
        barMinimize.snapTo(0f)
    }

    // 全屏浮层式底栏（液态玻璃）：极光底 + NavHost 内容整体进 layerBackdrop 采样层，
    // 胶囊在采样层外 drawBackdrop（vibrancy+blur+lens 折射），列表滚到玻璃下被折射透出；
    // 内容底部避让 = 各 Tab 页滚动容器加 LiquidTabBarClearance 底 padding。
    val backdrop = com.kyant.backdrop.backdrops.rememberLayerBackdrop()
    // 采样层注入 CompositionLocal：下拉菜单等 Popup 浮层跨窗口采样主窗口内容用（GlassDropdownMenu）
    CompositionLocalProvider(
        com.pyassist.ui.theme.LocalLiquidBackdrop provides backdrop,
        com.pyassist.ui.theme.LocalBottomBarScrollSink provides bottomBarScrollSink
    ) {
    Box {
        // 采样层（极光 + 内容）；胶囊必须在此层之外，否则自我采样形成反馈
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            com.pyassist.ui.theme.AppBackground(Modifier.fillMaxSize())
            NavHost(
                navController = navController,
                startDestination = startRoute,   // 起始页 = 进程启动时的可见首项（已固住，不随设置改动重建图）
                modifier = Modifier.fillMaxSize()
            ) {
            // ─── 一级 Tab（5 个并列顶级 destination） ───
            // 今日首页：状态 / 待处理 / 目标进度 / 最近对话 / 快捷入口
            composable(Routes.TODAY) {
                com.pyassist.ui.today.TodayScreen(
                    onOpenSession = { id -> navController.navigate(Routes.aiChat(id)) },
                    onOpenAssistant = { selectTab(Routes.AI_HUB) },
                    onOpenGoals = { navController.navigate(Routes.GOALS) },
                    onOpenSmartTasks = { navController.navigate(Routes.SMART_TASKS) },
                    onOpenLogs = { navController.navigate(Routes.LOGS) },
                    onOpenTriggers = { navController.navigate(Routes.TRIGGER_OVERVIEW) }
                )
            }
            // 自动化宿主：脚本 + 工作流（分段显隐由设置开关决定）
            composable(Routes.AUTOMATION) {
                com.pyassist.ui.automation.AutomationScreen(
                    showScripts = showScripts,
                    showWorkflows = showWorkflows,
                    onOpenEditor = { id -> navController.navigate(Routes.editor(id)) },
                    onOpenTriggers = { id -> navController.navigate(Routes.triggerOverview("script:$id")) },
                    onOpenLogs = { id -> navController.navigate(Routes.logOf(id)) },
                    onOpenPanel = { panelPath, scriptDir ->
                        val encodedPanel = java.net.URLEncoder.encode(panelPath, "UTF-8")
                        val encodedDir = java.net.URLEncoder.encode(scriptDir, "UTF-8")
                        navController.navigate("panel/$encodedPanel/$encodedDir")
                    },
                    onOpenWorkflowEditor = { id -> navController.navigate(Routes.workflowEditor(id)) },
                    onOpenTriggerOverview = { navController.navigate(Routes.TRIGGER_OVERVIEW) },
                    onOpenScenes = { navController.navigate(Routes.SCENES) },
                    onOpenNodeLibrary = { navController.navigate(Routes.NODE_LIBRARY) },
                    onOpenAllLogs = { navController.navigate(Routes.LOGS) }
                )
            }
            // 空间宿主：Segmented【应用｜知识｜足迹】（WebApp/面板 + 知识库/向量记忆 + 时间线/时光机/通知）
            composable(Routes.APPS) {
                com.pyassist.ui.apps.AppsScreen(
                    onOpenWebApp = { appId -> navController.navigate(Routes.webapp(appId)) },
                    onEditWebAppFile = { appId, rel -> navController.navigate(Routes.webappFile(appId, rel)) },
                    onOpenPanel = { panelPath, scriptDir ->
                        val encodedPanel = java.net.URLEncoder.encode(panelPath, "UTF-8")
                        val encodedDir = java.net.URLEncoder.encode(scriptDir, "UTF-8")
                        navController.navigate("panel/$encodedPanel/$encodedDir")
                    },
                    onOpenDesigner = { navController.navigate(Routes.DESIGNER) },
                    onOpenWorkspace = { navController.navigate(Routes.WORKSPACE) },
                    onOpenPackages = { navController.navigate(Routes.PACKAGES) },
                    onOpenKnowledgeBase = { navController.navigate(Routes.KNOWLEDGE_BASE) },
                    onOpenVectorMemory = { navController.navigate(Routes.VECTOR_MEMORY) },
                    onOpenTimeline = { navController.navigate(Routes.TIMELINE) },
                    onOpenTimeMachine = { navController.navigate(Routes.TIMEMACHINE) },
                    onOpenNotifyCenter = { navController.navigate(Routes.NOTIFY_CENTER) },
                    onOpenWorld = { navController.navigate(Routes.WORLD) },
                    onOpenData = { navController.navigate(Routes.DATA) }
                )
            }
            // 助手（AI Tab 落地面）：Segmented【对话｜自主】
            composable(Routes.AI_HUB) {
                com.pyassist.ui.ai.AiHubScreen(
                    onOpenSession = { id -> navController.navigate(Routes.aiChat(id)) },
                    onOpenWatch = { navController.navigate(Routes.WATCH) },
                    onOpenGoals = { navController.navigate(Routes.GOALS) },
                    onOpenWatchlist = { navController.navigate(Routes.WATCHLIST) },
                    onOpenAutonomyLedger = { navController.navigate(Routes.AUTONOMY_LEDGER) },
                    onOpenCapability = { navController.navigate(Routes.CAPABILITY) },
                    onOpenSmartTasks = { navController.navigate(Routes.SMART_TASKS) },
                    onOpenSkills = { navController.navigate(Routes.SKILLS) }
                )
            }
            // AI 助手聊天（中枢推入子页；?s=指定会话，缺省恢复最近会话；语音助手大脑的纯文本前端，静默不播报）
            composable(
                Routes.AI_CHAT,
                arguments = listOf(androidx.navigation.navArgument("s") {
                    type = androidx.navigation.NavType.LongType
                    defaultValue = 0L
                })
            ) { entry ->
                com.pyassist.ui.ai.AiChatScreen(
                    initialSessionId = entry.arguments?.getLong("s") ?: 0L,
                    onBack = { navController.popBackStack() },
                    onOpenLogs = { navController.navigate(Routes.LOGS) },
                    // 行动卡「查看日志」：logOf 参数为该脚本 id（日志页按脚本过滤子页）
                    onOpenScriptLog = { id -> navController.navigate(Routes.logOf(id)) },
                    onOpenSkills = { navController.navigate(Routes.SKILLS) }
                )
            }
            composable(Routes.TOOLS) {
                ToolsScreen(
                    onOpenNodeLibrary = { navController.navigate(Routes.NODE_LIBRARY) },
                    onOpenPackages = { navController.navigate(Routes.PACKAGES) },
                    onOpenData = { navController.navigate(Routes.DATA) },
                    onOpenDevices = { navController.navigate(Routes.DEVICES) },
                    onOpenRemoteFiles = { navController.navigate(Routes.REMOTE_FILES) },
                    onOpenRemoteExecute = { navController.navigate(Routes.REMOTE_EXECUTE) },
                    onOpenTriggerOverview = { navController.navigate(Routes.TRIGGER_OVERVIEW) },
                    onOpenScenes = { navController.navigate(Routes.SCENES) },
                    onOpenLogs = { navController.navigate(Routes.LOGS) },
                    onOpenSkills = { navController.navigate(Routes.SKILLS) },
                    onOpenVectorMemory = { navController.navigate(Routes.VECTOR_MEMORY) },
                    onOpenKnowledgeBase = { navController.navigate(Routes.KNOWLEDGE_BASE) },
                    onOpenNotifyCenter = { navController.navigate(Routes.NOTIFY_CENTER) },
                    onOpenGoals = { navController.navigate(Routes.GOALS) },
                    onOpenSmartTasks = { navController.navigate(Routes.SMART_TASKS) },
                    onOpenWatchlist = { navController.navigate(Routes.WATCHLIST) },
                    onOpenWatch = { navController.navigate(Routes.WATCH) },
                    onOpenTimeline = { navController.navigate(Routes.TIMELINE) },
                    onOpenTimeMachine = { navController.navigate(Routes.TIMEMACHINE) },
                    onOpenWorkspace = { navController.navigate(Routes.WORKSPACE) },
                    onOpenUbuntu = { navController.navigate(Routes.UBUNTU_TOOLS) },
                    onOpenCapability = { navController.navigate(Routes.CAPABILITY) },
                    onOpenAutonomyLedger = { navController.navigate(Routes.AUTONOMY_LEDGER) }
                )
            }
            composable(Routes.SETTINGS) {
                com.pyassist.ui.my.MyScreen(
                    onOpenSettings = { navController.navigate(Routes.MY_SETTINGS) },
                    onOpenAssistant = { navController.navigate(Routes.aiChat()) },
                    onOpenVoiceWake = { navController.navigate(Routes.VOICE_WAKE_SETTINGS) },
                    onOpenBodySettings = { navController.navigate(Routes.BODY_SETTINGS) },
                    onOpenModelRouting = { navController.navigate(Routes.MODEL_ROUTING) },
                    onOpenLocalModels = { navController.navigate(Routes.LOCAL_MODELS) },
                    onOpenDevices = { navController.navigate(Routes.DEVICES) },
                    onOpenBackup = { navController.navigate(Routes.BACKUP_SETTINGS) },
                    onOpenLogs = { navController.navigate(Routes.LOGS) }
                )
            }
            // 「我的 → 设置」二级页
            composable(Routes.MY_SETTINGS) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenVoiceWake = { navController.navigate(Routes.VOICE_WAKE_SETTINGS) },
                    onOpenAiEngine = { navController.navigate(Routes.AI_ENGINE_SETTINGS) },
                    onOpenBodySettings = { navController.navigate(Routes.BODY_SETTINGS) },
                    onOpenPermissions = { navController.navigate(Routes.PERMISSIONS_SETTINGS) },
                    onOpenInterconnect = { navController.navigate(Routes.INTERCONNECT_SETTINGS) },
                    onOpenShortcutCenter = { navController.navigate(Routes.SHORTCUT_CENTER) },
                    onOpenBackup = { navController.navigate(Routes.BACKUP_SETTINGS) },
                    onOpenWorkspaceSettings = { navController.navigate(Routes.WORKSPACE_SETTINGS) },
                    onOpenModelRouting = { navController.navigate(Routes.MODEL_ROUTING) },
                    onOpenUbuntuEnv = { navController.navigate(Routes.UBUNTU_ENV) },
                    onOpenLocalModels = { navController.navigate(Routes.LOCAL_MODELS) },
                    // P1 搜索直达 + P3 聚合页
                    onOpenEnv = { navController.navigate(Routes.ENV_SETTINGS) },
                    onOpenData = { navController.navigate(Routes.DATA_SETTINGS) },
                    onOpenLlm = { navController.navigate(Routes.AI_LLM_SETTINGS) },
                    onOpenApiKeys = { navController.navigate(Routes.AI_API_KEYS) },
                    onOpenTts = { navController.navigate(Routes.AI_TTS_SETTINGS) },
                    onOpenProfiles = { navController.navigate(Routes.OPENAI_PROFILES) },
                    onOpenPersona = { navController.navigate(Routes.aiChat()) },
                    onOpenServices = { navController.navigate(Routes.SERVICES) },
                    onOpenMcp = { navController.navigate(Routes.MCP_CLIENT) },
                    onOpenPlugins = { navController.navigate(Routes.PLUGINS) },
                    onOpenVectorMemory = { navController.navigate(Routes.VECTOR_MEMORY) },
                    onOpenKeepAlive = { navController.navigate(Routes.KEEPALIVE_GUIDE) },
                    onOpenLogs = { navController.navigate(Routes.LOGS) },
                    onOpenTriggerOverview = { navController.navigate(Routes.TRIGGER_OVERVIEW) },
                    onOpenScenes = { navController.navigate(Routes.SCENES) },
                    onOpenNodeLibrary = { navController.navigate(Routes.NODE_LIBRARY) },
                    onOpenSkills = { navController.navigate(Routes.SKILLS) },
                    onOpenGoals = { navController.navigate(Routes.GOALS) },
                    onOpenSmartTasks = { navController.navigate(Routes.SMART_TASKS) },
                    onOpenDevices = { navController.navigate(Routes.DEVICES) },
                    onOpenRemoteFiles = { navController.navigate(Routes.REMOTE_FILES) },
                    onOpenRemoteExecute = { navController.navigate(Routes.REMOTE_EXECUTE) }
                )
            }
            // 运行环境聚合页（P3）：Ubuntu/服务管家/MCP/插件/Shizuku 入口归并
            composable(Routes.ENV_SETTINGS) {
                com.pyassist.ui.settings.EnvSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenUbuntuEnv = { navController.navigate(Routes.UBUNTU_ENV) },
                    onOpenServices = { navController.navigate(Routes.SERVICES) },
                    onOpenMcp = { navController.navigate(Routes.MCP_CLIENT) },
                    onOpenPlugins = { navController.navigate(Routes.PLUGINS) }
                )
            }
            // 存储与用量页：工作区位置摘要/云端用量/存储占用（备份与工作区位置在设置主页直达）
            composable(Routes.DATA_SETTINGS) {
                com.pyassist.ui.settings.DataSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenAiEngine = { navController.navigate(Routes.AI_ENGINE_SETTINGS) }
                )
            }
            // 小模型舰队军港（M1）：本地模型统一下载/配额/试听
            composable(Routes.LOCAL_MODELS) {
                com.pyassist.ui.settings.LocalModelsScreen(onBack = { navController.popBackStack() })
            }
            // 工作区（信息架构 P1 后不再是底栏 Tab；工具页入口入栈打开）
            composable(Routes.WORKSPACE) {
                com.pyassist.ui.workspace.WorkspaceScreen(
                    onOpenFile = { rel -> navController.navigate(Routes.workspaceFile(rel)) },
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                route = Routes.EDITOR,
                arguments = listOf(
                    navArgument("scriptId") { type = NavType.LongType },
                    // 可选行号定位（日志详情「打开脚本」跳错行；-1 = 无）
                    navArgument("line") { type = NavType.IntType; defaultValue = -1 }
                )
            ) { entry ->
                val scriptId = entry.arguments?.getLong("scriptId") ?: 0L
                EditorScreen(
                    onBack = { navController.popBackStack() },
                    onOpenTriggers = { navController.navigate(Routes.triggerOverview("script:$scriptId")) },
                    onOpenLogs = { navController.navigate(Routes.logOf(scriptId)) }
                )
            }
            composable(
                route = Routes.WORKFLOW_EDITOR,
                arguments = listOf(navArgument("workflowId") { type = NavType.LongType })
            ) { entry ->
                val workflowId = entry.arguments?.getLong("workflowId") ?: 0L
                WorkflowEditorScreen(
                    onBack = { navController.popBackStack() },
                    onOpenTriggers = { navController.navigate(Routes.triggerOverview("workflow:$workflowId")) }
                )
            }

            composable(
                route = Routes.LOG_DETAIL,
                arguments = listOf(navArgument("scriptId") { type = NavType.LongType })
            ) {
                LogScreen(
                    onBack = { navController.popBackStack() },
                    // 详情页「打开脚本」：带 traceback 行号时编辑器直接定位出错行
                    onOpenEditor = { id, line -> navController.navigate(Routes.editor(id, line)) }
                )
            }

            // 运行日志（已下出底栏；工具页入口/AI 页入口入栈打开）
            composable(Routes.LOGS) {
                LogScreen(
                    onBack = { navController.popBackStack() },
                    onOpenEditor = { id, line -> navController.navigate(Routes.editor(id, line)) }
                )
            }

            // 工作区文件查看页（只读 + 转脚本 + 删除；relPath URL 编码）
            composable(
                route = Routes.WORKSPACE_FILE,
                arguments = listOf(navArgument("relPath") { type = NavType.StringType })
            ) { entry ->
                com.pyassist.ui.workspace.WorkspaceFileScreen(
                    relPath = java.net.URLDecoder.decode(
                        entry.arguments?.getString("relPath") ?: "", "UTF-8"
                    ),
                    onBack = { navController.popBackStack() }
                )
            }

            // 向量记忆库（Agent 知识积累查看/检索/清理 + 引擎状态 + 空间配额；zvec 引擎，降级读旧 SQLite）
            composable(Routes.VECTOR_MEMORY) {
                VectorMemoryScreen(onBack = { navController.popBackStack() })
            }
            // 知识库（E：通用文档导入 → 段落切分+嵌入 → shared:kb 可问答；文档管理/语义搜索）
            composable(Routes.KNOWLEDGE_BASE) {
                com.pyassist.ui.tools.KnowledgeBaseScreen(
                    onBack = { navController.popBackStack() },
                    onOpenSearch = { q ->
                        navController.navigate("kbSearch/${java.net.URLEncoder.encode(q, "UTF-8")}")
                    }
                )
            }
            // 知识库检索结果页（可展开全文 + 出处：文档/段号/题号/相关度）
            composable(
                route = Routes.KB_SEARCH,
                arguments = listOf(navArgument("query") { type = NavType.StringType })
            ) {
                com.pyassist.ui.tools.KbSearchScreen(onBack = { navController.popBackStack() })
            }
            // 通知中心（F：通知聚合视图 + AI 摘要 + 静音规则管理）
            composable(Routes.NOTIFY_CENTER) {
                com.pyassist.ui.tools.NotifyCenterScreen(onBack = { navController.popBackStack() })
            }
            // 目标（目标引擎：长期目标的计划/进展一览；每日 8:00 自动推进）
            composable(Routes.GOALS) {
                com.pyassist.ui.tools.GoalScreen(onBack = { navController.popBackStack() })
            }
            // 智能任务（定时型技能任务的清单/启停/立即运行/模板一键创建）
            composable(Routes.SMART_TASKS) {
                com.pyassist.ui.tools.SmartTaskScreen(onBack = { navController.popBackStack() })
            }
            // 关注列表（常驻问答：悬而未决问题定期巡查的管理页——启停/新增/删除/hit 证据查看）
            composable(Routes.WATCHLIST) {
                com.pyassist.ui.tools.WatchlistScreen(onBack = { navController.popBackStack() })
            }
            // Watch 观察（运行时原语：持续观察资源→条件语义→动作；启停/立即观察/删除/判定详情）
            composable(Routes.WATCH) {
                com.pyassist.ui.tools.WatchScreen(onBack = { navController.popBackStack() })
            }
            // 时间线（全量记忆 T：App 使用会话/位置轨迹/通知按小时分组的数字足迹）
            composable(Routes.TIMELINE) {
                com.pyassist.ui.tools.TimelineScreen(onBack = { navController.popBackStack() })
            }
            // 个人时光机（屏幕文本采集管理：总开关/黑名单/保留天数/统计与最近预览）
            composable(Routes.TIMEMACHINE) {
                com.pyassist.ui.tools.TimeMachineScreen(onBack = { navController.popBackStack() })
            }
            // 世界模型（空间·足迹：设备感知心智实体层——概览/目录/社交共现图/详情重命名）
            composable(Routes.WORLD) {
                com.pyassist.ui.tools.WorldScreen(onBack = { navController.popBackStack() })
            }
            // 触发器总览（跨脚本/工作流全景 + 全局启停；?focus=script:N|workflow:N 预过滤——
            // 单脚本页/工作流铃铛的入口统一跳这里）
            composable(
                route = Routes.TRIGGER_OVERVIEW_ROUTE,
                arguments = listOf(navArgument("focus") { nullable = true; defaultValue = null })
            ) {
                com.pyassist.ui.triggers.TriggerOverviewScreen(
                    onBack = { navController.popBackStack() }
                )
            }
            // 场景模式（命名动作组合：列表 + 运行）
            composable(Routes.SCENES) {
                com.pyassist.ui.scene.SceneListScreen(
                    onBack = { navController.popBackStack() },
                    onEdit = { id -> navController.navigate(Routes.sceneEditor(id)) }
                )
            }
            // 场景编辑页（sceneId=0 新建）
            composable(
                route = Routes.SCENE_EDITOR,
                arguments = listOf(navArgument("sceneId") { type = NavType.LongType })
            ) { entry ->
                com.pyassist.ui.scene.SceneEditorScreen(
                    sceneId = entry.arguments?.getLong("sceneId") ?: 0L,
                    onBack = { navController.popBackStack() }
                )
            }
            // 技能管理（agent 任务模板：触发词 + 指令模板 + 工具白名单）
            composable(Routes.SKILLS) {
                com.pyassist.ui.skills.SkillListScreen(
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.REMOTE_FILES) {
                com.pyassist.ui.tools.RemoteFileScreen(
                    onBack = { navController.popBackStack() },
                    onPreviewFile = { host, token, path, name, size ->
                        navController.navigate(Routes.filePreview(host, token, path, name, size))
                    }
                )
            }
            composable(Routes.REMOTE_EXECUTE) {
                com.pyassist.ui.tools.RemoteExecuteScreen()
            }
            composable(
                route = Routes.FILE_PREVIEW_ROUTE,
                arguments = listOf(
                    navArgument("host") { type = NavType.StringType },
                    navArgument("token") { type = NavType.StringType },
                    navArgument("path") { type = NavType.StringType },
                    navArgument("name") { type = NavType.StringType },
                    navArgument("size") { type = NavType.LongType }
                )
            ) { entry ->
                fun dec(key: String) = java.net.URLDecoder.decode(
                    entry.arguments?.getString(key).orEmpty(), "UTF-8"
                ).let { if (it == " ") "" else it }
                com.pyassist.ui.tools.FilePreviewScreen(
                    deviceHost = dec("host"), deviceToken = dec("token"),
                    filePath = dec("path"), fileName = dec("name"),
                    fileSize = entry.arguments?.getLong("size") ?: 0L,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                Routes.PANEL,
                arguments = listOf(
                    navArgument("panelPath") { type = NavType.StringType },
                    navArgument("scriptDir") { type = NavType.StringType },
                )
            ) { entry ->
                val panelPath = entry.arguments?.getString("panelPath") ?: ""
                val scriptDir = entry.arguments?.getString("scriptDir") ?: ""
                com.pyassist.ui.panel.PanelScreen(
                    panelPath = java.net.URLDecoder.decode(panelPath, "UTF-8"),
                    scriptDir = java.net.URLDecoder.decode(scriptDir, "UTF-8"),
                    onBack = { navController.popBackStack() },
                    // link 原语跳面板：同路由再压栈（返回键可回到来源面板）
                    onOpenPanel = { pp, sd ->
                        val e1 = java.net.URLEncoder.encode(pp, "UTF-8")
                        val e2 = java.net.URLEncoder.encode(sd, "UTF-8")
                        navController.navigate("panel/$e1/$e2")
                    }
                    // 执行已内化到 PanelScreen（直接调 ExecutionBus 拿 logId 跟踪终态，驱动卡片四态）
                )
            }
            composable(
                Routes.WEBAPP,
                arguments = listOf(navArgument("appId") { type = NavType.StringType })
            ) { entry ->
                val appId = java.net.URLDecoder.decode(
                    entry.arguments?.getString("appId") ?: "", "UTF-8"
                )
                com.pyassist.webapp.WebAppScreen(
                    appId = appId,
                    onBack = { navController.popBackStack() },
                    onEditFile = { rel -> navController.navigate(Routes.webappFile(appId, rel)) }
                )
            }
            composable(
                Routes.WEBAPP_FILE,
                arguments = listOf(
                    navArgument("appId") { type = NavType.StringType },
                    navArgument("relPath") { type = NavType.StringType }
                )
            ) { entry ->
                com.pyassist.webapp.WebAppFileScreen(
                    appId = java.net.URLDecoder.decode(entry.arguments?.getString("appId") ?: "", "UTF-8"),
                    relPath = java.net.URLDecoder.decode(entry.arguments?.getString("relPath") ?: "", "UTF-8"),
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.DESIGNER) {
                com.pyassist.ui.designer.DesignerScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.NODE_LIBRARY) {
                NodeLibraryScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.PACKAGES) {
                PackageScreen(
                    onOpenDocs = { navController.navigate(Routes.DOCS) },
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.DOCS) {
                DocsScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.DATA) {
                DataScreen(onBack = { navController.popBackStack() })
            }
            // Step 31：设备管理（工具页第四个入口）；Step 42：跨端产物收件箱
            composable(Routes.DEVICES) {
                DeviceScreen(
                    onBack = { navController.popBackStack() },
                    onOpenInbox = { navController.navigate(Routes.DEVICE_INBOX) }
                )
            }
            composable(Routes.DEVICE_INBOX) {
                com.pyassist.ui.devices.InboxScreen(onBack = { navController.popBackStack() })
            }

            composable(Routes.KEEPALIVE_GUIDE) {
                KeepAliveGuideScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.VOICE_WAKE_SETTINGS) {
                VoiceWakeSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenAiEngine = { navController.navigate(Routes.AI_ENGINE_SETTINGS) }
                )
            }
            // AI 引擎管理中心：LLM 后端 / API Key 集中管理 / TTS 三个子页
            composable(Routes.AI_ENGINE_SETTINGS) {
                AiEngineSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenLlm = { navController.navigate(Routes.AI_LLM_SETTINGS) },
                    onOpenApiKeys = { navController.navigate(Routes.AI_API_KEYS) },
                    onOpenTts = { navController.navigate(Routes.AI_TTS_SETTINGS) },
                    onOpenVectorMemory = { navController.navigate(Routes.VECTOR_MEMORY) }
                )
            }
            composable(Routes.AI_LLM_SETTINGS) {
                LlmEngineSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenOpenAiProfiles = { navController.navigate(Routes.OPENAI_PROFILES) }
                )
            }
            composable(Routes.AI_API_KEYS) {
                ApiKeyManagerScreen(
                    onBack = { navController.popBackStack() },
                    onOpenOpenAiProfiles = { navController.navigate(Routes.OPENAI_PROFILES) }
                )
            }
            composable(Routes.AI_TTS_SETTINGS) {
                TtsEngineSettingsScreen(onBack = { navController.popBackStack() })
            }
            // OpenAI 兼容多平台管理（平台 = 名称/Base URL/模型/Key，点击行切换激活）
            composable(Routes.OPENAI_PROFILES) {
                OpenAiProfilesScreen(onBack = { navController.popBackStack() })
            }
            // Step 25：权限与授权汇总页（保活设置入口也挪进这里）
            composable(Routes.PERMISSIONS_SETTINGS) {
                PermissionsSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenKeepAlive = { navController.navigate(Routes.KEEPALIVE_GUIDE) }
                )
            }
            // 体设置页（主动智能/追求/交情/感官/飞轮的可视化开关）
            composable(Routes.BODY_SETTINGS) {
                BodySettingsScreen(
                    onBack = { navController.popBackStack() },
                    // 最近触发回看点击行 → 跳运行日志（Routes.LOG_DETAIL 先例；内部模块 scriptId=0 打开全量列表）
                    onOpenLog = { navController.navigate(Routes.logOf(it)) }
                )
            }
            // Step 37：互联设置页（token / HTTP 触发 / Web IDE / 深链）
            composable(Routes.INTERCONNECT_SETTINGS) {
                InterconnectSettingsScreen(onBack = { navController.popBackStack() })
            }
            // 备份与恢复页（P0 全量备份：列表/立即备份/恢复/自动备份/导出到电脑）
            composable(Routes.BACKUP_SETTINGS) {
                com.pyassist.ui.settings.BackupSettingsScreen(onBack = { navController.popBackStack() })
            }
            // 工作区位置页（产物归工作区 P0：当前位置 / 迁移向导 / 恢复默认）
            composable(Routes.WORKSPACE_SETTINGS) {
                com.pyassist.ui.settings.WorkspaceSettingsScreen(onBack = { navController.popBackStack() })
            }
            // 算力路由页（心智三件套收口面：六档光谱 per 功能，工作区 routing.json 同读同写）
            composable(Routes.MODEL_ROUTING) {
                com.pyassist.ui.settings.ModelRoutingScreen(onBack = { navController.popBackStack() })
            }
            // Ubuntu 环境页（设置项：rootfs 一键安装 / 重置生命周期；功能件在工具页）
            composable(Routes.UBUNTU_ENV) {
                com.pyassist.ui.settings.UbuntuEnvScreen(onBack = { navController.popBackStack() })
            }
            // Ubuntu 工具页（UX 重组：MCP 服务托管 / 常用环境 / 自定义命令 / 终端入口从设置页迁入）
            composable(Routes.UBUNTU_TOOLS) {
                com.pyassist.ui.tools.UbuntuToolsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenTerminal = { navController.navigate(Routes.UBUNTU_TERMINAL) }
                )
            }
            // MCP 客户端页（UX 重组：外部 MCP 服务清单管理 + 调用记录从「互联设置」迁入）
            composable(Routes.MCP_CLIENT) {
                com.pyassist.ui.tools.McpClientScreen(onBack = { navController.popBackStack() })
            }
            // 服务管家页（常驻服务：upy supervisor 托管的 proot 服务列表/启停/日志/预设安装）
            composable(Routes.SERVICES) {
                com.pyassist.ui.tools.ServicesScreen(onBack = { navController.popBackStack() })
            }
            // 插件管理页（P2：六面能力单元安装/启停/详情/卸载）
            composable(Routes.PLUGINS) {
                com.pyassist.ui.tools.PluginsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenWebApp = { appId -> navController.navigate(com.pyassist.ui.navigation.Routes.webapp(appId)) }
                )
            }
            // 能力目录页（统一能力注册表第二波：工具组/MCP/脚本/WebApp/worker 一览 + 搜索）
            composable(Routes.CAPABILITY) {
                com.pyassist.ui.tools.CapabilityScreen(onBack = { navController.popBackStack() })
            }
            // 自主账本页（S4b：token 开销趋势/无头任务明细/提案采纳率/技能触发榜）
            composable(Routes.AUTONOMY_LEDGER) {
                com.pyassist.ui.tools.AutonomyLedgerScreen(
                    onBack = { navController.popBackStack() },
                    onOpenActionAudit = { navController.navigate(Routes.ACTION_AUDIT) }
                )
            }
            // 行动审计页（缺口① Step2：agent 写操作逐笔留痕 + 人手撤销，停用优先全可恢复）
            composable(Routes.ACTION_AUDIT) {
                com.pyassist.ui.tools.ActionAuditScreen(onBack = { navController.popBackStack() })
            }
            // Ubuntu 行式终端页（P3：长活 bash 会话，@Singleton 持有，离开保留回来重连）
            composable(Routes.UBUNTU_TERMINAL) {
                com.pyassist.ui.settings.UbuntuTerminalScreen(onBack = { navController.popBackStack() })
            }
            // Step 45：快捷入口管理页（磁贴槽位 / 桌面小组件绑定）
            composable(Routes.SHORTCUT_CENTER) {
                ShortcutCenterScreen(onBack = { navController.popBackStack() })
            }
            }
        }
        // 胶囊底栏浮层：仅一级 Tab 页显示（destination 驱动）；AI 抽屉开时滑出渐隐（布局保留防抽搐）
        if (currentTabIndex >= 0) {
            com.pyassist.ui.theme.LiquidTabBar(
                tabs = visibleDests.map {
                    com.pyassist.ui.theme.LiquidTab(
                        it.icon, it.label, it.iconOutline,
                        badge = it.route == Routes.AI_HUB && chatUnread > 0  // AI 主动消息未读圆点
                    )
                },
                selectedIndex = currentTabIndex,
                // 点按即跳；拖钮全程只动旋钮（组件内部消化进度），release 落点才回调这里一次
                onSelect = { index ->
                    if (!TabConfig.tabBarInteractive(currentRoute)) return@LiquidTabBar
                    visibleDests.getOrNull(index)?.let { selectTab(it.route) }
                },
                backdrop = backdrop,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .graphicsLayer {
                        alpha = 1f - 0.15f * barMinimize.value
                        translationY = 12.dp.toPx() * barMinimize.value
                        val minScale = 1f - 0.04f * barMinimize.value
                        scaleX = minScale
                        scaleY = minScale
                    }
            )
        }
    }
    }
}
