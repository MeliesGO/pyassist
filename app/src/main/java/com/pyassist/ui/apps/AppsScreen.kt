package com.pyassist.ui.apps

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ShoppingCart
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.db.ScriptEntity
import com.pyassist.ui.panel.PanelGlyph
import com.pyassist.ui.scripts.NameInputDialog
import com.pyassist.ui.scripts.ScriptListViewModel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.LeadingIconBadge
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTokens
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.topBarScrollProgress

/**
 * 「空间」一级 Tab：单级分段【应用｜知识｜足迹】，无二级顶导航。
 * 应用 = WebApp 容器与经典面板统一宫格（类型徽标区分，置顶优先）+ 尾部独立「管理」组
 * （工作区/包管理，不与应用对象混排）；新建/导入/画板收进顶栏 + 菜单。
 * 知识 = 知识库/向量记忆库；足迹 = 时间线/时光机/通知中心/共享数据。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(
    onOpenWebApp: (String) -> Unit,
    onEditWebAppFile: (String, String) -> Unit,
    onOpenPanel: (String, String) -> Unit,
    onOpenDesigner: () -> Unit,
    onOpenWorkspace: () -> Unit = {},
    onOpenPackages: () -> Unit = {},
    onOpenKnowledgeBase: () -> Unit = {},
    onOpenVectorMemory: () -> Unit = {},
    onOpenTimeline: () -> Unit = {},
    onOpenTimeMachine: () -> Unit = {},
    onOpenNotifyCenter: () -> Unit = {},
    onOpenWorld: () -> Unit = {},
    onOpenData: () -> Unit = {},
    viewModel: ScriptListViewModel = hiltViewModel()
) {
    val panels by viewModel.panels.collectAsState()
    val webapps by viewModel.webapps.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    // 面板是文件（非 Room）、WebApp 是容器目录：外部/AI 建的要回到前台重扫才看得到
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPanels()
                viewModel.refreshWebApps()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var spaceTab by rememberSaveable { mutableStateOf(0) }   // 0=应用 1=知识 2=足迹
    // 分段主宫格/滚动态提升：顶栏 scroll edge（采当前分段）+ 底栏滚动收放上报
    val appsGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val knowledgeScroll = rememberScrollState()
    val footprintScroll = rememberScrollState()
    val appsProgress = topBarScrollProgress(appsGridState)
    val knowledgeProgress = topBarScrollProgress(knowledgeScroll)
    val footprintProgress = topBarScrollProgress(footprintScroll)
    var showCreateMenu by rememberSaveable { mutableStateOf(false) }
    var showCreateWebAppDialog by rememberSaveable { mutableStateOf(false) }
    var showCreatePanelDialog by rememberSaveable { mutableStateOf(false) }
    var webAppMenuTarget by remember { mutableStateOf<ScriptListViewModel.WebAppItem?>(null) }
    var webAppDeleteTarget by remember { mutableStateOf<ScriptListViewModel.WebAppItem?>(null) }
    var webAppFilesTarget by remember { mutableStateOf<ScriptListViewModel.WebAppItem?>(null) }
    var webAppRenameTarget by remember { mutableStateOf<ScriptListViewModel.WebAppItem?>(null) }
    var panelMenuTarget by remember { mutableStateOf<ScriptListViewModel.PanelInfo?>(null) }
    var panelDeleteTarget by remember { mutableStateOf<ScriptListViewModel.PanelInfo?>(null) }

    // 导入 WebApp 容器包（zip）
    val webAppImportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            viewModel.importWebApp(it) { msg ->
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "空间",
                scrollProgress = when (spaceTab) {
                    0 -> appsProgress
                    1 -> knowledgeProgress
                    else -> footprintProgress
                },
                actions = {
                    if (spaceTab == 0) {
                        // 新建按钮：主色实心圆钮，作为页面唯一主行动（菜单内分流 WebApp/面板/画板/导入）
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                                .clickable { showCreateMenu = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Add, contentDescription = "新建",
                                tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            LiquidSegmented(
                options = listOf("应用", "知识", "足迹"),
                selectedIndex = spaceTab,
                onSelect = { spaceTab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            Spacer(Modifier.height(10.dp))
            when (spaceTab) {
                0 -> AppsGrid(
                    webapps = webapps,
                    panels = panels,
                    gridState = appsGridState,
                    onOpenWebApp = onOpenWebApp,
                    onOpenPanel = { onOpenPanel(it.panelPath, it.scriptDir) },
                    onWebAppMenu = { webAppMenuTarget = it },
                    onPanelMenu = { panelMenuTarget = it },
                    onCreateExampleWebApp = {
                        viewModel.createExampleWebApp { appId ->
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                onOpenWebApp(appId)
                            }
                        }
                    },
                    onCreateExamplePanel = {
                        viewModel.createExamplePanel { panelPath, scriptDir ->
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                onOpenPanel(panelPath, scriptDir)
                            }
                        }
                    },
                    onOpenWorkspace = onOpenWorkspace,
                    onOpenPackages = onOpenPackages
                )
                1 -> SpaceLinksPage(
                    scrollState = knowledgeScroll,
                    sections = listOf(
                        "知识管理" to listOf(
                            SpaceLink(Icons.Default.Search, "知识库", "导入文档/网页成私人知识，AI 可检索问答", onOpenKnowledgeBase),
                            SpaceLink(Icons.Default.Favorite, "向量记忆库", "Agent 长期记忆：查看/检索/按来源筛选/清理", onOpenVectorMemory)
                        )
                    )
                )
                else -> SpaceLinksPage(
                    scrollState = footprintScroll,
                    sections = listOf(
                        "记忆足迹" to listOf(
                            SpaceLink(Icons.Default.DateRange, "时间线", "你的数字足迹：App 使用/位置轨迹/通知，按小时回看", onOpenTimeline),
                            SpaceLink(Icons.Default.Refresh, "时光机", "看过的屏幕内容，可问 AI 回忆", onOpenTimeMachine),
                            SpaceLink(Icons.Default.Notifications, "通知中心", "通知聚合 / AI 摘要 / 高频噪音一键静音", onOpenNotifyCenter),
                            SpaceLink(Icons.Default.Share, "世界模型", "设备感知的心智实体层：来往会话/人物/组织/常用 App/常去地点 + 社交共现关系图", onOpenWorld)
                        ),
                        "数据" to listOf(
                            SpaceLink(Icons.Default.AccountBox, "共享数据", "查看脚本间共享的状态数据（PyBus State）", onOpenData)
                        )
                    )
                )
            }
        }
    }

    // ─── 新建菜单（顶栏 + 唯一主行动分流）───
    if (showCreateMenu) {
        GlassDialog(
            onDismissRequest = { showCreateMenu = false },
            title = { Text("新建") },
            text = {
                Column {
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        showCreateMenu = false
                        showCreateWebAppDialog = true
                    }.padding(vertical = 10.dp)) { Text("新建 WebApp（React/htm 容器）") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        showCreateMenu = false
                        showCreatePanelDialog = true
                    }.padding(vertical = 10.dp)) { Text("新建面板（脚本组合卡）") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        showCreateMenu = false
                        onOpenDesigner()
                    }.padding(vertical = 10.dp)) { Text("画板（低代码拖拽组合卡）") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        showCreateMenu = false
                        try {
                            webAppImportLauncher.launch("application/zip")
                        } catch (_: Exception) {
                            webAppImportLauncher.launch("*/*")
                        }
                    }.padding(vertical = 10.dp)) { Text("导入容器包（zip）") }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showCreateMenu = false }) { Text("取消") } }
        )
    }

    // ─── 面板右键菜单 ───
    panelMenuTarget?.let { panel ->
        GlassDialog(
            onDismissRequest = { panelMenuTarget = null },
            title = { Text(panel.name) },
            text = {
                Column {
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        panelMenuTarget = null
                        onOpenPanel(panel.panelPath, panel.scriptDir)
                    }.padding(vertical = 10.dp)) { Text("打开面板") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        panelMenuTarget = null
                        viewModel.createPanelScript(panel.scriptDir, "新脚本") { scriptName ->
                            android.widget.Toast.makeText(context, "已创建: $scriptName", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }.padding(vertical = 10.dp)) { Text("新建脚本") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        val target = panelMenuTarget
                        panelMenuTarget = null
                        if (target != null) {
                            // 面板目录本地脚本注册进脚本库（文件夹=面板名），panel.json 引用重写为 @uuid
                            viewModel.importPanelScriptsToLibrary(target.panelPath, target.scriptDir) { msg ->
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }.padding(vertical = 10.dp)) { Text("脚本入库（移入脚本库）") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        // 二次确认：deletePanel 是 deleteRecursively 整目录删除，误点不可恢复
                        panelDeleteTarget = panelMenuTarget
                        panelMenuTarget = null
                    }.padding(vertical = 10.dp)) { Text("删除面板", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { panelMenuTarget = null }) { Text("取消") } }
        )
    }

    // 删除面板二次确认（整目录递归删除，无回收站）
    panelDeleteTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { panelDeleteTarget = null },
            title = { Text("删除面板「${target.name}」？") },
            text = { Text("面板定义和面板目录将一并删除（已入库的脚本不受影响）。此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    panelDeleteTarget = null
                    viewModel.deletePanel(target.panelPath, target.scriptDir)
                    android.widget.Toast.makeText(context, "已删除: ${target.name}", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { panelDeleteTarget = null }) { Text("取消") } }
        )
    }

    // ─── WebApp 容器：菜单 / 删除确认 / 重命名 / 文件选择 / 新建对话框 ───
    webAppMenuTarget?.let { app ->
        GlassDialog(
            onDismissRequest = { webAppMenuTarget = null },
            title = { Text(app.name) },
            text = {
                Column {
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        val id = app.appId
                        webAppMenuTarget = null
                        onOpenWebApp(id)
                    }.padding(vertical = 10.dp)) { Text("打开应用") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        webAppMenuTarget = null
                        viewModel.toggleWebAppPin(app.appId)
                    }.padding(vertical = 10.dp)) { Text(if (app.pinned) "取消置顶" else "置顶") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        webAppMenuTarget = null
                        val requested = com.pyassist.trigger.manual.ShortcutHelper.createOrUpdateWebapp(
                            context, app.appId, app.name, app.icon.ifBlank { "🌐" })
                        android.widget.Toast.makeText(
                            context,
                            if (requested) "已请求添加到桌面"
                            else "当前桌面不支持自动钉快捷方式：长按桌面 PyAssist 图标，把「打开应用」快捷方式拖出来即可",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }.padding(vertical = 10.dp)) { Text("钉到桌面") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        webAppMenuTarget = null
                        webAppRenameTarget = app
                    }.padding(vertical = 10.dp)) { Text("重命名") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        webAppMenuTarget = null
                        webAppFilesTarget = app
                    }.padding(vertical = 10.dp)) { Text("编辑文件") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        val id = app.appId
                        webAppMenuTarget = null
                        viewModel.exportWebApp(id) { msg ->
                            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }.padding(vertical = 10.dp)) { Text("导出（zip 到文档目录）") }
                    Divider()
                    Row(modifier = Modifier.fillMaxWidth().clickable {
                        webAppMenuTarget = null
                        webAppDeleteTarget = app
                    }.padding(vertical = 10.dp)) { Text("删除应用", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { webAppMenuTarget = null }) { Text("取消") } }
        )
    }

    // 重命名对话框（只改展示名；appId 目录名不动 → 快捷方式/状态/授权不断）
    webAppRenameTarget?.let { target ->
        NameInputDialog(
            title = "重命名应用",
            initial = target.name,
            onDismiss = { webAppRenameTarget = null },
            onConfirm = { newName ->
                webAppRenameTarget = null
                viewModel.renameWebApp(target.appId, newName) { ok ->
                    android.widget.Toast.makeText(
                        context, if (ok) "已重命名为「$newName」" else "重命名失败（名称为空或应用不存在）",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    // WebApp 文件选择器：列出容器内文本文件，点了进编辑器
    webAppFilesTarget?.let { app ->
        val files = remember(app.appId) {
            com.pyassist.webapp.listEditableFiles(
                com.pyassist.webapp.WebAppStore.appDir(context, app.appId)
            )
        }
        GlassDialog(
            onDismissRequest = { webAppFilesTarget = null },
            title = { Text("编辑文件 · ${app.name}") },
            text = {
                Column {
                    files.forEach { rel ->
                        Row(modifier = Modifier.fillMaxWidth().clickable {
                            webAppFilesTarget = null
                            onEditWebAppFile(app.appId, rel)
                        }.padding(vertical = 10.dp)) {
                            Text(rel, style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace)
                        }
                    }
                    if (files.isEmpty()) {
                        Text("容器内没有可编辑的文本文件", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { webAppFilesTarget = null }) { Text("取消") } }
        )
    }

    webAppDeleteTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { webAppDeleteTarget = null },
            title = { Text("删除应用「${target.name}」？") },
            text = { Text("容器目录（含 manifest/前端/脚本/资源）与状态、授权记录将一并删除。此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteWebApp(target.appId)
                    webAppDeleteTarget = null
                    android.widget.Toast.makeText(context, "已删除: ${target.name}", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { webAppDeleteTarget = null }) { Text("取消") } }
        )
    }

    if (showCreateWebAppDialog) {
        NameInputDialog(
            title = "新建应用（WebApp 容器）",
            initial = "",
            onDismiss = { showCreateWebAppDialog = false },
            onConfirm = { name ->
                showCreateWebAppDialog = false
                viewModel.createWebApp(name) { appId ->
                    onOpenWebApp(appId)
                }
            }
        )
    }

    if (showCreatePanelDialog) {
        CreatePanelDialog(
            selectedScripts = emptyList(),
            viewModel = viewModel,
            onDismiss = { showCreatePanelDialog = false },
            onOpenPanel = onOpenPanel
        )
    }
}

/** 应用统一宫格（2 列）：WebApp 容器（置顶优先）+ 经典面板混排、类型徽标区分；空族补示例引导卡；尾部独立「管理」组。 */
@Composable
private fun AppsGrid(
    webapps: List<ScriptListViewModel.WebAppItem>,
    panels: List<ScriptListViewModel.PanelInfo>,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onOpenWebApp: (String) -> Unit,
    onOpenPanel: (ScriptListViewModel.PanelInfo) -> Unit,
    onWebAppMenu: (ScriptListViewModel.WebAppItem) -> Unit,
    onPanelMenu: (ScriptListViewModel.PanelInfo) -> Unit,
    onCreateExampleWebApp: () -> Unit,
    onCreateExamplePanel: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenPackages: () -> Unit
) {
    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxSize().bottomBarScrollSink(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp, end = 16.dp,
            bottom = 16.dp + LiquidTabBarClearance
        ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(webapps.sortedByDescending { it.pinned }, key = { "webapp_${it.appId}" }) { app ->
            SpaceTile(
                name = app.name,
                type = "WebApp",
                pinned = app.pinned,
                onOpen = { onOpenWebApp(app.appId) },
                onMenu = { onWebAppMenu(app) }
            ) {
                Text(app.icon.ifBlank { "🌐" }, fontSize = 18.sp)
            }
        }
        items(panels, key = { "panel_${it.panelPath}" }) { panel ->
            SpaceTile(
                name = panel.name,
                type = "面板",
                pinned = false,
                onOpen = { onOpenPanel(panel) },
                onMenu = { onPanelMenu(panel) }
            ) {
                PanelGlyph(
                    panel.icon.ifBlank { "phone" }, size = 22.dp,
                    tint = MaterialTheme.colorScheme.onSurface, fallbackFontSize = 18.sp
                )
            }
        }
        if (webapps.isEmpty()) {
            item(key = "create_example_webapp") {
                ExampleTile(
                    title = "创建示例应用",
                    subtitle = "3D 天气 · three.js+双引擎",
                    onClick = onCreateExampleWebApp
                )
            }
        }
        if (panels.isEmpty()) {
            item(key = "create_example_panel") {
                ExampleTile(
                    title = "创建示例面板",
                    subtitle = "智能家居演示",
                    onClick = onCreateExamplePanel
                )
            }
        }
        // 管理组：页级工具入口，独立过线分组置于宫格尾部，不与应用对象混排
        item(key = "space_manage", span = { GridItemSpan(maxLineSpan) }) {
            Column(modifier = Modifier.fillMaxWidth()) {
                ContentSectionHeader("管理")
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    ContentSectionRow(onClick = onOpenWorkspace) {
                        LeadingIconBadge(icon = Icons.Default.Create)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text("工作区", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "多文件项目、数据处理器、文档（AI 编码作品在这里）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    ContentSectionDivider()
                    ContentSectionRow(onClick = onOpenPackages) {
                        LeadingIconBadge(icon = Icons.Default.ShoppingCart)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text("包管理", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "安装/卸载 Python 第三方包",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 统一应用磁贴：平面实底卡 + 图标块 + 置顶标 + ⋮ + 名称 + 类型徽标。 */
@Composable
private fun SpaceTile(
    name: String,
    type: String,
    pinned: Boolean,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
    glyph: @Composable () -> Unit
) {
    ContentCard(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(6.dp)
                        )
                        .border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(6.dp)
                        )
                ) { glyph() }
                if (pinned) {
                    Text("📌", fontSize = 12.sp, modifier = Modifier.padding(start = 6.dp))
                }
                Spacer(Modifier.weight(1f))
                GlassIconButton(onClick = onMenu) {
                    Icon(Icons.Default.MoreVert, "更多", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                name, style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                type, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/** 空族引导卡：一键示例（主色淡底区分于真实对象）。 */
@Composable
private fun ExampleTile(title: String, subtitle: String, onClick: () -> Unit) {
    ContentCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            LeadingIconBadge(icon = Icons.Default.Add, size = 40.dp, iconSize = 22.dp, shape = RoundedCornerShape(12.dp))
            Spacer(Modifier.height(10.dp))
            Text(
                title, style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 空间分段入口模型（知识/足迹页的列表行）。 */
private data class SpaceLink(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit
)

@Composable
private fun SpaceLinksPage(
    scrollState: androidx.compose.foundation.ScrollState,
    sections: List<Pair<String, List<SpaceLink>>>
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .bottomBarScrollSink()
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp + LiquidTabBarClearance),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        sections.forEach { (title, links) ->
            ContentSectionHeader(title)
            ContentSection(modifier = Modifier.fillMaxWidth()) {
                links.forEachIndexed { index, link ->
                    if (index > 0) ContentSectionDivider()
                    ContentSectionRow(onClick = link.onClick) {
                        LeadingIconBadge(icon = link.icon)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(link.title, style = MaterialTheme.typography.titleMedium)
                            Text(
                                link.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 新建/生成面板对话框（AppsScreen「新建面板」与脚本页多选「生成面板」共用）：
 * selectedScripts ≥2 = 从选中脚本生成（列表展示成员）；否则空白新建。
 */
@Composable
fun CreatePanelDialog(
    selectedScripts: List<ScriptEntity>,
    viewModel: ScriptListViewModel,
    onDismiss: () -> Unit,
    onOpenPanel: (String, String) -> Unit
) {
    var panelName by remember { mutableStateOf("") }
    var panelIcon by remember { mutableStateOf("🏠") }
    val isFromSelection = selectedScripts.size >= 2
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isFromSelection) "从选中脚本生成面板" else "新建面板") },
        text = {
            Column {
                if (isFromSelection) {
                    Text("将 ${selectedScripts.size} 个脚本合并为一个面板：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    for (s in selectedScripts) {
                        Text("• ${s.name}", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                GlassTextField(
                    value = panelName,
                    onValueChange = { panelName = it },
                    placeholder = "面板名称",
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                GlassTextField(
                    value = panelIcon,
                    onValueChange = { panelIcon = it },
                    placeholder = "图标（emoji）",
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (panelName.isNotBlank()) {
                    if (isFromSelection) {
                        // 从选中脚本自动生成面板
                        viewModel.createPanelFromScripts(selectedScripts, panelName, panelIcon) { panelPath, scriptDir ->
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                onDismiss()
                                onOpenPanel(panelPath, scriptDir)
                            }
                        }
                    } else {
                        viewModel.createPanel(panelName, panelIcon) { panelPath, scriptDir ->
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                onDismiss()
                                onOpenPanel(panelPath, scriptDir)
                            }
                        }
                    }
                }
            }) { Text("生成") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
