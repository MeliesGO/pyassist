package com.pyassist.ui.tools

import android.widget.Toast
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.db.AppDatabase
import com.pyassist.data.db.WatchlistEntity
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** 状态行时间格式：上次巡查 HH:mm。 */
private val FMT_HHMM = SimpleDateFormat("HH:mm", Locale.US)

/** 命中时间格式：MM-dd HH:mm（跨天可辨）。 */
private val FMT_MDHM = SimpleDateFormat("MM-dd HH:mm", Locale.US)

/** 添加对话框频率分段（30分钟/1小时/3小时/每天 → freqMinutes）。 */
private val FREQ_OPTIONS_MINUTES = listOf(30, 60, 180, 1440)

/** URL 校验：仅接受 http/https 前缀（Worker 端直接打开该页面巡查）。纯函数，单测直调。 */
internal fun isValidWatchUrl(url: String): Boolean {
    val u = url.trim()
    return u.startsWith("http://") || u.startsWith("https://")
}

/** 巡查频率人类可读（状态行前缀用；预设外兜底「每 N 分钟」）。纯函数，单测直调。 */
internal fun freqHuman(freqMinutes: Int): String = when (freqMinutes) {
    30 -> "每 30 分钟"
    60 -> "每小时"
    180 -> "每 3 小时"
    1440 -> "每天"
    else -> "每 $freqMinutes 分钟"
}

/**
 * 「关注列表」页 ViewModel（常驻问答）：Room Flow 直驱列表；新增/启停/删除/立即巡查
 * 全部走 WatchlistDao。
 *
 * ⚠️ 取 DAO 方式：数据契约由并行施工线落地，AppEntryPoint 尚未登记 watchlistDao()
 * （2026-09-25 grep 确认），按契约兜底「用数据库实例拿 DAO」——构造注入 AppDatabase
 * （AppModule 已 @Singleton 提供）调 db.watchlistDao()，无需改 AppEntryPoint。
 */
@HiltViewModel
class WatchlistViewModel @Inject constructor(
    db: AppDatabase
) : ViewModel() {

    private val dao = db.watchlistDao()

    /** 全部关注条目（排序由 DAO 决定）。 */
    val items: StateFlow<List<WatchlistEntity>> = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    fun consumeNotice() { _notice.value = null }

    /** 新增关注（UI 已做校验；这里 trim 落库，默认启用并立即进入首轮巡查：lastCheckAt=0）。 */
    fun add(question: String, url: String, freqMinutes: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.insert(
                WatchlistEntity(
                    id = 0,
                    question = question.trim(),
                    url = url.trim(),
                    freqMinutes = freqMinutes,
                    enabled = true,
                    lastCheckAt = 0L,
                    status = "watching",
                    evidence = "",
                    hitAt = 0L,
                    createdAt = System.currentTimeMillis()
                )
            )
        }
    }

    /** 启停切换（停用的条目 Worker 跳过）。 */
    fun setEnabled(item: WatchlistEntity, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { dao.update(item.copy(enabled = enabled)) }
    }

    /**
     * 立即巡查：不接 Worker（统一周期调度），把该条 lastCheckAt 置 0 让下轮周期拾取，
     * toast 注明「约 15 分钟内执行」。
     */
    fun checkNow(item: WatchlistEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.update(item.copy(lastCheckAt = 0L))
            _notice.value = "已排队，约 15 分钟内巡查"
        }
    }

    fun delete(item: WatchlistEntity) {
        viewModelScope.launch(Dispatchers.IO) { dao.delete(item) }
    }
}

/**
 * 「关注列表」管理页（常驻问答）：把暂时没有答案的问题交给 Worker 定期打开页面巡查，
 * 有了主动在 AI 页告诉你。列表（状态语义色）/启停/删除（确认弹窗）/新增（问题+URL+频率）；
 * hit 条目点按弹 GlassDialog 看证据全文。
 */
