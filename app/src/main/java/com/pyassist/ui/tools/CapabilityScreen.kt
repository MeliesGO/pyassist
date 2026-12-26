package com.pyassist.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.data.UpyWorkerManager
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.common.SearchCapsule
import com.pyassist.ui.settings.SettingsCard
import com.pyassist.ui.settings.SettingsContentScope
import com.pyassist.ui.settings.SettingsGroupHeader
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.webide.UbuntuMcpProxy
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/** 能力目录条目（capability.collect() JSON 的页面侧投影；schema 字段目录页不展示）。 */
internal data class CapEntry(
    val id: String,
    val kind: String,
    val name: String,
    val desc: String,
    val hint: String
)

/** internal:capability 输出解析：按行扫描取最后一条 '[' 开头的行（前面可能有 [capability] 降级留痕行）。纯函数，单测直调。 */
internal fun parseCapabilities(text: String): List<CapEntry> {
    val line = text.lines().lastOrNull { it.trimStart().startsWith("[") } ?: return emptyList()
    val arr = runCatching { JSONArray(line.trim()) }.getOrNull() ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        CapEntry(
            id = o.optString("id"),
            kind = o.optString("kind"),
            name = o.optString("name"),
            desc = o.optString("desc"),
            hint = o.optString("invoke_hint")
        )
    }
}

/** 客户端过滤：name+desc 子串（ASCII 忽略大小写；空词=全部）。纯函数，单测直调。 */
internal fun filterCapabilities(entries: List<CapEntry>, query: String): List<CapEntry> {
    val q = query.trim()
    if (q.isEmpty()) return entries
    return entries.filter {
        it.name.contains(q, ignoreCase = true) || it.desc.contains(q, ignoreCase = true)
    }
}

/** kind → 分组标题（展示顺序即列表顺序）。纯函数。UR 层 v2：12 类全目录。 */
internal fun capKindTitle(kind: String): String = when (kind) {
    "builtin_group" -> "内置工具组"
    "builtin_tool" -> "核心常驻工具"
    "mcp_service" -> "MCP 服务"
    "script" -> "暴露脚本"
    "webapp" -> "WebApp"
    "workflow" -> "工作流"
    "panel" -> "面板"
    "trigger" -> "触发器"
    "service" -> "常驻服务"
    "memory_space" -> "记忆空间"
    "device" -> "远程设备"
    "watch" -> "Watch 观察"
    else -> "其他"
}

/** 用户向用法提示（capability 的 invoke_hint 是 agent 技术契约，页面包一层人话）。纯函数。 */
internal fun capUserHint(e: CapEntry): String = when (e.kind) {
    "builtin_group" -> "对 AI 说「用 ${e.name}」即可唤起该组能力"
    "builtin_tool" -> "核心工具：AI 每轮都能直接调用"
    "mcp_service" -> "该服务工具已并入 AI 工具表，直接对 AI 提需求即可"
    "script" -> "对 AI 说「运行 ${e.name}」即可"
    "webapp" -> "深链打开：pyassist://webapp/${e.id.removePrefix("webapp:")}"
    "workflow" -> "对 AI 说「运行工作流 ${e.name}」即可"
    "panel" -> "面板页打开；状态可让 AI 读写"
    "trigger" -> "自动化开关：在自动化页管理"
    "service" -> "常驻服务：在服务管家启停"
    "memory_space" -> "向量记忆空间：AI 可检索/写入"
    "device" -> "远程设备：AI 可查能力并调用"
    "watch" -> "持续观察：在 Watch 页管理，启停可让 AI 代劳"
    else -> e.hint
}

