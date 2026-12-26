package com.pyassist.ui.ai

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.material3.TextButton
import com.pyassist.data.ChatRepository
import com.pyassist.data.Persona
import com.pyassist.data.PersonaStore
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.EmptyState
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.LeadingIconBadge
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LocalLiquidIsDark
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.topBarScrollProgress
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * 「助手」页（原 AI 中枢）：Segmented【对话｜自主】。
 * 对话 = 新对话 + 会话列表；自主 = 目标/观察/关注列表/智能任务/技能/账本/能力目录。
 * 运行环境（服务管家/MCP/插件）与主动行为/人格等配置归「我的」，这里不重复。
 */
@HiltViewModel
class AiHubViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appCtx: android.content.Context,
    private val chatRepository: ChatRepository
) : ViewModel() {

    /** 全部会话（最近活跃在前，DAO 排序）。 */
    val sessions: StateFlow<List<com.pyassist.data.db.ChatSessionEntity>> =
        chatRepository.observeSessions()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 人格卡全量 + 全局当前人格 id（会话行头像/名字解析走 PersonaStore.resolveSession 纯函数）。 */
    private val _personas = MutableStateFlow<List<Persona>>(emptyList())
    val personas: StateFlow<List<Persona>> = _personas.asStateFlow()
    private val _currentPersonaId = MutableStateFlow(0L)
    val currentPersonaId: StateFlow<Long> = _currentPersonaId.asStateFlow()

    init { refresh() }

    /** 重读人格（中枢每次进入组合时调：编辑人格卡返回后头像/名字即新）。 */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                PersonaStore.ensureSeeded(appCtx)
                _personas.value = PersonaStore.all(appCtx)
                _currentPersonaId.value = PersonaStore.current(appCtx).id
            }
        }
    }

    /** 新建会话并回调 id（调用方跳转聊天子页）。 */
    fun createNew(onCreated: (Long) -> Unit) {
        viewModelScope.launch {
            onCreated(chatRepository.createSession("新对话"))
        }
    }

    /** 删除会话（长按菜单；消息一并清，ChatRepository.deleteSession 单点）。 */
    fun delete(item: com.pyassist.data.db.ChatSessionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.deleteSession(item.id)
        }
    }

    /** 重命名会话（长按菜单；空名忽略）。 */
    fun rename(item: com.pyassist.data.db.ChatSessionEntity, newName: String) {
        val t = newName.trim()
        if (t.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.renameSession(item.id, t)
        }
    }
}

/** 会话时间人类可读：当天 HH:mm，今年 MM-dd，往年 yyyy-MM-dd。纯函数。 */
internal fun hubSessionTime(ts: Long, now: Long): String {
    if (ts <= 0) return ""
    val f = if (SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(now)) ==
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))
    ) SimpleDateFormat("HH:mm", Locale.US)
    else if (SimpleDateFormat("yyyy", Locale.US).format(Date(now)) ==
        SimpleDateFormat("yyyy", Locale.US).format(Date(ts))
    ) SimpleDateFormat("MM-dd", Locale.US)
    else SimpleDateFormat("yyyy-MM-dd", Locale.US)
    return f.format(Date(ts))
}

/** 未读角标文案：1-98 显示数字，≥99 显示 99+；0 返回空串（不显示）。纯函数，单测直调。 */
internal fun unreadBadgeText(unread: Int): String = when {
    unread <= 0 -> ""
    unread >= 99 -> "99+"
    else -> unread.toString()
}

