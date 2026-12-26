package com.pyassist.ui.scripts

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import com.kyant.backdrop.backdrops.layerBackdrop
import com.pyassist.ui.theme.bottomBarScrollSink
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Checkbox
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.pyassist.ui.theme.GlassModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.db.ScriptEntity
import com.pyassist.ui.automation.AutomationSegmentHeader
import com.pyassist.ui.common.TopBarSearchCapsule
import com.pyassist.ui.common.runStatusLabel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.EmptyState
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.StatusColors
import com.pyassist.ui.panel.PanelGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 脚本列表页：浏览/新建/重命名/删除/直接运行脚本；每项 ⋮ 或长按弹出操作面板（触发器/日志等）。
 *  信息架构 P1：应用/面板宫格已迁到「应用」Tab（ui/apps/AppsScreen），本页只留脚本列表本职；
 *  多选「生成面板」仍在（共享 CreatePanelDialog 在 AppsScreen.kt）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScriptListScreen(
    onOpenEditor: (Long) -> Unit,
    onOpenTriggers: (Long) -> Unit,
    onOpenLogs: (Long) -> Unit,
    onOpenPanel: (panelPath: String, scriptDir: String) -> Unit = { _, _ -> },
    segments: List<String>? = null,   // 自动化宿主分段（总览｜脚本｜工作流）：非 null 时页内渲染同款分段控件（切换=页内换段，不跳页）
    selectedSegment: String? = null,
    onSelectSegment: ((String) -> Unit)? = null,
    viewModel: ScriptListViewModel = hiltViewModel()
) {
    val scripts by viewModel.scripts.collectAsState()
    val runningName by viewModel.runningScriptName.collectAsState()
    val voiceIntents by viewModel.voiceIntents.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var showCreatePanelDialog by rememberSaveable { mutableStateOf(false) }
    var actionTarget by remember { mutableStateOf<ScriptEntity?>(null) }

    var renameTarget by remember { mutableStateOf<ScriptEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<ScriptEntity?>(null) }
    val searchQuery by viewModel.searchQuery.collectAsState()
    val languageTab by viewModel.languageTab.collectAsState()
    val folderFilter by viewModel.folderFilter.collectAsState()
    val folders by viewModel.folders.collectAsState()
    // 搜索展开态：点顶栏搜索钮展开为标题区内联输入框（自动聚焦弹键盘），提交/关闭收回按钮态
    var searchExpanded by rememberSaveable { mutableStateOf(false) }

    // 返回优先级（统一审计 P3）：多选模式先退出（清空选择）→ 搜索展开先收回清词 → 搜索框有词先清词 → 否则交系统
    // （本页是一级 Tab，交给系统 = 退到桌面，正确）。
    // 注：enabled 用 Compose 态（searchQuery 已 collect），handler 内再实时判定顺序。
        // 多选模式
    var multiSelectMode by rememberSaveable { mutableStateOf(false) }
    val selectedScripts = remember { mutableStateListOf<ScriptEntity>() }
    // 批量删除 / 批量移动 / 多选更多菜单
    var batchDeleteOpen by remember { mutableStateOf(false) }
    var batchMoveOpen by remember { mutableStateOf(false) }
    // 进多选即收回搜索展开态（顶栏让位多选工具条）
    androidx.compose.runtime.LaunchedEffect(multiSelectMode) { if (multiSelectMode) searchExpanded = false }
    // 列表变化（外部删除/筛选切换）后剔除已不在当前列表里的选中项，避免对看不见的脚本做批量操作
    androidx.compose.runtime.LaunchedEffect(scripts) {
        selectedScripts.removeAll { s -> scripts.none { it.id == s.id } }
    }
    /** 切换某脚本的选中态（长按进入多选时也走它：首项自动勾上）。 */
    fun toggleSelected(script: ScriptEntity) {
        if (selectedScripts.any { it.id == script.id }) selectedScripts.removeAll { it.id == script.id }
        else selectedScripts.add(script)
    }
    fun exitMultiSelect() {
        multiSelectMode = false
        selectedScripts.clear()
    }
    androidx.activity.compose.BackHandler(enabled = multiSelectMode || searchExpanded || searchQuery.isNotEmpty()) {
        if (multiSelectMode) {
            multiSelectMode = false
            selectedScripts.clear()
        } else if (searchExpanded) {
            viewModel.searchQuery.value = ""
            searchExpanded = false
        } else {
            viewModel.searchQuery.value = ""
        }
    }
    // 文件夹分组：折叠状态（未分类永远展开）、长按中的文件夹名、正在移动的脚本
    /** 展开的文件夹集合（默认空 = 命名文件夹全折叠，缩短首屏滚动距离；未分类始终展开）。 */
    var expandedFolders by rememberSaveable { mutableStateOf(setOf<String>()) }
    var folderTarget by remember { mutableStateOf<String?>(null) }
    var moveFolderTarget by remember { mutableStateOf<ScriptEntity?>(null) }
    var folderRenameFrom by remember { mutableStateOf<String?>(null) }
    var exposureTarget by remember { mutableStateOf<ScriptEntity?>(null) }
    var voiceTarget by remember { mutableStateOf<ScriptEntity?>(null) }

    // 恢复备份：系统文件选择器选 zip；application/zip 有些文件管理器不认，ActivityNotFound 时回退 */*
    val restoreLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            viewModel.importBackup(it) { msg ->
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    val scriptListState = androidx.compose.foundation.lazy.rememberLazyListState()
    // 页内录制层（库的标准用法）：只录主列表区域（全高含顶栏后方延伸区），顶栏按钮/FAB 在层外采它
    // 获得真液态折射——层内无采样方，不构成自引用。⚠️ 不得 provide 回 LocalLiquidGlassBackdrop
    // （嵌套层重注入曾搞坏其他组件采样，2026-09 事故）；FAB 与顶栏按钮同采此层（合并替代原极光层采样）。
    val pageBackdrop = com.kyant.backdrop.backdrops.rememberLayerBackdrop()
    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            // 顶部一行化（用户实测要求 ×2）：标题留空，actions 只剩 Py/JS 切换 · 搜索 · ⋮；
            // 分类筛选与排序收进 ⋮ 溢出菜单分组区块；搜索展开态 = 标题区内联玻璃输入胶囊（scroll edge 照常）
            androidx.compose.animation.AnimatedContent(
                targetState = if (multiSelectMode) 2 else if (searchExpanded) 1 else 0,
                label = "scriptTopSearch"
            ) { topState ->
                if (topState == 2) {
                    // 多选顶栏：左关闭、标题=已选数，右侧 全选 / 删除 / 更多（移动、生成面板）
                    com.pyassist.ui.theme.LiquidTopBar(
                        title = "已选 ${selectedScripts.size} 个",
                        scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(scriptListState),
                        backdrop = pageBackdrop,
                        leading = {
                            com.pyassist.ui.theme.GlassIconButton(onClick = { exitMultiSelect() }) {
                                Icon(
                                    Icons.Default.Close, contentDescription = "退出多选",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        actions = {
                            val allSelected = scripts.isNotEmpty() && selectedScripts.size >= scripts.size
                            com.pyassist.ui.theme.GlassIconButton(
                                onClick = {
                                    if (allSelected) selectedScripts.clear()
                                    else { selectedScripts.clear(); selectedScripts.addAll(scripts) }
                                }
                            ) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = if (allSelected) "取消全选" else "全选",
                                    modifier = Modifier.size(20.dp),
                                    tint = if (allSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            com.pyassist.ui.theme.GlassIconButton(
                                onClick = {
                                    viewModel.loadBatchDeleteRefs(selectedScripts.toList())
                                    batchDeleteOpen = true
                                },
                                enabled = selectedScripts.isNotEmpty()
                            ) {
                                Icon(
                                    Icons.Default.Delete, contentDescription = "删除所选",
                                    modifier = Modifier.size(20.dp),
                                    tint = if (selectedScripts.isNotEmpty()) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            var multiMenuOpen by remember { mutableStateOf(false) }
                            Box {
                                com.pyassist.ui.theme.GlassIconButton(onClick = { multiMenuOpen = true }) {
                                    Icon(
                                        Icons.Default.MoreVert, contentDescription = "更多",
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                GlassDropdownMenu(expanded = multiMenuOpen, onDismissRequest = { multiMenuOpen = false }) {
                                    DropdownMenuItem(
                                        text = { Text("移动到文件夹") },
                                        enabled = selectedScripts.isNotEmpty(),
                                        onClick = { multiMenuOpen = false; batchMoveOpen = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("生成面板（至少选 2 个）") },
                                        enabled = selectedScripts.size >= 2,
                                        onClick = { multiMenuOpen = false; showCreatePanelDialog = true }
                                    )
                                }
                            }
                        }
                    )
                } else if (topState == 0) {
            // 统一液态顶栏（LiquidTopBar）：标题恒「自动化」（与总览/工作流段同身份），运行态进副标题；
            // 段切换由内容首行分段控件承担（替代原 ⇄/总览 回退钮，避免"跳页"观感）
            com.pyassist.ui.theme.LiquidTopBar(
                title = "自动化",
                subtitle = runningName?.let { "● 正在运行：$it" },
                scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(scriptListState),
                backdrop = pageBackdrop,
                actions = {
                    // Py/JS 切换（圆形玻璃钮 toggle，文字 crossfade 微动画；替代原整行 LiquidSegmented）
                    com.pyassist.ui.theme.GlassIconButton(
                        onClick = {
                            viewModel.languageTab.value =
                                if (languageTab == com.pyassist.data.ScriptRepository.LANG_JS)
                                    com.pyassist.data.ScriptRepository.LANG_PYTHON
                                else com.pyassist.data.ScriptRepository.LANG_JS
                        }
                    ) {
                        androidx.compose.animation.AnimatedContent(targetState = languageTab, label = "langToggle") { lang ->
                            Text(
                                if (lang == com.pyassist.data.ScriptRepository.LANG_JS) "JS" else "Py",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    // 搜索（点击展开为标题区输入胶囊；有生效关键词时 primary 标记）
                    com.pyassist.ui.theme.GlassIconButton(onClick = { searchExpanded = true }) {
                        Icon(
                            Icons.Default.Search, contentDescription = "搜索",
                            modifier = Modifier.size(20.dp),
                            tint = if (searchQuery.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    // ⋮ 溢出菜单：排序组 → 分类组 → 原有项；分类筛选生效时钮上 primary 小圆点
                    var topMenuOpen by rememberSaveable { mutableStateOf(false) }
                    val currentSort by viewModel.sortMode.collectAsState()
                    Box {  // 锚点盒：菜单贴按钮弹出
                    com.pyassist.ui.theme.GlassIconButton(onClick = { topMenuOpen = true }) {
                        Box {
                            Icon(
                                Icons.Default.MoreVert, contentDescription = "更多",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (folderFilter != null) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(6.dp)
                                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                                )
                            }
                        }
                    }
                    GlassDropdownMenu(expanded = topMenuOpen, onDismissRequest = { topMenuOpen = false }) {
                        // ── 排序组 ──
                        Text(
                            "排序",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                        ScriptSortMode.entries.forEach { mode ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        (if (mode == currentSort) "✓ " else "") + mode.label,
                                        color = if (mode == currentSort) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = { viewModel.setSortMode(mode); topMenuOpen = false }
                            )
                        }
                        androidx.compose.material3.HorizontalDivider()
                        // ── 分类组（分类 = 文件夹，原只做分组展示；这里做成筛选菜单，不新造数据结构） ──
                        Text(
                            "分类",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                        (listOf<Pair<String?, String>>(null to "全部", "" to "未分类") +
                            folders.map { it to it }).forEach { (value, label) ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        (if (value == folderFilter) "✓ " else "") + label,
                                        color = if (value == folderFilter) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = { viewModel.folderFilter.value = value; topMenuOpen = false }
                            )
                        }
                        androidx.compose.material3.HorizontalDivider()
                        // ── 原有项 ──
                        DropdownMenuItem(
                            text = { Text("多选管理") },
                            onClick = { topMenuOpen = false; multiSelectMode = true }
                        )
                        DropdownMenuItem(
                            text = { Text("导入示例") },
                            onClick = {
                                topMenuOpen = false
                                viewModel.importExamples { msg ->
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("备份脚本") },
                            onClick = {
                                topMenuOpen = false
                                viewModel.exportBackup { msg ->
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("恢复备份") },
                            onClick = {
                                topMenuOpen = false
                                try {
                                    restoreLauncher.launch("application/zip")
                                } catch (e: android.content.ActivityNotFoundException) {
                                    restoreLauncher.launch("*/*")
                                }
                            }
                        )
                        // 以上两项仅脚本；全量备份（触发器/面板/设置等）引导到设置页新入口
                        Text(
                            "触发器/面板/设置等全量备份：\n设置 → 数据与存储 → 备份与恢复",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                    }
                }
            )
                } else {
                    TopBarSearchCapsule(
                        query = searchQuery,
                        onQueryChange = { viewModel.searchQuery.value = it },
                        onCollapse = { viewModel.searchQuery.value = ""; searchExpanded = false },
                        onSubmit = { searchExpanded = false },
                        scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(scriptListState),
                        placeholder = "搜索脚本名或描述…",
                        backdrop = pageBackdrop
                    )
                }
            }
        }
    ) { padding ->
        // 多选工具已并入顶栏（上方 topBar 的 topState==2 分支），这里不再叠一层工具条

        Column(modifier = Modifier.fillMaxSize()) {
        // 顶部已一行化：搜索/语言切换/分类筛选全部收进顶栏 actions（搜索为展开态输入胶囊）。
        // iOS 式布局：容器不再 padding(innerPadding)（顶栏高度改为列表 contentPadding top，
        // 列表全高延伸到顶栏背后，滚动时透过栏体渐变透出/被延伸带柔和吞没）

        if (scripts.isEmpty() && !multiSelectMode) {
            Column(modifier = Modifier.fillMaxSize()) {
                AutomationSegmentHeader(
                    segments = segments,
                    selectedSegment = selectedSegment,
                    onSelectSegment = onSelectSegment,
                    topPadding = padding.calculateTopPadding() + 8.dp,
                    horizontalPadding = 16.dp
                )
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    EmptyState(
                        icon = Icons.Default.PlayArrow,
                        title = when {
                            searchQuery.isNotBlank() -> "没有匹配的脚本"
                            languageTab == com.pyassist.data.ScriptRepository.LANG_JS -> "还没有 JS 脚本"
                            else -> "还没有脚本"
                        },
                        hint = when {
                            searchQuery.isNotBlank() -> "换个关键词试试，或清空搜索"
                            languageTab == com.pyassist.data.ScriptRepository.LANG_JS ->
                                "点右下角 + 新建（无头引擎执行，触发器/小组件通用）"
                            else -> "点右下角 + 新建第一个脚本"
                        }
                    )
                }
            }
        } else {
            // 按文件夹分组（每组一张玻璃组卡：卡内头部行 + 发丝分割线 + 脚本行）
            val grouped = scripts.groupBy { it.folder }
            val folderOrder = grouped.keys.filter { it.isNotBlank() }.sorted() +
                listOfNotNull(if (grouped.containsKey("")) "" else null)

            // 脚本列表（页内录制层对象：只录列表区域，顶栏按钮/FAB 在层外采它折射）
            LazyColumn(
                state = scriptListState,
                modifier = Modifier
                    .fillMaxSize()
                    .bottomBarScrollSink()
                    .layerBackdrop(pageBackdrop),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp, end = 16.dp,
                        // 顶栏高度转为内容顶部内边距（列表全高延伸到栏后），8dp 为原列表顶距
                        top = padding.calculateTopPadding() + 8.dp,
                        // 全屏浮层底栏：底部留避让，末行能滚到胶囊上方，滚动中从玻璃下透出
                        bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
                    )
            ) {
                        if (segments != null && onSelectSegment != null) {
                            item(key = "automation_seg") {
                                AutomationSegmentHeader(
                                    segments = segments,
                                    selectedSegment = selectedSegment,
                                    onSelectSegment = onSelectSegment,
                                    topPadding = 0.dp
                                )
                            }
                        }
                        items(folderOrder, key = { "group_$it" }) { folder ->
                            val folderScripts = grouped[folder].orEmpty()
                            FolderGroupCard(
                                name = folder,
                                count = folderScripts.size,
                                collapsed = folder.isNotBlank() && folderFilter == null && folder !in expandedFolders,
                                onToggle = {
                                    expandedFolders =
                                        if (folder in expandedFolders) expandedFolders - folder
                                        else expandedFolders + folder
                                },
                                onLongClick = { if (folder.isNotBlank()) folderTarget = folder }
                            ) {
                                folderScripts.forEachIndexed { i, script ->
                                    if (i > 0) {
                                        // 发丝分割线（缩进对齐标题：monogram 40 + 间距 12）
                                        ContentSectionDivider(startIndent = 52.dp)
                                    }
                                    val isSelected = selectedScripts.any { it.id == script.id }
                                    ScriptItem(
                                        script = script,
                                        voiceEnabled = voiceIntents.containsKey(script.id),
                                        onClick = {
                                            if (multiSelectMode) toggleSelected(script)
                                            else onOpenEditor(script.id)
                                        },
                                        onMoreClick = { actionTarget = script },
                                        // 长按：非多选 → 进入多选并勾上这一项；多选中 → 切换选中（单项操作走 ⋮）
                                        onLongClick = {
                                            if (!multiSelectMode) multiSelectMode = true
                                            toggleSelected(script)
                                        },
                                        showCheckbox = multiSelectMode,
                                        isChecked = isSelected,
                                        containerless = true
                                    )
                                }
                            }
                        }
                    }
        }  // else（有脚本分组列表）end
        }  // Column（iOS 式全高列表：顶栏高度在 LazyColumn contentPadding top 里）end
    }
        // FAB 浮层（液态玻璃材质）：采页内列表录制层（与顶栏按钮同层；FAB 在层外 overlay，不自引用）
        run {
            com.pyassist.ui.theme.LiquidGlassFab(
                text = "新建脚本",
                onClick = { showCreateDialog = true },
                icon = Icons.Default.Add,
                backdrop = pageBackdrop,
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = com.pyassist.ui.theme.LiquidTabBarClearance)
            )
        }
    }  // 外层 Box end

    // 运行输出抽屉：列表点「运行」后实时展示输出（免跳日志页）；运行中可停止
    val runLogId by viewModel.activeRunLogId.collectAsState()
    runLogId?.let { logId ->
        GlassModalBottomSheet(onDismissRequest = { viewModel.activeRunLogId.value = null }) {
            val log by androidx.compose.runtime.produceState<com.pyassist.data.db.RunLogEntity?>(null, logId) {
                viewModel.observeLog(logId).collect { value = it }
            }
            val scrollState = androidx.compose.foundation.rememberScrollState()
            // 贴底跟随：仅当用户已处于底部时，输出增长才自动滚底；上翻回看不打断，滚回底部恢复跟随
            val stickToBottom = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
            val stickThreshold = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
            androidx.compose.runtime.LaunchedEffect(scrollState) {
                // 只监听 value：追加只会撑大 maxValue、不动 value，避免追加瞬间被误判为"不在底部"
                androidx.compose.runtime.snapshotFlow { scrollState.value }.collect {
                    stickToBottom.value = scrollState.maxValue - scrollState.value <= stickThreshold
                }
            }
            androidx.compose.runtime.LaunchedEffect(log?.output?.length) {
                if (stickToBottom.value) scrollState.scrollTo(scrollState.maxValue)
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        scripts.firstOrNull { it.id == log?.scriptId }?.name ?: "运行输出",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    log?.let { l ->
                        Text(
                            when (l.status) {
                                "RUNNING" -> "运行中…"
                                "SUCCESS" -> "已完成"
                                else -> runStatusLabel(l.status)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = when (l.status) {
                                "RUNNING" -> MaterialTheme.colorScheme.primary
                                "SUCCESS" -> StatusColors.success
                                else -> MaterialTheme.colorScheme.error
                            }
                        )
                        if (l.status == "RUNNING") {
                            TextButton(onClick = { viewModel.stopRun(l.id) }) {
                                Text("停止", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                androidx.compose.foundation.text.selection.SelectionContainer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .padding(vertical = 8.dp)
                        .verticalScroll(scrollState)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(10.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        log?.output?.ifEmpty { "（等待输出…）" } ?: "加载中…",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                    )
                }
                // 抽屉=实时输出；历史日志入口收敛到日志页（log/{scriptId}）
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = {
                        val sid = log?.scriptId ?: return@TextButton
                        viewModel.activeRunLogId.value = null
                        onOpenLogs(sid)
                    }) { Text("查看历史日志 ›") }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showCreateDialog) {
        NameInputDialog(
            title = if (viewModel.languageTab.value == com.pyassist.data.ScriptRepository.LANG_JS)
                "新建 JS 脚本" else "新建脚本",
            initial = "",
            onDismiss = { showCreateDialog = false },
            onConfirm = { viewModel.create(it, viewModel.languageTab.value); showCreateDialog = false }
        )
    }

    renameTarget?.let { script ->
        NameInputDialog(
            title = "重命名脚本",
            initial = script.name,
            onDismiss = { renameTarget = null },
            onConfirm = { viewModel.rename(script.id, it); renameTarget = null }
        )
    }

    deleteTarget?.let { script ->
        // UR 层 P2：弹窗打开时查反向引用（触发器/队列任务/插件登记），有引用先列明再删
        LaunchedEffect(script.id) { viewModel.loadDeleteRefs(script.id) }
        val deleteRefs by viewModel.deleteRefs.collectAsState()
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除脚本") },
            text = {
                Column {
                    Text("确定删除「${script.name}」吗？脚本正文文件将一并删除，此操作不可撤销。")
                    if (deleteRefs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("以下内容正在引用它：", style = MaterialTheme.typography.labelLarge)
                        deleteRefs.take(5).forEach {
                            Text("· $it", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(script.id); deleteTarget = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            }
        )
    }

    // 批量删除确认：列出前 5 个名字 + 汇总引用（触发器/队列任务/插件登记），确认后逐个走单删同一路径
    if (batchDeleteOpen) {
        val targets = selectedScripts.toList()
        val refs by viewModel.batchDeleteRefs.collectAsState()
        GlassDialog(
            onDismissRequest = { batchDeleteOpen = false },
            title = { Text("删除 ${targets.size} 个脚本") },
            text = {
                Column(modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    Text("脚本正文文件将一并删除，此操作不可撤销。", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    targets.take(5).forEach { Text("· ${it.name}", style = MaterialTheme.typography.bodySmall) }
                    if (targets.size > 5) {
                        Text("… 等共 ${targets.size} 个", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (refs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("以下内容正在引用它们（共 ${refs.size} 项）：", style = MaterialTheme.typography.labelLarge)
                        refs.take(8).forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
                        if (refs.size > 8) {
                            Text("… 另有 ${refs.size - 8} 项", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = targets.isNotEmpty(),
                    onClick = {
                        batchDeleteOpen = false
                        viewModel.deleteMany(targets.map { it.id }) { ok, failed ->
                            val msg = if (failed == 0) "已删除 $ok 个脚本" else "已删除 $ok 个，$failed 个删除失败"
                            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                        }
                        exitMultiSelect()
                    }
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { batchDeleteOpen = false }) { Text("取消") } }
        )
    }

    // 批量移动到文件夹：未分类 + 现有文件夹 + 新建
    if (batchMoveOpen) {
        val targets = selectedScripts.toList()
        val existingFolders = folders
        var newFolderName by remember { mutableStateOf("") }
        fun moveTo(folder: String) {
            viewModel.setFolderMany(targets.map { it.id }, folder)
            batchMoveOpen = false
            android.widget.Toast.makeText(
                context,
                "已移动 ${targets.size} 个脚本到「${folder.ifBlank { "未分类" }}」",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            exitMultiSelect()
        }
        GlassDialog(
            onDismissRequest = { batchMoveOpen = false },
            title = { Text("移动 ${targets.size} 个脚本到文件夹") },
            text = {
                Column {
                    FolderOption("未分类", false) { moveTo("") }
                    existingFolders.forEach { f -> FolderOption(f, false) { moveTo(f) } }
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = { newFolderName = it },
                        singleLine = true,
                        label = { Text("新建文件夹") },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newFolderName.isNotBlank(),
                    onClick = { moveTo(newFolderName.trim()) }
                ) { Text("移入新文件夹") }
            },
            dismissButton = { TextButton(onClick = { batchMoveOpen = false }) { Text("取消") } }
        )
    }

    // 多选「生成面板」（共享对话框在 ui/apps/AppsScreen.kt；AppsScreen 的空白新建也用它）
    if (showCreatePanelDialog) {
        com.pyassist.ui.apps.CreatePanelDialog(
            selectedScripts = selectedScripts.toList(),
            viewModel = viewModel,
            onDismiss = { showCreatePanelDialog = false },
            onOpenPanel = { p, d ->
                showCreatePanelDialog = false
                multiSelectMode = false
                selectedScripts.clear()
                onOpenPanel(p, d)
            }
        )
    }

    // 脚本操作面板（点 ⋮ 或长按弹出）：承载该脚本的全部操作
    actionTarget?.let { script ->
        GlassModalBottomSheet(onDismissRequest = { actionTarget = null }) {
            Text(
                script.name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
            )
            SheetAction("运行") {
                actionTarget = null
                viewModel.runWithOutput(script.id)  // 触发后自动弹输出抽屉（免跳日志页）
            }
            SheetAction("编辑") { actionTarget = null; onOpenEditor(script.id) }
            SheetAction("触发器") { actionTarget = null; onOpenTriggers(script.id) }
            SheetAction("运行日志") { actionTarget = null; onOpenLogs(script.id) }
            SheetAction("对外暴露（API 调用）") { actionTarget = null; exposureTarget = script }
            SheetAction("小爱语音调用") { actionTarget = null; voiceTarget = script }
            SheetAction(if (script.starred) "取消收藏（小组件）" else "收藏到小组件") {
                actionTarget = null
                viewModel.setStarred(script.id, !script.starred)
                val hint = if (script.starred) "已取消收藏：${script.name}" else "已收藏：${script.name}，去桌面添加「PyAssist 收藏」小组件查看"
                android.widget.Toast.makeText(context, hint, android.widget.Toast.LENGTH_SHORT).show()
            }
            SheetAction("移动到文件夹") { actionTarget = null; moveFolderTarget = script }
            SheetAction("重命名") { actionTarget = null; renameTarget = script }
            SheetAction("删除", isDanger = true) { actionTarget = null; deleteTarget = script }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // 对外暴露弹窗：开关 + 别名 + uuid 展示（Step 34 能力暴露）
    exposureTarget?.let { script ->
        ExposureDialog(
            script = script,
            onDismiss = { exposureTarget = null },
            onConfirm = { exposeName ->
                viewModel.setExposure(script.id, exposeName) { msg ->
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
                exposureTarget = null
            }
        )
    }

    // 小爱语音调用弹窗：开关 + 口令词（Step 36 动态 Intent 注册）
    voiceTarget?.let { script ->
        VoiceIntentDialog(
            script = script,
            currentPhrase = voiceIntents[script.id],
            onDismiss = { voiceTarget = null },
            onConfirm = { phrase ->
                viewModel.setVoiceIntent(script.id, phrase) { msg ->
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
                voiceTarget = null
            }
        )
    }

    // 文件夹长按菜单：重命名 / 解散（脚本回到未分类）
    folderTarget?.let { folder ->
        GlassDialog(
            onDismissRequest = { folderTarget = null },
            title = { Text("文件夹「$folder」") },
            text = { Text("重命名会同步给夹内所有脚本；解散后脚本回到未分类") },
            confirmButton = {
                TextButton(onClick = { folderRenameFrom = folder; folderTarget = null }) { Text("重命名") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { viewModel.renameFolder(folder, ""); folderTarget = null }) {
                        Text("解散", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { folderTarget = null }) { Text("取消") }
                }
            }
        )
    }

    // 文件夹重命名输入
    folderRenameFrom?.let { old ->
        NameInputDialog(
            title = "重命名文件夹",
            initial = old,
            onDismiss = { folderRenameFrom = null },
            onConfirm = { viewModel.renameFolder(old, it); folderRenameFrom = null }
        )
    }

    // 移动到文件夹：未分类 + 现有文件夹 + 新建
    moveFolderTarget?.let { script ->
        val existingFolders = scripts.map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()
        var newFolderName by remember { mutableStateOf("") }
        GlassDialog(
            onDismissRequest = { moveFolderTarget = null },
            title = { Text("移动「${script.name}」到文件夹") },
            text = {
                Column {
                    FolderOption("未分类", script.folder.isBlank()) {
                        viewModel.setFolder(script.id, ""); moveFolderTarget = null
                    }
                    existingFolders.forEach { f ->
                        FolderOption(f, script.folder == f) {
                            viewModel.setFolder(script.id, f); moveFolderTarget = null
                        }
                    }
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = { newFolderName = it },
                        singleLine = true,
                        label = { Text("新建文件夹") },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newFolderName.isNotBlank(),
                    onClick = { viewModel.setFolder(script.id, newFolderName); moveFolderTarget = null }
                ) { Text("移入新文件夹") }
            },
            dismissButton = { TextButton(onClick = { moveFolderTarget = null }) { Text("取消") } }
        )
    }
}

/** 小胶囊徽章（标记/元信息统一视觉件）：弱化底色 + 小字，多个并排不吵。 */
@Composable
private fun MiniChip(text: String, container: androidx.compose.ui.graphics.Color, onContainer: androidx.compose.ui.graphics.Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = onContainer,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .background(container, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp)
    )
}

/** 列表项：渐变首字头像 + 名称/描述 + 图标化元信息行；点击进编辑器，⋮ 或长按弹操作面板。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScriptItem(
    script: ScriptEntity, voiceEnabled: Boolean, onClick: () -> Unit, onMoreClick: () -> Unit,
    onLongClick: () -> Unit = onMoreClick,
    showCheckbox: Boolean = false, isChecked: Boolean = false,
    containerless: Boolean = false
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    if (containerless) {
        // 分组内行：无壳，与页面边距同基线（发丝分割线由分组提供）
        Row(
            modifier = rowModifier.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ScriptItemContent(script, voiceEnabled, onMoreClick, showCheckbox, isChecked)
        }
        return
    }
    ContentCard(
        modifier = rowModifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ScriptItemContent(script, voiceEnabled, onMoreClick, showCheckbox, isChecked)
        }
    }
}

/** 脚本行内容（卡片壳/组卡行共用）：复选框 + 渐变首字头像 + 名称/描述/元信息 + ⋮。 */
@Composable
private fun androidx.compose.foundation.layout.RowScope.ScriptItemContent(
    script: ScriptEntity, voiceEnabled: Boolean, onMoreClick: () -> Unit,
    showCheckbox: Boolean, isChecked: Boolean
) {
            // 多选复选框
            if (showCheckbox) {
                Checkbox(checked = isChecked, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
            }
            // 首字 monogram：平面发丝方格（编辑式视觉锚点，替代渐变圆角块）
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(6.dp)
                    )
                    .border(
                        0.5.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(6.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    script.name.firstOrNull()?.toString() ?: "?",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                // 标题行：名称 + 标记徽章组（API/收藏/小爱，右对齐小胶囊）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        script.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (script.exposeName.isNotBlank()) {
                        Spacer(Modifier.width(4.dp))
                        MiniChip("API", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                    }
                    if (script.starred) {
                        Spacer(Modifier.width(4.dp))
                        MiniChip("收藏", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                    }
                    if (voiceEnabled) {
                        Spacer(Modifier.width(4.dp))
                        MiniChip("小爱", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
                if (script.description.isNotBlank()) {
                    Text(
                        script.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                // 元信息行：矢量图标化（clock 时间 / play 运行次数），禁 emoji
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    com.pyassist.ui.panel.PanelGlyph(
                        "clock", size = 11.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                    )
                    Text(
                        " ${formatTime(script.updatedAt)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                    )
                    if (script.runCount > 0) {
                        com.pyassist.ui.panel.PanelGlyph(
                            "play", size = 11.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(start = 8.dp)
                        )
                        Text(
                            " ${script.runCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                        )
                    }
                }
            }
            // 多选中隐藏 ⋮（避免误开单项面板，整行点击即切换选中）
            if (!showCheckbox) {
                IconButton(onClick = onMoreClick, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = "更多操作",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

/** 操作面板里的一行操作项。 */
@Composable
private fun SheetAction(label: String, isDanger: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = if (isDanger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp)
    )
}

/**
 * 对外暴露设置弹窗（Step 34）：开关 + 别名输入 + uuid 展示。
 * 开启后局域网设备可用 POST /call/<别名> 调用本脚本；别名留空且关开关 = 关闭暴露。
 */
@Composable
private fun ExposureDialog(script: ScriptEntity, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var enabled by rememberSaveable { mutableStateOf(script.exposeName.isNotBlank()) }
    var alias by rememberSaveable { mutableStateOf(script.exposeName) }
    val aliasValid = alias.isBlank() || alias.matches(Regex("^[A-Za-z0-9_.-]+$"))
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("对外暴露「${script.name}」") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许局域网设备调用", modifier = Modifier.weight(1f))
                    androidx.compose.material3.Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (enabled) {
                    OutlinedTextField(
                        value = alias,
                        onValueChange = { alias = it.trim() },
                        singleLine = true,
                        label = { Text("调用别名（如 wechat_notify）") },
                        isError = !aliasValid,
                        supportingText = {
                            Text(if (aliasValid) "字母/数字/下划线/点/横线" else "含非法字符")
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Text(
                        "调用方式：POST /call/${alias.ifBlank { "<别名>" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                SelectionContainer {
                    Text(
                        "UUID：${script.uuid.ifBlank { "（升级后自动生成）" }}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !enabled || (alias.isNotBlank() && aliasValid),
                onClick = { onConfirm(if (enabled) alias else "") }
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/**
 * 小爱语音调用设置弹窗（Step 36）：开关 + 口令词输入（中文友好，默认脚本名）。
 * 开启即动态注册带口令 label 的 Shortcut，超级小爱按「打开 PyAssist 的<口令>」匹配触发；
 * 同时脚本可被 pyassist://run/<id> 深链调起。与 Step 34「对外暴露」相互独立。
 */
@Composable
private fun VoiceIntentDialog(
    script: ScriptEntity,
    currentPhrase: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var enabled by rememberSaveable { mutableStateOf(currentPhrase != null) }
    var phrase by rememberSaveable { mutableStateOf(currentPhrase ?: script.name) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("小爱语音调用「${script.name}」") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许超级小爱触发", modifier = Modifier.weight(1f))
                    androidx.compose.material3.Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (enabled) {
                    OutlinedTextField(
                        value = phrase,
                        onValueChange = { phrase = it },
                        singleLine = true,
                        label = { Text("口令词（默认脚本名）") },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Text(
                        "对小爱说：「打开 PyAssist 的 $phrase」\n深链：pyassist://run/${script.id}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !enabled || phrase.isNotBlank(),
                onClick = { onConfirm(if (enabled) phrase else "") }
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** 文件夹头数据：name 空串 = 未分类。 */
private data class FolderHeader(val name: String, val count: Int)

/** 文件夹组卡：一组脚本收进一张实底组卡——卡内头部（折叠箭头+名称+计数 chip）+ 发丝分割线 + 脚本行。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderGroupCard(
    name: String,
    count: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
    onLongClick: () -> Unit,
    rows: @Composable () -> Unit
) {
    ContentSection {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onToggle, onLongClick = onLongClick)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (collapsed) Icons.Default.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,
                contentDescription = if (collapsed) "展开" else "折叠",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                if (name.isBlank()) "未分类" else name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).padding(start = 6.dp)
            )
            Text(
                "$count",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
        if (!collapsed) rows()
    }
}

/** 移动到文件夹弹窗里的一行选项（当前所在文件夹高亮）。 */
@Composable
private fun FolderOption(name: String, current: Boolean, onClick: () -> Unit) {
    Text(
        name + (if (current) "（当前）" else ""),
        style = MaterialTheme.typography.bodyLarge,
        color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp)
    )
}

/** 通用名字输入弹窗（新建/重命名复用；AppsScreen 新建应用/重命名也用）。 */
@Composable
fun NameInputDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            GlassTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = "脚本名",
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
