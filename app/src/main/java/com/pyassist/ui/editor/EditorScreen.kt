package com.pyassist.ui.editor

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.shape.RoundedCornerShape
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.R
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidGlassFab
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.LocalLiquidGlassBackdrop
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import org.eclipse.tm4e.core.registry.IThemeSource
import java.util.concurrent.atomic.AtomicBoolean

private const val TEXTMATE_THEME = "darcula"
private const val TEXTMATE_THEME_PATH = "textmate/$TEXTMATE_THEME.json"

/** TextMate 注册表每进程只需初始化一次。 */
private val textMateReady = AtomicBoolean(false)

/**
 * 初始化 TextMate 环境（参照 sora-editor 官方 sample MainActivity 的标准流程，缺一不可）：
 * 1. 注册 assets 文件解析器；2. 实例化 GrammarRegistry；3. 加载并选用主题；4. 加载语法。
 *
 * ⚠️ 顺序是硬约束：GrammarRegistry.getInstance() 在首次调用时才向 ThemeRegistry
 * 注册主题监听（initThemeListener），主题靠该监听同步进其内部 tm4e Registry。
 * 若先 setTheme 再实例化 GrammarRegistry，主题分发无人接收，语法将在"无主题"的
 * Registry 中加载，结果是 token 无颜色——编辑器只剩配色方案的前景色/背景色（文本全灰）。
 * 官方 sample 没踩中是因为它在编辑器建好后又 setTheme 了一次（switchThemeIfRequired）。
 */
private fun ensureTextMate(context: Context) {
    if (!textMateReady.compareAndSet(false, true)) return
    // 1. assets 文件提供器，TextMate 按路径读取 assets 下的语法/主题文件
    FileProviderRegistry.getInstance().addFileProvider(
        AssetsFileResolver(context.applicationContext.assets)
    )
    // 2. 先实例化 GrammarRegistry，确保主题监听器在 setTheme 前注册
    val grammarRegistry = GrammarRegistry.getInstance()
    // 3. 加载 darcula 深色主题并设为当前主题（此时 GrammarRegistry 同步收到主题）
    ThemeRegistry.getInstance().apply {
        loadTheme(
            ThemeModel(
                IThemeSource.fromInputStream(
                    FileProviderRegistry.getInstance().tryGetInputStream(TEXTMATE_THEME_PATH),
                    TEXTMATE_THEME_PATH,
                    null
                ),
                TEXTMATE_THEME
            ).apply { isDark = true }
        )
        setTheme(TEXTMATE_THEME)
    }
    // 4. 加载 languages.json 中登记的语法（仅 python）
    grammarRegistry.loadGrammars("textmate/languages.json")
}

/**
 * 在光标处插入 [text]（commitText 等价 IME 提交：替换选区、移动光标、进撤销栈）；
 * [back] > 0 时插入后光标回退 N 个字符（成对符号把光标留在中间）。
 */
private fun insertAtCursor(e: CodeEditor, text: String, back: Int = 0) {
    e.commitText(text)
    if (back > 0) {
        val c = e.cursor
        e.setSelection(c.rightLine, (c.rightColumn - back).coerceAtLeast(0))
    }
}

/** 反缩进键的插入文本占位（控制字符，永不会出现在真实代码里）：走 onInsert 通道的特殊键分支。 */
private const val DEDENT = ""

/** 反缩进：删除光标所在行行首最多 4 个空格（对齐符号条 Tab=4 空格宽度，Python 结构性缩进的手机编辑补位）。 */
private fun dedentLine(e: CodeEditor) {
    val line = e.cursor.rightLine
    val content = e.text.getLineString(line)
    val spaces = content.take(4).takeWhile { it == ' ' }.length
    if (spaces > 0) e.text.delete(line, 0, line, spaces)
}