/** AI 功能入口条目（中枢下半区；路由与工具页同名页面共用）。 */
private data class HubEntry(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AiHubScreen(
    onOpenSession: (Long) -> Unit,
    onOpenWatch: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenWatchlist: () -> Unit,
    onOpenAutonomyLedger: () -> Unit,
    onOpenCapability: () -> Unit,
    onOpenSmartTasks: () -> Unit,
    onOpenSkills: () -> Unit = {},
    viewModel: AiHubViewModel = hiltViewModel()
) {
    val sessions by viewModel.sessions.collectAsState()
    val personas by viewModel.personas.collectAsState()
    val currentPersonaId by viewModel.currentPersonaId.collectAsState()
    val now = System.currentTimeMillis()
    // 中枢每次进入组合重读人格卡（编辑人格返回后头像/名字即新）
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.refresh() }
    var segment by rememberSaveable { mutableStateOf(0) }
    // 长按菜单三态（照 AiSessionDrawer 口径）：menuTarget=菜单 / renameTarget=重命名 / deleteTarget=删除确认
    var menuTarget by remember { mutableStateOf<com.pyassist.data.db.ChatSessionEntity?>(null) }
    var renameTarget by remember { mutableStateOf<com.pyassist.data.db.ChatSessionEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<com.pyassist.data.db.ChatSessionEntity?>(null) }
    val listState = rememberLazyListState()

    val entries = listOf(
        HubEntry(Icons.Default.Info, "Watch 观察", "盯住设备/网页/状态，满足条件自动行动", onOpenWatch),
        HubEntry(Icons.Default.Star, "目标", "立长期目标，AI 每天自动推进并汇报进展", onOpenGoals),
        HubEntry(Icons.Default.Notifications, "关注列表", "悬而未决的问题，有答案主动告诉你", onOpenWatchlist),
        HubEntry(Icons.Default.PlayArrow, "智能任务", "定时 AI 任务：晨报/复盘模板一键创建", onOpenSmartTasks),
        HubEntry(Icons.Default.Favorite, "技能管理", "自定义 AI 任务模板与工具白名单", onOpenSkills),
        HubEntry(Icons.Default.DateRange, "自治账本", "AI 自主开销对账：token/任务/提案/技能", onOpenAutonomyLedger),
        HubEntry(Icons.Default.Build, "能力目录", "AI 可用能力一览：工具组/MCP/脚本/WebApp", onOpenCapability)
    )

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "助手",
                scrollProgress = topBarScrollProgress(listState)
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            LiquidSegmented(
                options = listOf("对话", "自主"),
                selectedIndex = segment,
                onSelect = { segment = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().bottomBarScrollSink(),
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp, top = 10.dp,
                    bottom = 16.dp + LiquidTabBarClearance
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (segment == 0) {
                    // ─── 新对话 ───
                    item {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            ContentSectionRow(onClick = { viewModel.createNew(onOpenSession) }) {
                                LeadingIconBadge(icon = Icons.Default.Add)
                                Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                    Text("新对话", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "开始一段新的对话",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                            ContentSectionDivider()
                        }
                    }

                    // ─── 会话列表（分组容器，微信式头像/预览/时间/未读） ───
                    if (sessions.isNotEmpty()) {
                        item { ContentSectionHeader("会话（${sessions.size}）") }
                        item {
                            ContentSection(modifier = Modifier.fillMaxWidth()) {
                                sessions.forEachIndexed { index, s ->
                                    if (index > 0) ContentSectionDivider()
                                    val persona = PersonaStore.resolveSession(s.personaId, currentPersonaId, personas)
                                    HubSessionRow(
                                        session = s,
                                        persona = persona,
                                        timeText = hubSessionTime(s.updatedAt, now),
                                        onClick = { onOpenSession(s.id) },
                                        onLongClick = { menuTarget = s }
                                    )
                                }
                            }
                        }
                    } else {
                        item {
                            EmptyState(
                                icon = Icons.Default.Email,
                                title = "还没有对话",
                                hint = "点上方「新对话」开始",
                                modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
                            )
                        }
                    }
                } else {
                    // ─── 自主能力入口（同质收一组 ContentSection） ───
                    item { ContentSectionHeader("自主能力") }
                    item {
                        ContentSection(modifier = Modifier.fillMaxWidth()) {
                            entries.forEachIndexed { index, e ->
                                if (index > 0) ContentSectionDivider()
                                ContentSectionRow(onClick = e.onClick) {
                                    LeadingIconBadge(icon = e.icon)
                                    Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                        Text(e.title, style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            e.subtitle,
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
                    item {
                        Text(
                            "运行环境、MCP、插件与主动行为已归入「我的」",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                        )
                    }
                }
            }
        }
    }

    // ── 长按菜单（重命名 / 删除；删除先二次确认，照 AiSessionDrawer 口径） ──
    menuTarget?.let { session ->
        GlassDialog(
            onDismissRequest = { menuTarget = null },
            title = { Text(session.title) },
            confirmButton = {
                TextButton(onClick = { renameTarget = session; menuTarget = null }) { Text("重命名") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { deleteTarget = session; menuTarget = null }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { menuTarget = null }) { Text("取消") }
                }
            }
        )
    }

    // 重命名弹窗（空名忽略；sessions 流 Room 直推，列表即时刷新）
    renameTarget?.let { session ->
        var newName by remember { mutableStateOf(session.title) }
        GlassDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名会话") },
            text = {
                GlassTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = "会话名称",
                    modifier = Modifier.fillMaxWidth()
                )
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.rename(session, newName)
                    renameTarget = null
                }) { Text("确定") }
            }
        )
    }

    // 删除二次确认（长按会话）：清消息 + 删会话行（照 AiSessionDrawer 口径，文案补不可恢复提示）
    deleteTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除会话") },
            text = { Text("删除会话《${target.title}》？该会话全部消息将清除，此操作不可恢复。") },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(target)
                    deleteTarget = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
}

/** 会话行：头像 + 标题/时间 + 预览/未读；按压微高亮反馈（与 ContentSectionRow 同款 Apple 列表触感）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HubSessionRow(
    session: com.pyassist.data.db.ChatSessionEntity,
    persona: Persona,
    timeText: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val dark = LocalLiquidIsDark.current
    val pressedBg = if (pressed) {
        Modifier.background(
            if (dark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.035f)
        )
    } else Modifier
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(pressedBg)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PersonaAvatar(persona.avatar, 42.dp)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    session.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    session.lastPreview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (session.unread > 0) {
                    Spacer(Modifier.width(8.dp))
                    UnreadBadge(session.unread)
                }
            }
        }
    }
}

/** 未读红点计数徽章（微信式：error 底 + 反色数字，99+ 封顶）。 */
@Composable
private fun UnreadBadge(count: Int) {
    Text(
        unreadBadgeText(count),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onError,
        modifier = Modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.error)
            .padding(horizontal = 7.dp, vertical = 1.dp)
    )
}
