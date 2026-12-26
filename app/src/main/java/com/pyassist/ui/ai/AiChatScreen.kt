package com.pyassist.ui.ai

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.LiquidGlassFab
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.List
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.launch

/**
 * AI 助手聊天页：助手（人格卡驱动，默认伊迪丝）的纯文本前端（静默模式，不播报不弹悬浮卡片）。
 * 交互对齐主流 AI 工具（ChatGPT / Kimi）：
 * - 助手消息全宽无气泡，过程步骤折叠为「已完成 N 步」摘要，可展开
 * - 流式文本带光标实时上屏，接近底部时才跟随滚动
 * - 胶囊输入框 + 圆形发送键；生成中变为停止键
 * - 顶栏「新对话」清空记录与助手多轮上下文；建议词条点击直接发送
 *
 * 结构（施工第二批④拆文件，本文件只留页面骨架/状态接线/顶层布局）：
 * - 消息渲染件 → AiMessageItems.kt；输入栏 → AiInputBar.kt；会话管理 → AI 中枢（AiHubScreen，2026-10-05 收口）；
 *   技能/MCP 快捷面板 → AiSkillPanel.kt；富卡片 → AiRichCards.kt
 */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiChatScreen(
    /** 指定打开的会话 id（AI 中枢列表点入）；0=恢复最近会话（经 SavedStateHandle 注入 VM）。 */
    initialSessionId: Long = 0L,
    /** 返回回调（中枢推入态显示返回箭头）；空=Tab 根态（无返回箭头）。 */
    onBack: (() -> Unit)? = null,
    onOpenLogs: () -> Unit = {},
    onOpenScriptLog: (Long) -> Unit = {},
    onOpenSkills: () -> Unit = {},
    viewModel: AiChatViewModel = hiltViewModel()
) {
    val messages by viewModel.messages.collectAsState()
    val active by viewModel.activeMessage.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val proposals by viewModel.proposals.collectAsState()
    var showInbox by remember { mutableStateOf(false) }
    val pendingConfirmName by viewModel.pendingConfirmName.collectAsState()
    var input by rememberSaveable { mutableStateOf("") }  // 旋转/重建不丢草稿
    // 技能快捷面板（输入框左侧 ✨ 按钮）
    var showSkillPanel by remember { mutableStateOf(false) }

    // ─── 多模态输入 launcher（拍照/相册/文件；选择即复制进工作区 shared/inbox） ───
    var cameraUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = cameraUri
        cameraUri = null
        if (ok && u != null) viewModel.addFromUri(u, isImage = true)
    }
    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { viewModel.addFromUri(it, isImage = true) }
    }
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { viewModel.addFromUri(it, isImage = false) }
    }
    // 多会话管理已收口 AI 中枢（会话列表/重命名/删除在列表长按），聊天页不再有抽屉
    val currentSessionId by viewModel.currentSessionId.collectAsState()
    // 人格卡：当前会话人格（顶栏/空态/横幅）+ 全量卡表（选择弹层）
    val persona by viewModel.persona.collectAsState()
    val personas by viewModel.personas.collectAsState()
    var showPersonaPicker by remember { mutableStateOf(false) }
    // 编辑器：open + target 分离（target=null 即「新建」形态）
    var personaEditorOpen by remember { mutableStateOf(false) }
    var personaEditTarget by remember { mutableStateOf<com.pyassist.data.Persona?>(null) }
    // 待确认的 retry 目标消息 id（截断范围超本轮时先弹确认）；待确认的停止请求同理
    var retryTarget by remember { mutableStateOf<Long?>(null) }
    var showStopConfirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val listScope = androidx.compose.runtime.rememberCoroutineScope()
    // busy 期发送被拦截的轻提示（ViewModel 侧无既有提示通道，最小 SharedFlow → Toast）
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.toast.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }
    // 主动消息未读清零：进页/在页由 AiChatViewModel.clearUnread 走 DB（中枢角标同源），prefs 计数已废弃
    // 引擎说明：页面回到前台时重读 prefs（设置页切换引擎后返回即更新）
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val engineLine by androidx.compose.runtime.produceState(viewModel.engineLine(), lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) value = viewModel.engineLine()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        awaitDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // 人格数据：页面回到前台时重读（选择器/编辑器内变更走 VM 回调即时刷新，这里兜外部改动）
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) viewModel.refreshPersona()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // busy 时发送 = 副驾驶中途纠偏（不打断当前任务，agent 下轮注入）；空闲 = 正常新任务
    fun trySend() {
        val text = input.trim()
        if (text.isEmpty()) return
        input = ""
        if (busy) viewModel.steer(text) else viewModel.send(text)
    }

    // 滚底纪律：整表首载（打开页/切会话）与用户新发起的活跃任务 → 强制贴底；其余增量
    // （建议内联卡出现/消失、后台任务定稿等）→ 仅当列表原本贴底才跟随，不抢用户阅读位置
    // ⚠️ itemCount 必须与 LazyColumn 实际条目数严格一致（建议内联卡/消息/活跃任务/空态页/确认门各占一项）——
    // 曾漏计附加 item 导致 scrollToItem 定位到倒数第二条，流式每 tick 把那条高消息的顶部
    // 钉到视口顶部（用户看到的"反复跳到最上方"）。
    val emptyState = messages.isEmpty() && active == null
    val itemCount = (if (proposals.isNotEmpty()) 1 else 0) + messages.size +
        (if (active != null) 1 else 0) + (if (emptyState) 1 else 0) +
        (if (pendingConfirmName != null) 1 else 0)

    /** 贴到列表绝对底部：scrollToItem 的 scrollOffset 传 Int.MAX_VALUE，被列表末尾边界 clamp 成
     *  "末项底部贴视口底"——单次滚动原子到位。旧实现 scrollToItem(last)+scrollBy(1_000_000f) 是两段
     *  独立滚动、中间必出一帧（长回答先跳项顶再冲底），是列表反复抽搐的主因，勿改回双段跳。 */
    suspend fun snapToBottom() {
        if (itemCount == 0) return
        listState.scrollToItem(itemCount - 1, Int.MAX_VALUE)
    }

    // 贴底判定（像素级）：可见末项就是最后一项、且其底边距视口底 ≤ 阈值才算贴底。
    // 旧实现按"项数"容差（lastVisible >= total-2）——长回答一项上千像素，用户上翻一大段
    // 仍被判贴底、流式每分片拽回底部（滑动 bug 根因）；项数容差在长条目列表里完全失真。
    val stickThresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    fun stuckToBottom(): Boolean {
        val info = listState.layoutInfo
        if (info.totalItemsCount == 0) return true
        val last = info.visibleItemsInfo.lastOrNull() ?: return true
        if (last.index != info.totalItemsCount - 1) return false
        return (last.offset + last.size) - info.viewportEndOffset <= stickThresholdPx
    }

    // 整表首载贴底（按当前会话只记一次）：打开页/切会话后停在最新一条；之后的被动增量仅在原本贴底时跟随
    var loadedSessionId by remember { mutableStateOf(Long.MIN_VALUE) }
    LaunchedEffect(itemCount) {
        if (itemCount == 0) return@LaunchedEffect
        if (loadedSessionId != currentSessionId) {
            loadedSessionId = currentSessionId
            snapToBottom()
            return@LaunchedEffect
        }
        if (stuckToBottom()) snapToBottom()
    }
    // 用户新发起的活跃任务（send/retry/tryRun 必建 active）→ 无条件贴底；
    // 定稿时 active 由有到无同样换 key 触发本块，非空守卫将其排除（该增量交给上面的跟随判定）
    LaunchedEffect(active?.id) {
        if (active?.id != null && itemCount > 0) snapToBottom()
    }
    // 跟随滚动 tick：文本长度 + 条目数 + 末条目内容指纹（tool_done 原位更新状态/摘要时条目数不变，靠指纹触发）
    val lastTick = active?.let {
        Triple(it.text.length, it.steps.size,
            it.steps.lastOrNull()?.let { s -> s.label.length + s.detail.length + s.status.ordinal } ?: 0)
    }
    // 回到底部 FAB：不贴底（像素级口径）时出现；离开期间有新流式内容则带提示点
    val showScrollFab by remember {
        derivedStateOf { !stuckToBottom() }
    }
    var hasNewWhileAway by remember { mutableStateOf(false) }
    LaunchedEffect(lastTick) {
        if (itemCount == 0) return@LaunchedEffect
        if (stuckToBottom()) {
            snapToBottom()
        } else {
            hasNewWhileAway = true  // 用户在上面阅读，流式仍在更新 → FAB 带新内容点
        }
    }
    LaunchedEffect(showScrollFab) { if (!showScrollFab) hasNewWhileAway = false }

        if (showInbox) {
        ProposalInboxDialog(
            proposals = proposals,
            personaName = persona.name,
            onAccept = { viewModel.acceptProposal(it); showInbox = false },
            onIgnore = { viewModel.dismissProposal(it) },
            onReflectNow = { viewModel.runReflectionNow(); showInbox = false },
            onDismiss = { showInbox = false }
        )
    }

    // 重新生成确认：仅当截断会殃及本轮之外的消息时弹出（净丢弃 >1 条）
    retryTarget?.let { targetId ->
        GlassDialog(
            onDismissRequest = { retryTarget = null },
            title = { Text("重新生成？") },
            text = { Text("将删除此条回答之后的 ${viewModel.retryDiscardCount(targetId) - 1} 条消息，并重新执行该指令。将用当前引擎原样重发同一句指令。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.retry(targetId)
                    retryTarget = null
                }) { Text("删除并重新生成") }
            },
            dismissButton = {
                TextButton(onClick = { retryTarget = null }) { Text("取消") }
            }
        )
    }

    // 停止确认：会逐个取消所有运行中任务，有助手链路之外的脚本在跑时先告知范围
    if (showStopConfirm) {
        GlassDialog(
            onDismissRequest = { showStopConfirm = false },
            title = { Text("停止生成？") },
            text = { Text("停止将同时终止正在运行的：${viewModel.runningNames.value.orEmpty()}") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.stop()
                    showStopConfirm = false
                }) { Text("全部停止") }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) { Text("取消") }
            }
        )
    }

    // 会话管理（列表/新建/重命名/删除/功能入口）已整体收口 AI 中枢——聊天页专注对话本身
    Scaffold(
        topBar = {
            LiquidTopBar(
                title = persona.name,
                subtitle = engineLine,
                leading = {
                    // 中枢推入态：返回 AI 中枢（会话列表）
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回 AI 中枢")
                        }
                    }
                    // 人格头像（点按打开人格选择弹层；尺寸沿用 32dp 圆）
                    PersonaAvatar(persona.avatar, 32.dp, onClick = { showPersonaPicker = true })
                },
                // 标题人格化：当前会话人格名（点按开选择弹层）；副标题引擎行不动
                titleContent = {
                    Text(
                        persona.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showPersonaPicker = true }
                    )
                    Text(
                        engineLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // 体状态卡已按用户要求整体移除（2026-09-29：状态卡不实用）——
                    // 体设置入口保留在「设置 → AI 与助手 → 主动行为」与 AI 抽屉
                },
                actions = {
                    // 建议收件箱：唯一常驻入口（抽屉/横幅重复入口已收敛 P0-2；未读计数角标）
                    Box {
                        IconButton(onClick = { showInbox = true }) {
                            Icon(
                                androidx.compose.ui.res.painterResource(com.pyassist.R.drawable.ic_pan_bulb),
                                contentDescription = "建议收件箱",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (proposals.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 6.dp, end = 6.dp)
                                    .size(7.dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        // 推入子页后浮动底栏不再显示：底部系统条 inset 不再让位——输入栏贴底（用户要求 2026-10-05）；
        // 顶栏让位与键盘避让（imePadding）保持原样
        Column(
            modifier = Modifier.fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .imePadding()
        ) {
            // 输入栏采全局极光层（PyAssistTheme 注入；页内嵌套录制层已拆——与全局层并存
            // 会在真机上搞坏其他页的卡片采样，见 ScriptListScreen 同注释）。代价：输入栏透极光不透消息流。
            val glassBackdrop = com.pyassist.ui.theme.LocalLiquidGlassBackdrop.current
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().bottomBarScrollSink(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (proposals.isNotEmpty()) {
                    // 富交互卡片：建议（第一个提案内联展示，可直接采纳/忽略；右上角「全部 N 条 ›」跳收件箱）
                    item(key = "proposal_card") {
                        val p = proposals.first()
                        AiProposalCard(
                            title = p.title,
                            detail = p.detail,
                            createdAt = p.createdAt,
                            moreCount = proposals.size - 1,
                            onMore = { showInbox = true },
                            onAccept = { viewModel.acceptProposal(p) },
                            onIgnore = { viewModel.dismissProposal(p) },
                            onLater = { showInbox = true }
                        )
                    }
                }
                if (messages.isEmpty() && active == null) {
                    // 空态：人格化问候 + 建议词条（体状态卡已按用户要求移除）
                    item { EmptyState(
                        persona = persona,
                        onSuggestion = { viewModel.send(it) }
                    ) }
                }
                items(messages, key = { it.id }) { msg ->
                    when (msg.role) {
                        ChatRole.USER -> UserBubble(msg, onDelete = { viewModel.deleteMessage(it) })
                        ChatRole.ASSISTANT -> AssistantMessage(
                            msg,
                            personaAvatar = persona.avatar,
                            onTryRun = { sid -> viewModel.tryRun(sid) },
                            onOpenScriptLog = onOpenScriptLog,
                            onFeedback = { mid, v -> viewModel.setFeedback(mid, v) },
                            onRetry = { mid ->
                                // 截断只影响本轮（净丢弃 ≤1）直接重放；殃及其他轮次先确认
                                if (viewModel.retryDiscardCount(mid) > 1) retryTarget = mid
                                else viewModel.retry(mid)
                            },
                            onOpenLogs = onOpenLogs,
                            onQuickAction = { action -> viewModel.send(action) },
                            busy = busy
                        )
                    }
                }
                // 活跃任务独立成 item：流式分片只重组这一条（P1-5）
                active?.let { act ->
                    item(key = "active_${act.id}") {
                        // 流式文本节流：运行中按 90ms 轮询采样；完成后直渲最终文本。
                        // 关键修复：循环条件同时检查 id 和 running，且设超时兜底防卡死
                        val throttledText by androidx.compose.runtime.produceState(act.text, act.id) {
                            var rounds = 0
                            while (active?.id == act.id && active?.running == true && rounds < 10000) {
                                kotlinx.coroutines.delay(90)
                                value = active?.text ?: value
                                rounds++
                            }
                            // 任务结束后用最终文本（不再依赖 active 状态）
                            val finalText = active?.text ?: act.text
                            if (finalText.isNotBlank()) value = finalText
                        }
                        AssistantMessage(
                            if (act.running) act.copy(text = throttledText) else act.copy(text = throttledText),
                            personaAvatar = persona.avatar,
                            onTryRun = { sid -> viewModel.tryRun(sid) },
                            onOpenScriptLog = onOpenScriptLog,
                            onFeedback = { mid, v -> viewModel.setFeedback(mid, v) },
                            onRetry = {},  // running 中不显示操作行，回调不会触发
                            onOpenLogs = onOpenLogs,
                            onQuickAction = { action -> viewModel.send(action) },
                            busy = busy
                        )
                    }
                }
                // 确认门内联卡片：助手发现疑似误匹配时给一键裁决入口（等效打「确认/取消」，全程留痕）
                pendingConfirmName?.let { target ->
                    item(key = "confirm_gate") {
                        ConfirmGateCard(
                            targetName = target,
                            onConfirm = { viewModel.send("确认") },
                            onCancel = { viewModel.send("取消") }
                        )
                    }
                }
            }

            // 确认卡片出现 → 滚到底（它在列表末尾，可能超出可视区）
            LaunchedEffect(pendingConfirmName) {
                if (pendingConfirmName != null && itemCount > 0) {
                    snapToBottom()  // 末尾确认卡片（可能超出可视区，滚到绝对底部）
                }
            }

            // 回到底部 FAB（上翻阅读时出现；有红点 = 离开期间有新流式内容）
            // 玻璃圆形小按钮：LiquidGlassFab 图标形态（白底轻染无投影，材质参数 Glass.kt 单点维护）
            if (showScrollFab) {
                LiquidGlassFab(
                    text = "",
                    onClick = {
                        hasNewWhileAway = false
                        // totalItemsCount-1 才是最后项索引（含确认卡片等附加 item）
                        listScope.launch { snapToBottom() }
                    },
                    icon = Icons.Filled.KeyboardArrowDown,
                    backdrop = glassBackdrop ?: com.kyant.backdrop.backdrops.emptyBackdrop(),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 12.dp)
                        .size(38.dp),
                    badge = hasNewWhileAway,
                    contentDescription = "回到底部"
                )
            }
            }  // Box end

            // 多模态输入（2026-10-04）：待发送附件 chips（缩略图/文件名+×）+ 附件来源菜单
            val pendingAtts by viewModel.pendingAttachments.collectAsState()
            var showAttachMenu by remember { mutableStateOf(false) }
            if (pendingAtts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
                ) {
                    pendingAtts.forEach { a ->
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                                .padding(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (a.isImage) {
                                coil.compose.AsyncImage(
                                    model = java.io.File(a.path),
                                    contentDescription = a.name,
                                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)),
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                                )
                            } else {
                                Icon(
                                    Icons.Default.List,
                                    contentDescription = "文件",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(
                                a.name,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                modifier = Modifier.widthIn(max = 90.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "移除附件",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { viewModel.removeAttachment(a.path) }
                                    .padding(4.dp)
                                    .size(16.dp)
                            )
                        }
                    }
                }
            }
            Box {
                InputBar(
                backdrop = glassBackdrop ?: com.kyant.backdrop.backdrops.emptyBackdrop(),
                input = input,
                onInputChange = { input = it },
                busy = busy,
                onSend = { trySend() },
                onSteer = { trySend() },  // busy 时 trySend 内部走副驾驶纠偏（steer）
                onStop = {
                    // 停止会逐个取消所有运行中任务：有助手链路之外的脚本在跑时先弹确认，否则直接停
                    val others = viewModel.runningNames.value
                        ?.split("、")
                        ?.filter { it != com.pyassist.trigger.voice.VoiceCommandDispatcher.ASSISTANT_SCRIPT_NAME }
                        .orEmpty()
                    if (others.isEmpty()) viewModel.stop() else showStopConfirm = true
                },
                onSkillClick = { showSkillPanel = true },
                onAttachClick = { showAttachMenu = true }
                )
                GlassDropdownMenu(
                    expanded = showAttachMenu,
                    onDismissRequest = { showAttachMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("📷 拍照") },
                        onClick = {
                            showAttachMenu = false
                            val dir = java.io.File(context.cacheDir, "camera").apply { mkdirs() }
                            val f = java.io.File(dir, "attach_${System.currentTimeMillis()}.jpg")
                            cameraUri = androidx.core.content.FileProvider.getUriForFile(
                                context, context.packageName + ".fileprovider", f)
                            cameraLauncher.launch(cameraUri!!)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("相册图片") },
                        onClick = { showAttachMenu = false; galleryLauncher.launch("image/*") }
                    )
                    DropdownMenuItem(
                        text = { Text("文件") },
                        onClick = { showAttachMenu = false; fileLauncher.launch("*/*") }
                    )
                }
            }
        }
    }

    // 技能快捷面板（底部弹层）：分组快捷方式 → 点按填充提示词，长按/表单确认直接发送
    if (showSkillPanel) {
        SkillPanelSheet(
            onOpenSkills = {
                showSkillPanel = false
                onOpenSkills()
            },
            onPick = { prompt ->
                input = prompt
                showSkillPanel = false
            },
            onSend = { text ->
                viewModel.send(text)
                showSkillPanel = false
            },
            onDismiss = { showSkillPanel = false }
        )
    }

    // 会话项长按菜单已整体移入 AiSessionDrawer（menuTarget/renameTarget/deleteTarget 三态，
    // 删除带二次确认）——此处旧弹窗为不可达死代码，删除（2026-09-29 卡片批收口）

    // 人格选择弹层：点按切换（全局当前 + 当前会话绑定）；编辑器叠在其上（编辑返回后列表已是刷新态）
    if (showPersonaPicker) {
        PersonaPickerDialog(
            personas = personas,
            currentId = persona.id,
            onSelect = {
                viewModel.selectPersona(it)
                showPersonaPicker = false
            },
            onNew = {
                personaEditTarget = null
                personaEditorOpen = true
            },
            onEdit = {
                personaEditTarget = it
                personaEditorOpen = true
            },
            onDismiss = { showPersonaPicker = false }
        )
    }

    // 人格编辑器（target=null = 新建）；保存/删除后 VM 侧 refreshPersona 回流顶栏与列表
    if (personaEditorOpen) {
        PersonaEditorDialog(
            initial = personaEditTarget,
            onSave = {
                viewModel.savePersona(it)
                personaEditorOpen = false
            },
            onDelete = {
                viewModel.deletePersona(it)
                personaEditorOpen = false
            },
            onDismiss = { personaEditorOpen = false }
        )
    }
}