/** 符号条配置：显示文本 → (插入文本, 插入后光标回退字符数)；[DEDENT] 为反缩进特殊键占位。 */
private val SYMBOLS = listOf(
    Triple("Tab", "    ", 0),
    Triple("⇤", DEDENT, 0),
    Triple("\"", "\"", 0),
    Triple("'", "'", 0),
    Triple("( )", "()", 1),
    Triple("[ ]", "[]", 1),
    Triple("{ }", "{}", 1),
    Triple("=", "=", 0),
    Triple(":", ":", 0),
    Triple("_", "_", 0),
    Triple("#", "#", 0)
)

/** 符号快捷条：单行横向滚动，紧凑按钮（小尺寸+少内边距，最大化编辑区可见高度）。 */
@Composable
private fun SymbolBar(onInsert: (String, Int) -> Unit) {
    HorizontalDivider()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SYMBOLS.forEach { (label, insert, back) ->
            // 紧凑符号按钮：比 TextButton 更小的高度与间距（编辑区寸土寸金）；
            // 触控目标 48dp（Material 最低命中线，评估报告 P0），视觉仍由内容自撑
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onInsert(insert, back) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 10.dp)
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 查找条：输入框 + 上一个/下一个 + 关闭；搜索能力由 sora-editor 自带 EditorSearcher 提供。 */
@Composable
private fun FindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester),
            singleLine = true,
            placeholder = { Text("查找") }
        )
        GlassIconButton(onClick = onPrev) {
            Icon(Icons.Default.KeyboardArrowUp, contentDescription = "上一个",
                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassIconButton(onClick = onNext) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = "下一个",
                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassIconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = "关闭搜索",
                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    // 展开即聚焦弹出键盘，少点一次
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
}

/** 编辑器页：sora-editor 编辑 Python 代码，TextMate 语法高亮，防抖自动保存；顶栏带撤销/重做/搜索，底部符号快捷条；运行后底部弹出输出面板。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    onBack: () -> Unit,
    onOpenTriggers: () -> Unit,
    onOpenLogs: () -> Unit,
    viewModel: EditorViewModel = hiltViewModel()
) {
    val script by viewModel.script.collectAsState()
    val content by viewModel.content.collectAsState()
    val currentLog by viewModel.currentLog.collectAsState()
    val isDirty by viewModel.isDirty.collectAsState()
    val context = LocalContext.current
    var editor by remember { mutableStateOf<CodeEditor?>(null) }

    // 撤销/重做可用态：跟随内容变化事件刷新（undo/redo 本身也触发该事件）
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    // 查找条状态
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    // 运行输出面板开关（面板内容绑定 ViewModel.currentLog，本次运行实时刷新）
    var panelOpen by rememberSaveable { mutableStateOf(false) }

    // 按关键词启动搜索（EditorSearcher 内部异步线程执行）；空关键词停止搜索
    val doSearch: (String) -> Unit = { q ->
        editor?.let { e ->
            if (q.isEmpty()) e.searcher.stopSearch()
            else e.searcher.search(q, EditorSearcher.SearchOptions(EditorSearcher.SearchOptions.TYPE_NORMAL, true))
        }
    }

    // 返回（顶栏返回键与系统返回手势一致）：输出面板开着先收面板，否则先保存再退出
    val saveAndExit: () -> Unit = {
        val text = editor?.text?.toString()
        if (text == null) onBack() else viewModel.saveNow(text, onBack)
    }
    BackHandler {
        if (panelOpen) panelOpen = false else saveAndExit()
    }

    // 灌入正文：等编辑器创建与内容就绪后进行；content 已是 ViewModel 持有的最新正文（重建不再回灌 init 旧值）
    LaunchedEffect(editor, content) {
        val e = editor ?: return@LaunchedEffect
        val c = content ?: return@LaunchedEffect
        // 仅内容真正不同才 setText：content 随每次编辑刷新会重启本 effect，无守卫会每次击键全量灌入（光标/撤销栈被重置）
        if (e.text.toString() != c) e.setText(c)
    }

    // 深链/日志页「打开脚本」行号定位：正文灌入后一次性消费（ViewModel 侧守卫，配置重建不重复跳）
    LaunchedEffect(editor, content) {
        val e = editor ?: return@LaunchedEffect
        if (content == null) return@LaunchedEffect
        viewModel.consumeJumpLine()?.let { line ->
            e.setSelection(line - 1, 0)
            e.ensureSelectionVisible()
        }
    }

    // 退出页面时释放编辑器资源
    // ⚠️ 必须在 effect 内先把 key 值捕获为局部变量：直接读 editor 状态会在
    // onDispose 时拿到"最新值"——状态从 null 变为实例时旧 effect 的 onDispose
    // 会把刚创建的编辑器 release() 掉（语言被置回 EmptyLanguage，高亮消失）
    DisposableEffect(editor) {
        val current = editor
        onDispose { current?.release() }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                // 脏标记：正文与上次落盘不一致时标题带 ●（防抖 1.5s 保存窗口内也亮，防静默丢失无感知）
                title = (script?.name ?: "加载中…").let { if (isDirty) "● $it" else it },
                onBack = saveAndExit,
                actions = {
                    GlassIconButton(onClick = { editor?.undo() }, enabled = canUndo) {
                        Icon(painterResource(R.drawable.ic_undo_24), contentDescription = "撤销",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GlassIconButton(onClick = { editor?.redo() }, enabled = canRedo) {
                        Icon(painterResource(R.drawable.ic_redo_24), contentDescription = "重做",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GlassIconButton(onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) editor?.searcher?.stopSearch()
                    }) {
                        Icon(Icons.Default.Search, contentDescription = "搜索",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 运行主按钮：品牌渐变玻璃 FAB（编辑器最高频操作，视觉权重最高；替换原裸 FilledTonalButton）
                    LiquidGlassFab(
                        text = "运行",
                        onClick = {
                            // 面板已开时再点运行 = 重新运行，ViewModel 换新 logId，面板自动重绑不串台
                            val text = editor?.text?.toString()
                            if (text != null) {
                                viewModel.run(text)
                                panelOpen = true
                            }
                        },
                        icon = Icons.Default.PlayArrow,
                        backdrop = LocalLiquidGlassBackdrop.current
                            ?: com.kyant.backdrop.backdrops.emptyBackdrop(),
                        modifier = Modifier.padding(end = 2.dp)
                    )
                    var menuOpen by remember { mutableStateOf(false) }
                    Box {  // 锚点盒：菜单贴按钮弹出
                    GlassIconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GlassDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("触发器") },
                            onClick = { menuOpen = false; onOpenTriggers() }
                        )
                        DropdownMenuItem(
                            text = { Text("运行日志") },
                            onClick = { menuOpen = false; onOpenLogs() }
                        )
                        DropdownMenuItem(
                            text = { Text("版本历史") },
                            onClick = { menuOpen = false; viewModel.loadVersions() }
                        )
                        DropdownMenuItem(
                            text = { Text("创建桌面快捷方式") },
                            onClick = {
                                menuOpen = false
                                viewModel.createShortcut()
                                Toast.makeText(context, "已创建桌面快捷方式", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier
            .fillMaxSize()
            .padding(padding)) {
            if (searchOpen) {
                FindBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it; doSearch(it) },
                    onPrev = { editor?.searcher?.gotoPrevious() },
                    onNext = { editor?.searcher?.gotoNext() },
                    onClose = {
                        searchOpen = false
                        editor?.searcher?.stopSearch()
                    }
                )
            }
            // TextMate 语言随脚本语言切换（script 异步加载，factory 时未知，故在 update 里带守卫设置）
            var appliedLang by remember { mutableStateOf("") }
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    ensureTextMate(ctx)
                    CodeEditor(ctx).apply {
                        // TextMate 配色与语法高亮（深色 darcula；语言：python/javascript）
                        colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
                        setTextSize(14f)
                        subscribeEvent(ContentChangeEvent::class.java) { _, _ ->
                            viewModel.onContentChanged(text.toString())
                            canUndo = text.canUndo()
                            canRedo = text.canRedo()
                            // 文本变化后旧匹配位置失效，查找条开着就按当前关键词重搜
                            if (searchOpen) doSearch(searchQuery)
                        }
                    }.also { editor = it }
                },
                update = { ev ->
                    val want = if (script?.language == com.pyassist.data.ScriptRepository.LANG_JS)
                        "source.js" else "source.python"
                    if (appliedLang != want) {
                        ev.setEditorLanguage(TextMateLanguage.create(want, true))
                        appliedLang = want
                    }
                }
            )
            // 符号快捷条：仅编辑器页有，占布局不遮挡内容；imePadding 保证被键盘顶起而不是遮住
            Box(modifier = Modifier.imePadding()) {
                // 特殊键分支：⇤ 反缩进（删行首 ≤4 空格），其余照常插入
                SymbolBar(onInsert = { text, back ->
                    editor?.let { if (text == DEDENT) dedentLine(it) else insertAtCursor(it, text, back) }
                })
            }
            // 运行输出面板：布局内占位（非弹窗）；竖屏占 40%、横屏占 55%（横屏总高小，输出需要更多可见行）
            if (panelOpen) {
                val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                HorizontalDivider()
                RunOutputPanel(
                    log = currentLog,
                    onStop = { viewModel.stopRun() },
                    onClose = { panelOpen = false },
                    // 报错一键跳：末帧行号 → sora-editor 光标定位并滚动（0-based 行）
                    onJumpToLine = { line ->
                        editor?.let {
                            it.setSelection(line - 1, 0)
                            it.ensureSelectionVisible()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(if (isLandscape) 0.55f else 0.4f)
                )
            }
        }
    }

    // 版本历史弹窗
    val showVersions by viewModel.showVersions.collectAsState()
    val versions by viewModel.versions.collectAsState()
    if (showVersions) {
        VersionHistoryDialog(
            versions = versions,
            onDismiss = { viewModel.dismissVersions() },
            onRevert = { timestamp -> viewModel.revertToVersion(timestamp, editor?.text?.toString() ?: "") }
        )
    }
}

/** 版本历史弹窗：显示脚本的版本列表，支持恢复到指定版本。 */
@Composable
private fun VersionHistoryDialog(
    versions: List<com.pyassist.data.ScriptVersion>,
    onDismiss: () -> Unit,
    onRevert: (Long) -> Unit
) {
    val context = LocalContext.current
    var confirmRevert by remember { mutableStateOf<Long?>(null) }

    com.pyassist.ui.theme.GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("版本历史") },
        text = {
            if (versions.isEmpty()) {
                Text("暂无版本记录", style = MaterialTheme.typography.bodyMedium)
            } else {
                Column {
                    Text(
                        "共 ${versions.size} 个版本，点击恢复",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(versions.size) { index ->
                            val version = versions[index]
                            val date = java.text.SimpleDateFormat(
                                "MM-dd HH:mm:ss",
                                java.util.Locale.getDefault()
                            ).format(java.util.Date(version.timestamp))
                            val preview = version.content.take(100).replace("\n", " ")

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { confirmRevert = version.timestamp }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(date, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    "恢复",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (index < versions.size - 1) {
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    // 确认恢复弹窗
    confirmRevert?.let { timestamp ->
        com.pyassist.ui.theme.GlassDialog(
            onDismissRequest = { confirmRevert = null },
            title = { Text("确认恢复") },
            text = { Text("恢复到此版本将覆盖当前内容，当前版本会自动备份。") },
            confirmButton = {
                TextButton(onClick = {
                    onRevert(timestamp)
                    confirmRevert = null
                }) { Text("恢复", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRevert = null }) { Text("取消") }
            }
        )
    }
}
