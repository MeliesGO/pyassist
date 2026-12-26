package com.pyassist.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.trigger.manual.FloatingBubbleService
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.common.SearchCapsule
import com.pyassist.ui.lock.AppLock
import com.pyassist.ui.navigation.Routes
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.EmptyState
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.LeadingIconBadge
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.topBarScrollProgress

/**
 * 设置页（我的 → 设置二级页）：顶栏搜索（SettingsSearchIndex 直达）+ 7 个清晰分组
 * （模型与引擎 / 助手与语音 / 连接与设备 / 运行环境与扩展 / 安全与权限 / 数据与存储 / 外观与布局）。
 * 迁移说明：常用区（最近修改/置顶）已移除；运行日志/触发器/场景/节点/技能/目标/智能任务等
 * 功能入口回归「自动化」「助手」Tab，设置搜索仍可直达。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenVoiceWake: () -> Unit,
    onOpenAiEngine: () -> Unit,
    onOpenBodySettings: () -> Unit = {},
    onOpenPermissions: () -> Unit,
    onOpenInterconnect: () -> Unit,
    onOpenShortcutCenter: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenWorkspaceSettings: () -> Unit,
    onOpenUbuntuEnv: () -> Unit,
    onOpenLocalModels: () -> Unit,
    onOpenEnv: () -> Unit = {},
    onOpenData: () -> Unit = {},
    onOpenLlm: () -> Unit = {},
    onOpenApiKeys: () -> Unit = {},
    onOpenTts: () -> Unit = {},
    onOpenProfiles: () -> Unit = {},
    onOpenModelRouting: () -> Unit = {},
    onOpenPersona: () -> Unit = {},
    onOpenServices: () -> Unit = {},
    onOpenMcp: () -> Unit = {},
    onOpenPlugins: () -> Unit = {},
    onOpenVectorMemory: () -> Unit = {},
    onOpenKeepAlive: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenTriggerOverview: () -> Unit = {},
    onOpenScenes: () -> Unit = {},
    onOpenNodeLibrary: () -> Unit = {},
    onOpenSkills: () -> Unit = {},
    onOpenGoals: () -> Unit = {},
    onOpenSmartTasks: () -> Unit = {},
    onOpenDevices: () -> Unit = {},
    onOpenRemoteFiles: () -> Unit = {},
    onOpenRemoteExecute: () -> Unit = {}
) {
    val context = LocalContext.current
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var floatingEnabled by remember {
        mutableStateOf(FloatingBubbleService.prefs(context).getBoolean(FloatingBubbleService.KEY_FLOATING_ENABLED, false))
    }
    var voiceWakeEnabled by remember { mutableStateOf(VoiceWakeService.isEnabled(context)) }
    var micGranted by remember {
        mutableStateOf(isPermissionGranted(context, Manifest.permission.RECORD_AUDIO))
    }
    val voiceWakeWord = remember {
        VoiceWakeService.prefs(context).getString(VoiceWakeService.KEY_WAKE_WORD, VoiceWakeService.DEFAULT_WAKE_WORD)
            ?: VoiceWakeService.DEFAULT_WAKE_WORD
    }
    var appLockEnabled by remember { mutableStateOf(AppLock.isEnabled(context)) }
    val appPrefs = remember { context.getSharedPreferences("pyassist_prefs", Context.MODE_PRIVATE) }
    var showScripts by remember { mutableStateOf(appPrefs.getBoolean("show_scripts_tab", true)) }
    var showWorkflows by remember { mutableStateOf(appPrefs.getBoolean("show_workflows_tab", true)) }
    var themeMode by remember { mutableStateOf(com.pyassist.ui.theme.ThemeMode.fromPrefs(appPrefs)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canOverlay = Settings.canDrawOverlays(context)
                floatingEnabled = FloatingBubbleService.prefs(context)
                    .getBoolean(FloatingBubbleService.KEY_FLOATING_ENABLED, false)
                voiceWakeEnabled = VoiceWakeService.isEnabled(context)
                micGranted = isPermissionGranted(context, Manifest.permission.RECORD_AUDIO)
                appLockEnabled = AppLock.isEnabled(context)
                themeMode = com.pyassist.ui.theme.ThemeMode.fromPrefs(appPrefs)
                if (floatingEnabled && canOverlay) FloatingBubbleService.start(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun openSearched(route: String) {
        when (route) {
            Routes.VOICE_WAKE_SETTINGS -> onOpenVoiceWake()
            Routes.AI_ENGINE_SETTINGS -> onOpenAiEngine()
            Routes.AI_LLM_SETTINGS -> onOpenLlm()
            Routes.AI_API_KEYS -> onOpenApiKeys()
            Routes.AI_TTS_SETTINGS -> onOpenTts()
            Routes.OPENAI_PROFILES -> onOpenProfiles()
            Routes.MODEL_ROUTING -> onOpenModelRouting()
            Routes.LOCAL_MODELS -> onOpenLocalModels()
            Routes.VECTOR_MEMORY -> onOpenVectorMemory()
            Routes.AI_CHAT, Routes.AI_HUB -> onOpenPersona()
            Routes.BODY_SETTINGS -> onOpenBodySettings()
            Routes.INTERCONNECT_SETTINGS -> onOpenInterconnect()
            Routes.SHORTCUT_CENTER -> onOpenShortcutCenter()
            Routes.REMOTE_FILES -> onOpenRemoteFiles()
            Routes.REMOTE_EXECUTE -> onOpenRemoteExecute()
            Routes.DEVICES -> onOpenDevices()
            Routes.ENV_SETTINGS -> onOpenEnv()
            Routes.UBUNTU_ENV -> onOpenUbuntuEnv()
            Routes.UBUNTU_TOOLS -> onOpenEnv()
            Routes.SERVICES -> onOpenServices()
            Routes.MCP_CLIENT -> onOpenMcp()
            Routes.PLUGINS -> onOpenPlugins()
            Routes.CAPABILITY -> onOpenEnv()
            Routes.PERMISSIONS_SETTINGS -> onOpenPermissions()
            Routes.KEEPALIVE_GUIDE -> onOpenKeepAlive()
            Routes.BACKUP_SETTINGS -> onOpenBackup()
            Routes.WORKSPACE_SETTINGS -> onOpenWorkspaceSettings()
            Routes.DATA_SETTINGS -> onOpenData()
            Routes.LOGS -> onOpenLogs()
            Routes.TRIGGER_OVERVIEW -> onOpenTriggerOverview()
            Routes.SCENES -> onOpenScenes()
            Routes.NODE_LIBRARY -> onOpenNodeLibrary()
            Routes.SKILLS -> onOpenSkills()
            Routes.GOALS -> onOpenGoals()
            Routes.SMART_TASKS -> onOpenSmartTasks()
            // 本页内直操作项（外观/悬浮球/启动锁）：搜索点选后停留在本页
            Routes.MY_SETTINGS, Routes.SETTINGS -> Unit
        }
    }

    var searchQuery by remember { mutableStateOf("") }
    val searching = searchQuery.isNotBlank()
    val settingsScrollState = rememberScrollState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "设置",
                onBack = onBack,
                scrollProgress = topBarScrollProgress(settingsScrollState)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(settingsScrollState)
                .padding(bottom = 24.dp)
        ) {
            SearchCapsule(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索设置（模型 / 音色 / 备份）"
            )

            if (searching) {
                val results = remember(searchQuery) { SettingsSearchIndex.filter(searchQuery) }
                SettingsGroupHeader("搜索结果（${results.size}）")
                if (results.isEmpty()) {
                    EmptyState(
                        icon = Icons.Default.Search,
                        title = "没有匹配的设置项",
                        hint = "没有找到「$searchQuery」，换个关键词试试",
                        modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
                    )
                } else {
                    SettingsCard {
                        results.forEachIndexed { index, entry ->
                            if (index > 0) ContentSectionDivider()
                            ContentSectionRow(onClick = {
                                searchQuery = ""
                                openSearched(entry.route)
                            }) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(entry.title, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        entry.group + entry.highlightKey?.let { " · $it" }.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                                Icon(
                                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            } else {
                SettingsContentScope {
                    // ─── 模型与引擎 ───
                    SettingsGroupHeader("模型与引擎")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "AI 引擎",
                            subtitle = "大模型平台、API Key、语音合成与语义记忆",
                            icon = Icons.Default.Star,
                            onClick = onOpenAiEngine
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "算力路由",
                            subtitle = "每类任务用云端还是本地、用大模型还是小模型",
                            icon = Icons.Default.Share,
                            onClick = onOpenModelRouting
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "本地模型",
                            subtitle = "离线语音与本地大模型的下载、配额与试听",
                            icon = Icons.Default.Build,
                            onClick = onOpenLocalModels
                        )
                    }

                    // ─── 助手与语音 ───
                    SettingsGroupHeader("助手与语音")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "人格卡",
                            subtitle = "助手人设、开场白与音色绑定（可在对话页点头像编辑）",
                            icon = Icons.Default.Person,
                            onClick = onOpenPersona
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "语音助手",
                            subtitle = when {
                                voiceWakeEnabled && micGranted -> "已开启，说「$voiceWakeWord」唤醒"
                                voiceWakeEnabled -> "已开启但麦克风权限被回收，点进详情重新授权"
                                else -> "已关闭，开启后说「$voiceWakeWord」唤醒"
                            },
                            icon = Icons.Default.Face,
                            subtitleIsError = voiceWakeEnabled && !micGranted,
                            onClick = onOpenVoiceWake
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "主动行为",
                            subtitle = "什么时候主动开口，以及追求/交情/感官/飞轮等开关",
                            icon = Icons.Default.Home,
                            onClick = onOpenBodySettings
                        )
                    }

                    // ─── 连接与设备 ───
                    SettingsGroupHeader("连接与设备")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "互联设置",
                            subtitle = "连接凭证、HTTP 触发、Web IDE、pyassist:// 深链",
                            icon = Icons.Default.Share,
                            onClick = onOpenInterconnect
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "设备管理",
                            subtitle = "多设备配对与电脑端联动",
                            icon = Icons.Default.Build,
                            onClick = onOpenDevices
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "远程文件",
                            subtitle = "浏览已配对设备上的文件",
                            icon = Icons.Default.Share,
                            onClick = onOpenRemoteFiles
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "远程执行",
                            subtitle = "在已配对设备上执行命令",
                            icon = Icons.Default.PlayArrow,
                            onClick = onOpenRemoteExecute
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "快捷入口",
                            subtitle = "快速设置磁贴、桌面小组件绑定的脚本",
                            icon = Icons.Default.PlayArrow,
                            onClick = onOpenShortcutCenter
                        )
                    }

                    // ─── 运行环境与扩展 ───
                    SettingsGroupHeader("运行环境与扩展")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "运行环境",
                            subtitle = "Ubuntu、服务管家、MCP 客户端、插件、Shizuku",
                            icon = Icons.Default.Build,
                            onClick = onOpenEnv
                        )
                    }

                    // ─── 安全与权限 ───
                    SettingsGroupHeader("安全与权限")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "权限与授权",
                            subtitle = "通知监听、无障碍、定位/蓝牙等运行时权限、文件访问、后台保活",
                            icon = Icons.Default.Lock,
                            onClick = onOpenPermissions
                        )
                        ContentSectionDivider()
                        SettingsSwitchRow(
                            title = "悬浮球",
                            subtitle = when {
                                floatingEnabled && canOverlay -> "已开启，点击悬浮球展开脚本面板"
                                !canOverlay -> "未授权悬浮窗权限，点开关去授权"
                                else -> "已关闭"
                            },
                            subtitleIsError = !canOverlay,
                            checked = floatingEnabled && canOverlay,
                            icon = Icons.Default.PlayArrow,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    if (!Settings.canDrawOverlays(context)) {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}")
                                            )
                                        )
                                    } else {
                                        FloatingBubbleService.prefs(context).edit()
                                            .putBoolean(FloatingBubbleService.KEY_FLOATING_ENABLED, true).apply()
                                        FloatingBubbleService.start(context)
                                        floatingEnabled = true
                                    }
                                } else {
                                    FloatingBubbleService.prefs(context).edit()
                                        .putBoolean(FloatingBubbleService.KEY_FLOATING_ENABLED, false).apply()
                                    FloatingBubbleService.stop(context)
                                    floatingEnabled = false
                                }
                            }
                        )
                        ContentSectionDivider()
                        SettingsSwitchRow(
                            title = "启动锁",
                            subtitle = if (AppLock.isSupported()) "开启后进入 App 需要指纹/系统解锁"
                            else "系统版本过低（需 Android 9 及以上），不可用",
                            checked = appLockEnabled,
                            enabled = AppLock.isSupported(),
                            icon = Icons.Default.Lock,
                            onCheckedChange = { checked ->
                                AppLock.setEnabled(context, checked)
                                appLockEnabled = checked
                            }
                        )
                    }

                    // ─── 数据与存储 ───
                    SettingsGroupHeader("数据与存储")
                    SettingsCard {
                        SettingsEntryRow(
                            title = "备份与恢复",
                            subtitle = "全量备份、自动备份、从备份恢复",
                            icon = Icons.Default.Refresh,
                            onClick = onOpenBackup
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "工作区位置",
                            subtitle = "脚本、工作流、WebApp 等文件的存放位置",
                            icon = Icons.Default.Home,
                            onClick = onOpenWorkspaceSettings
                        )
                        ContentSectionDivider()
                        SettingsEntryRow(
                            title = "存储与用量",
                            subtitle = "应用占用空间、云端 token 用量",
                            icon = Icons.Default.DateRange,
                            onClick = onOpenData
                        )
                    }

                    // ─── 外观与布局 ───
                    SettingsGroupHeader("外观与布局")
                    SettingsCard {
                        var themeMenuOpen by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LeadingIconBadge(icon = Icons.Default.Face)
                            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                Text("深色模式", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "跟随系统 / 浅色 / 深色，切换即时生效",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            Box {
                                TextButton(onClick = { themeMenuOpen = true }) { Text(themeMode.label) }
                                GlassDropdownMenu(expanded = themeMenuOpen, onDismissRequest = { themeMenuOpen = false }) {
                                    com.pyassist.ui.theme.ThemeMode.entries.forEach { mode ->
                                        DropdownMenuItem(
                                            text = { Text(mode.label) },
                                            trailingIcon = if (mode == themeMode) {
                                                {
                                                    Icon(
                                                        Icons.Default.Check,
                                                        contentDescription = "当前",
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            } else null,
                                            onClick = {
                                                themeMode = mode
                                                appPrefs.edit().putString(com.pyassist.ui.theme.ThemeMode.KEY_THEME_MODE, mode.name).apply()
                                                themeMenuOpen = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        ContentSectionDivider()
                        var showBgSheet by remember { mutableStateOf(false) }
                        SettingsEntryRow(
                            title = "背景个性化",
                            subtitle = "全 App 玻璃质感底色：极光 / 渐变 / 图片",
                            icon = Icons.Default.Create,
                            onClick = { showBgSheet = true }
                        )
                        if (showBgSheet) {
                            BackgroundSheet(onDismiss = { showBgSheet = false })
                        }
                        ContentSectionDivider()
                        SettingsSwitchRow(
                            title = "自动化页显示「脚本」分段",
                            subtitle = "关闭后自动化页只显示工作流（两段都关则整个 Tab 隐藏）",
                            checked = showScripts,
                            icon = Icons.Default.PlayArrow,
                            onCheckedChange = { checked ->
                                showScripts = checked
                                appPrefs.edit().putBoolean("show_scripts_tab", checked).apply()
                            }
                        )
                        ContentSectionDivider()
                        SettingsSwitchRow(
                            title = "自动化页显示「工作流」分段",
                            subtitle = "关闭后自动化页只显示脚本（两段都关则整个 Tab 隐藏）",
                            checked = showWorkflows,
                            icon = Icons.Default.Share,
                            onCheckedChange = { checked ->
                                showWorkflows = checked
                                appPrefs.edit().putBoolean("show_workflows_tab", checked).apply()
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 设置项开关行（图标 + 标题 + 说明 + 右侧开关），主页直操作项共用。 */
@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    subtitleIsError: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            LeadingIconBadge(
                icon = icon,
                tint = if (subtitleIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(
            modifier = (if (icon != null) Modifier.weight(1f).padding(start = 12.dp) else Modifier.weight(1f))
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (subtitleIsError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

/** 设置项入口行（图标容器 + 标题 + 说明 + 右箭头，整行可点），设置主页与 AI 引擎管理中心共用。 */
@Composable
internal fun SettingsEntryRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    subtitleIsError: Boolean = false,
    onClick: () -> Unit
) {
    ContentSectionRow(onClick = onClick) {
        LeadingIconBadge(
            icon = icon,
            tint = if (subtitleIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (subtitleIsError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 运行时权限授权状态（checkSelfPermission）。 */
private fun isPermissionGranted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