/**
 * 能力目录页（工具页「能力目录」条目）：统一能力注册表（第一波 pyext.capability）的用户侧 UI。
 * 数据：internal:capability 通道 dump（:py 侧 collect，60s TTL）+ UbuntuMcpProxy 托管状态 +
 * UpyWorkerManager worker 状态；顶部搜索客户端过滤，分组展示，单族失败 capability.py 已降级、
 * 本页再兜一层（dump 失败出错误卡+重试）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CapabilityScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<CapEntry>>(emptyList()) }
    var mcpStates by remember { mutableStateOf<Map<String, UbuntuMcpProxy.ServiceState>>(emptyMap()) }
    var workerStatus by remember { mutableStateOf<UpyWorkerManager.WorkerStatus?>(null) }
    // 展开态：组/条目 id 集合（点击行展开完整 desc+hint）
    var expanded by remember { mutableStateOf(setOf<String>()) }

    fun reload() {
        scope.launch {
            loading = true
            loadError = null
            try {
                entries = dumpCapabilities(entryPoint)
                mcpStates = withContext(Dispatchers.IO) {
                    entryPoint.ubuntuMcpProxy().overview()
                        .associate { com.pyassist.webide.UbuntuMcpPresets.registerName(it.service.name) to it.state }
                }
                workerStatus = runCatching { entryPoint.upyWorkerManager().workerStatus() }.getOrNull()
            } catch (t: Throwable) {
                loadError = t.message ?: t.javaClass.simpleName
            } finally {
                loading = false
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    Scaffold(
        topBar = { LiquidTopBar(title = "能力目录", onBack = onBack) }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 搜索框（公共件：常驻搜索胶囊）
            SearchCapsule(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索能力（名称/描述）…"
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            SettingsContentScope {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    // ─── Ubuntu worker 状态行 ───
                    item {
                        SettingsGroupHeader("Ubuntu worker")
                        SettingsCard {
                            val ws = workerStatus
                            Text(
                                when {
                                    ws == null -> "upy worker 状态查询中…"
                                    ws.healthy -> "upy worker 运行中 · 127.0.0.1:8899" +
                                        if (ws.modelInstalled) " · 本地 embedding 模型已装" else ""
                                    ws.modelInstalled -> "upy worker 未运行（首次调用懒起）· 本地 embedding 模型已装"
                                    ws.envReady -> "upy worker 未运行 · 本地 embedding 未装（AI 引擎 → embedding 后端 可一键安装）"
                                    else -> "Ubuntu 环境未安装"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (ws?.healthy == true) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }
                    }

                    // ─── 加载/失败/空态 ───
                    if (loading) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                                Text("能力采集中（最长 90s，MCP 服务多时偏慢）…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    } else if (loadError != null) {
                        item {
                            SettingsCard {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text("采集失败：$loadError", color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = { reload() }) { Text("重试") }
                                }
                            }
                        }
                    } else {
                        val shown = filterCapabilities(entries, query)
                        if (shown.isEmpty()) {
                            item {
                                Box(modifier = Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        if (entries.isEmpty()) "（无能力条目）" else "无匹配能力",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            // ─── 分组展示（kind 展示顺序固定） ───
                            listOf("builtin_group", "builtin_tool", "mcp_service", "script", "webapp",
                                "workflow", "panel", "trigger", "service", "memory_space", "device", "watch").forEach { kind ->
                                val group = shown.filter { it.kind == kind }
                                if (group.isNotEmpty()) {
                                    item { SettingsGroupHeader("${capKindTitle(kind)}（${group.size}）") }
                                    group.forEach { e ->
                                        item(key = e.id) {
                                            CapRow(
                                                entry = e,
                                                mcpState = mcpStates[e.name],
                                                expanded = e.id in expanded,
                                                onToggle = {
                                                    expanded = if (e.id in expanded) expanded - e.id else expanded + e.id
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

/** 单条能力行：名称 + desc（截断两行，点击展开全文+用法提示+技术 hint）；MCP 行尾叠托管状态。 */
@Composable
private fun CapRow(
    entry: CapEntry,
    mcpState: UbuntuMcpProxy.ServiceState?,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    SettingsCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    entry.desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (expanded) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        capUserHint(entry),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (entry.hint.isNotBlank() && entry.hint != capUserHint(entry)) {
                        Text(
                            "技术契约：${entry.hint}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (mcpState != null) {
                Text(
                    when (mcpState) {
                        UbuntuMcpProxy.ServiceState.RUNNING -> "运行中"
                        UbuntuMcpProxy.ServiceState.DEAD -> "已停止"
                        UbuntuMcpProxy.ServiceState.INSTALLED -> "已安装"
                        UbuntuMcpProxy.ServiceState.NOT_INSTALLED -> "未安装"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (mcpState == UbuntuMcpProxy.ServiceState.RUNNING)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }
}

/** internal:capability 通道拉取（照「重建语义索引」模式：起执行 → 收输出 → 等终态；90s 预算）。 */
private suspend fun dumpCapabilities(entryPoint: AppEntryPoint): List<CapEntry> = coroutineScope {
    val bus = entryPoint.executionBus()
    val sb = StringBuilder()
    val logId = withContext(Dispatchers.IO) {
        bus.startExecutionWithPath(-5L, "internal:capability", "能力目录采集", "manual", timeoutMs = 90_000)
    }
    val collector = launch {
        bus.outputEvents.collect { ev -> if (ev.logId == logId) sb.append(ev.text) }
    }
    try {
        withTimeoutOrNull(90_000) { bus.statusEvents.first { it.logId == logId } }
            ?: throw RuntimeException("采集超时（90s）")
    } finally {
        collector.cancel()
    }
    parseCapabilities(sb.toString())
}