@Composable
fun WatchlistScreen(
    onBack: () -> Unit,
    viewModel: WatchlistViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val watches by viewModel.items.collectAsState()
    val notice by viewModel.notice.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<WatchlistEntity?>(null) }
    var evidenceTarget by remember { mutableStateOf<WatchlistEntity?>(null) }

    notice?.let { msg ->
        LaunchedEffect(msg) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeNotice()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "关注列表",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = "添加关注",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // ─── 说明卡 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "把暂时没有答案的问题交给我：定期打开页面看有没有答案，有了主动在 AI 页告诉你",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

            // ─── 空态（图文引导） ───
            if (watches.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 56.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.Star, contentDescription = null,
                            modifier = Modifier.size(44.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        Text("还没有关注的问题", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "如「这双鞋降到 500 以下了吗」",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "点右上角 + 添加",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 关注条目 ───
            items(watches, key = { it.id }) { entity ->
                WatchlistCard(
                    entity = entity,
                    onToggle = { viewModel.setEnabled(entity, it) },
                    onCheckNow = { viewModel.checkNow(entity) },
                    onDelete = { pendingDelete = entity },
                    onShowEvidence = { evidenceTarget = entity }
                )
            }
        }
    }

    // 添加关注对话框（问题多行 + URL 前缀校验 + 频率分段）
    if (showAdd) {
        AddWatchDialog(
            onDismiss = { showAdd = false },
            onAdd = { question, url, freq ->
                viewModel.add(question, url, freq)
                showAdd = false
            }
        )
    }

    // 删除确认
    pendingDelete?.let { target ->
        GlassDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除关注？") },
            text = { Text("「${target.question}」将不再巡查。此操作不可恢复。") },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(target)
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }

    // hit 证据全文（点按 hit 条目弹出）
    evidenceTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { evidenceTarget = null },
            title = { Text(target.question) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(target.evidence ?: "")
                    Spacer(Modifier.height(10.dp))
                    val hitAt = target.hitAt ?: 0L
                    Text(
                        (if (hitAt > 0) "命中于 " + FMT_MDHM.format(Date(hitAt)) + " · " else "") + target.url,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { evidenceTarget = null }) { Text("知道了") }
            }
        )
    }
}

/** 单条关注卡片：问题（2 行截断）/URL（单行淡化）/状态行（语义色）/启停 Switch/立即巡查/删除。 */
@Composable
private fun WatchlistCard(
    entity: WatchlistEntity,
    onToggle: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onDelete: () -> Unit,
    onShowEvidence: () -> Unit
) {
    val isHit = entity.status == "hit"
    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isHit) Modifier.clickable(onClick = onShowEvidence) else Modifier)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entity.question,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        entity.url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(checked = entity.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(4.dp))
            if (isHit) {
                // hit：✓ 已有答案 · 命中时间（success 绿）+ evidence 一句话
                val hitAt = entity.hitAt ?: 0L
                Text(
                    "✓ 已有答案" + if (hitAt > 0) " · 命中 " + FMT_MDHM.format(Date(hitAt)) else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = StatusColors.success
                )
                if (!entity.evidence.isNullOrBlank()) {
                    Text(
                        entity.evidence ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                // watching：每 N 分钟巡查 · 上次 HH:mm（warning 橙=悬而未决；停用淡化）
                val lastCheckAt = entity.lastCheckAt ?: 0L
                Text(
                    "${freqHuman(entity.freqMinutes)}巡查 · 上次 " +
                        if (lastCheckAt > 0) FMT_HHMM.format(Date(lastCheckAt)) else "从未",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (entity.enabled) StatusColors.warning
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!isHit && entity.enabled) {
                    TextButton(onClick = onCheckNow) { Text("立即巡查") }
                }
                TextButton(onClick = onDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** 添加关注对话框：问题（多行）+ URL（http/https 前缀校验，非法给错误文案）+ 频率分段。 */
@Composable
private fun AddWatchDialog(
    onDismiss: () -> Unit,
    onAdd: (question: String, url: String, freqMinutes: Int) -> Unit
) {
    var question by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var freqIndex by remember { mutableStateOf(1) }   // 默认 1 小时
    var questionError by remember { mutableStateOf<String?>(null) }
    var urlError by remember { mutableStateOf<String?>(null) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加关注") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it; questionError = null },
                    label = { Text("问题 *") },
                    placeholder = { Text("如：这双鞋降到 500 以下了吗") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                questionError?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; urlError = null },
                    label = { Text("页面链接 *") },
                    placeholder = { Text("https://…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                urlError?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Text("巡查频率", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                LiquidSegmented(
                    options = listOf("30分钟", "1小时", "3小时", "每天"),
                    selectedIndex = freqIndex,
                    onSelect = { freqIndex = it }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(onClick = {
                val q = question.trim()
                val u = url.trim()
                var ok = true
                if (q.isEmpty()) { questionError = "请输入问题"; ok = false }
                if (!isValidWatchUrl(u)) { urlError = "链接需以 http:// 或 https:// 开头"; ok = false }
                if (ok) onAdd(q, u, FREQ_OPTIONS_MINUTES[freqIndex])
            }) { Text("添加") }
        }
    )
}
