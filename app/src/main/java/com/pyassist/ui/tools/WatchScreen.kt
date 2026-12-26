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
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import com.pyassist.data.db.WatchEntity
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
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

/** 观察时间格式：MM-dd HH:mm（跨天可辨）。 */
private val FMT_MDHM = SimpleDateFormat("MM-dd HH:mm", Locale.US)

/** 观察资源 URI → 人类可读（未知 kind 原样透出）。纯函数，单测直调。 */
internal fun resourceHuman(uri: String): String {
    val (kind, target) = com.pyassist.trigger.watch.WatchCore.parseResource(uri) ?: return uri
    return when (kind) {
        "device" -> when (target) {
            "battery" -> "设备 · 电量"
            "network" -> "设备 · 网络"
            "screen" -> "设备 · 亮屏"
            else -> "设备 · $target"
        }
        "dspace" -> "数据空间 · $target"
        "file" -> if (target.startsWith("ws/")) "工作区 · " + target.removePrefix("ws/") else "目录 · $target"
        "notify" -> if (target == "all") "通知 · 全部" else "通知 · $target"
        "web" -> "网页 · " + target.take(40)
        "http" -> "接口 · " + target.take(40)
        else -> uri
    }
}

/** 触发语义 → 人类可读。纯函数，单测直调。 */
internal fun semanticHuman(semantic: String): String = when (semantic) {
    "becomes" -> "一旦满足"
    "remains" -> "持续满足"
    "changes" -> "发生变化"
    else -> semantic
}

/** 动作类型 → 人类可读。纯函数，单测直调。 */
internal fun actionHuman(type: String): String = when (type) {
    "notify" -> "通知我"
    "script" -> "跑脚本"
    "workflow" -> "跑工作流"
    else -> type
}

/**
 * 「Watch 观察」页 ViewModel：Room Flow 直驱列表；启停/删除/立即观察走 WatchDao。
 * 创建入口不在本页（v1）——Watch 配置含谓词/语义/动作，主入口是对 AI 说（watch_create 工具），
 * 编辑器形态留后续 Step。增删改后顺手对账 file:// 事件观察器（reload 自带 :py 进程守卫）。
 */
@HiltViewModel
class WatchViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appCtx: android.content.Context,
    db: AppDatabase
) : ViewModel() {

    private val dao = db.watchDao()

    /** 全部观察项（排序由 DAO 决定）。 */
    val items: StateFlow<List<WatchEntity>> = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    fun consumeNotice() { _notice.value = null }

    /** 启停切换（停用后 Worker 跳过，配置与运行态保留）。 */
    fun setEnabled(item: WatchEntity, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.update(item.copy(enabled = enabled))
            com.pyassist.trigger.watch.WatchFileObserver.reload(appCtx)
        }
    }

    /** 立即观察：lastCheckAt 置 0 让下轮周期拾取（Worker 15 分钟一拍）。 */
    fun checkNow(item: WatchEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.update(item.copy(lastCheckAt = 0L))
            _notice.value = "已排队，约 15 分钟内观察"
        }
    }

    fun delete(item: WatchEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.delete(item)
            com.pyassist.trigger.watch.WatchFileObserver.reload(appCtx)
        }
    }
}

/**
 * 「Watch 观察」管理页（运行时原语，docs/Watch运行时原语方案.md）：列表（资源/语义/最近判定）/
 * 启停/立即观察/删除（确认弹窗）/判定详情弹窗。v1 无表单创建——对 AI 说「帮我盯着…」由
 * watch_create 工具落库，本页只管治。
 */
@Composable
fun WatchScreen(
    onBack: () -> Unit,
    viewModel: WatchViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val watches by viewModel.items.collectAsState()
    val notice by viewModel.notice.collectAsState()
    var pendingDelete by remember { mutableStateOf<WatchEntity?>(null) }
    var evidenceTarget by remember { mutableStateOf<WatchEntity?>(null) }

    notice?.let { msg ->
        LaunchedEffect(msg) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeNotice()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(title = "Watch 观察", onBack = onBack)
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
                        "持续盯住一个状态（设备/数据空间），满足条件就按你定的动作执行。对 AI 说「帮我盯着…」即可创建",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

            // ─── 空态 ───
            if (watches.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 56.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.Info, contentDescription = null,
                            modifier = Modifier.size(44.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        Text("还没有在盯的状态", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "如「盯着电量，低于 20% 就提醒我」",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "对 AI 说即可创建",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 观察项 ───
            items(watches, key = { it.id }) { entity ->
                WatchCard(
                    entity = entity,
                    onToggle = { viewModel.setEnabled(entity, it) },
                    onCheckNow = { viewModel.checkNow(entity) },
                    onDelete = { pendingDelete = entity },
                    onShowEvidence = { evidenceTarget = entity }
                )
            }
        }
    }

    // 删除确认（agent 桥面无删除——删除只能人去 UI 做，照 AgentApi 安全边界）
    pendingDelete?.let { target ->
        GlassDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除 Watch？") },
            text = { Text("「${target.name}」将停止观察。此操作不可恢复。") },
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

    // 判定详情（点按卡片弹出：最近判定 + 配置全貌）
    evidenceTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { evidenceTarget = null },
            title = { Text(target.name) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(target.evidence.ifBlank { "暂无判定记录" })
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "${resourceHuman(target.resource)} · 每 ${target.pollMinutes} 分钟观察",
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

/** 单条观察卡片：名称（2 行截断）/资源与语义行/最近判定（语义色）/启停 Switch/立即观察/删除。 */
@Composable
private fun WatchCard(
    entity: WatchEntity,
    onToggle: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onDelete: () -> Unit,
    onShowEvidence: () -> Unit
) {
    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onShowEvidence)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entity.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${resourceHuman(entity.resource)} · ${semanticHuman(semanticOf(entity))}" +
                            " → ${actionHuman(actionOf(entity))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(checked = entity.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(4.dp))
            val lastFired = entity.lastFiredAt > 0
            Text(
                if (lastFired) "✓ 上次命中 " + FMT_MDHM.format(Date(entity.lastFiredAt))
                else "每 ${entity.pollMinutes} 分钟观察 · " +
                    if (entity.lastCheckAt > 0) "上次 " + FMT_MDHM.format(Date(entity.lastCheckAt)) else "从未观察",
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    lastFired -> StatusColors.success
                    entity.enabled -> StatusColors.warning
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (entity.evidence.isNotBlank()) {
                Text(
                    entity.evidence,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (entity.enabled) {
                    TextButton(onClick = onCheckNow) { Text("立即观察") }
                }
                TextButton(onClick = onDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** 从 configJson 提语义（损坏配置兜底 becomes 展示；解析失败不炸卡片）。 */
private fun semanticOf(entity: WatchEntity): String = try {
    org.json.JSONObject(entity.configJson).optString("semantic", "becomes")
} catch (_: Exception) { "becomes" }

/** 从 configJson 提动作类型（损坏配置兜底 notify 展示）。 */
private fun actionOf(entity: WatchEntity): String = try {
    org.json.JSONObject(entity.configJson).optJSONObject("action")?.optString("type", "notify") ?: "notify"
} catch (_: Exception) { "notify" }
