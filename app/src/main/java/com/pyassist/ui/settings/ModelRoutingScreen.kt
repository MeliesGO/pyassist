package com.pyassist.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.LlamaCppCore
import com.pyassist.data.ModelRoutingConfig
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.topBarScrollProgress
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 六档算力光谱（与 pyext/routing.py TIERS 同词）。 */
private val TIERS = listOf("auto" to "自动", "cloud" to "云·大", "local_big" to "本地·大",
    "local_small" to "本地·小", "micro" to "微·头", "rule" to "规则")

private data class FnDef(val key: String, val label: String, val desc: String, val default: String)

/** 功能清单（与 pyext/routing.py DEFAULTS 双端同构——增删必须同步）。 */
private val FUNCTIONS = listOf(
    FnDef("chat_agent", "AI 对话主循环", "工具调用质量硬要求", "cloud"),
    FnDef("codegen", "脚本 / WebApp 生成", "代码质量敏感", "cloud"),
    FnDef("screen_act", "视觉屏幕操作", "实时决策", "cloud"),
    FnDef("proactive_msg", "主动消息撰写", "人格语气质量", "cloud"),
    FnDef("reflection", "每日反思", "夜间批：本地免费", "local_big"),
    FnDef("goal_push", "目标推进", "夜间批：本地免费", "local_big"),
    FnDef("critic", "开口审稿", "高频轻判定", "local_small"),
    FnDef("llm_judge", "触发条件判定", "高频轻判定", "local_small"),
    FnDef("mind_digest", "心智消化", "持续心智批处理", "local_small"),
    FnDef("notify_summary", "通知摘要", "量大质粗", "local_small"),
    FnDef("recall_query", "记忆检索理解", "高频轻任务", "local_small"),
    FnDef("notify_score", "通知重要度打分", "微模型工厂产物", "micro"),
    FnDef("intent_pre_route", "意图预路由", "确定性规则", "rule")
)

private fun tierLabel(tier: String): String = TIERS.firstOrNull { it.first == tier }?.second ?: tier

private fun fmtTime(ts: Long): String =
    if (ts <= 0) "—" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

private fun pct(v: Double?): String = if (v == null) "—" else "${(v * 100).toInt()}%"

@Composable
private fun GroupHeader(text: String) {
    ContentSectionHeader(
        title = text,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}

/**
 * 算力路由控制台（R2 完整版，方案 §五五区块）：
 * ① 引擎与模型状态（llama.cpp 快照 + Forge 模型卡）② 消化质量（mind via 覆盖率/坏批率）
 * ③ 实验账（running/analyzed/adopted = 自我进化账）④ 路由矩阵（档位切换 + 7 天调用/成功率）
 * ⑤ 控制动作（立即夜训）。数据 = RoutingDashboard 快照（四份状态文件 + dspace 埋点聚合）。
 */
@Composable
fun ModelRoutingScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val wsManager = remember { entryPoint.workspaceManager() }
    val llamaManager = remember { entryPoint.llamaCppManager() }
    val executionBus = remember { entryPoint.executionBus() }
    val scope = rememberCoroutineScope()
    val routingFile = remember { File(wsManager.root(), "routing.json") }
    val filesDir = remember { context.filesDir }

    var overrides by remember {
        mutableStateOf(ModelRoutingConfig.parseOverrides(routingFile))
    }
    var snap by remember { mutableStateOf<RoutingDashboard.Snapshot?>(null) }
    var llamaLine by remember { mutableStateOf("探测中…") }
    var tinyLine by remember { mutableStateOf("探测中…") }
    var testLine by remember { mutableStateOf("") }
    val tinyModelFile = remember { File(filesDir, "ubuntu/rootfs/root/models/llm/Qwen3-0.6B-Q8_0.gguf") }
    val tinyDownloaded = remember { tinyModelFile.isFile }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val ok = runCatching {
                java.net.URL("http://127.0.0.1:11436/health").openStream().use { it.read() > 0 }
            }.getOrDefault(false)
            tinyLine = when {
                !tinyDownloaded -> "未下载（设置 → 本地模型 → Qwen3 0.6B）"
                ok -> "运行中 · 11436 · ${System.currentTimeMillis() - t0}ms"
                else -> "已下载 · 服务未运行（首次使用自动拉起）"
            }
        }
    }

    fun testEndpoint(port: Int, label: String) {
        scope.launch {
            testLine = "$label 测试中…"
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val payload = org.json.JSONObject().put("model", "test").put(
                        "messages", org.json.JSONArray().put(org.json.JSONObject()
                            .put("role", "user").put("content", "回复「好」一个字")))
                    val conn = java.net.URL("http://127.0.0.1:$port/v1/chat/completions")
                        .openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 5000; conn.readTimeout = 60000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.write(payload.toString().toByteArray())
                    val body = conn.inputStream.bufferedReader().readText()
                    val ms = System.currentTimeMillis() - t0
                    val content = org.json.JSONObject(body).getJSONArray("choices")
                        .getJSONObject(0).getJSONObject("message").getString("content")
                    "$label 通过 · ${ms}ms · 回复「${content.take(12)}」"
                }.getOrElse { "$label 失败 · ${it.message?.take(60) ?: "连接失败"}" }
            }
            testLine = r
        }
    }

    fun reload() {
        overrides = ModelRoutingConfig.parseOverrides(routingFile)
    }

    LaunchedEffect(Unit) {
        val st = runCatching { llamaManager.status() }.getOrNull()
        snap = RoutingDashboard.snapshot(st, filesDir, routingFile, FUNCTIONS.map { Triple(it.key, it.label, it.default) })
        llamaLine = when (val s = st?.state) {
            LlamaCppCore.LlamaState.RUNNING -> "运行中 · ${st.currentModel?.removeSuffix(".gguf") ?: "?"}${if (st.healthy) " · 健康" else " · 探活失败"}"
            LlamaCppCore.LlamaState.NO_BINARY -> "未安装 llama.cpp"
            LlamaCppCore.LlamaState.NO_MODEL -> "未下载模型"
            else -> "已停止"
        }
    }

    fun writeOverride(fn: FnDef, tier: String) {
        val next = overrides.toMutableMap()
        if (tier == fn.default) next.remove(fn.key) else next[fn.key] = tier
        overrides = next
        runCatching { ModelRoutingConfig.setOverride(context, fn.key, tier, fn.default) }
    }

    val listState = rememberLazyListState()
    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "算力路由",
                onBack = onBack,
                scrollProgress = topBarScrollProgress(listState)
            )
        }
    ) { pad ->
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(pad)) {
            // ─── ① 引擎与模型状态 ───
            item {
                GroupHeader("引擎与模型")
                ContentCard(modifier = Modifier.fillMaxWidth().padding(16.dp, 0.dp, 16.dp, 4.dp)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("本地 LLM（llama.cpp）", style = MaterialTheme.typography.titleSmall)
                        Text(llamaLine, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        if (snap?.models.isNullOrEmpty()) {
                            Text("微模型：暂无（首次夜训后出现）", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            snap?.models?.forEach { m ->
                                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("微·${m.name} v${m.version}", style = MaterialTheme.typography.bodyMedium)
                                    Spacer(Modifier.weight(1f))
                                    Text("F1 ${m.f1} · ${m.nSamples} 样本 · ${fmtTime(m.trainedAt)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        Row {
                            TextButton(onClick = { testEndpoint(11435, "本地·大") }) { Text("测试大档") }
                            TextButton(onClick = { testEndpoint(11436, "本地·小") }) { Text("测试小档") }
                            TextButton(onClick = {
                                val extras = mapOf(
                                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE,
                                    "action" to "forge"
                                )
                                scope.launch {
                                    runCatching {
                                        executionBus.startExecutionWithPath(
                                            0L, "internal:nightops", "夜循环训练批", "NIGHTOPS",
                                            extras, timeoutMs = 600_000
                                        )
                                    }
                                    llamaLine = "夜训已发起（结果看「自主账本」/ 工作区 pymodels）"
                                }
                            }) { Text("立即夜训") }
                        }
                    }
                }
            }
            // ─── ② 消化质量 ───
            item {
                GroupHeader("消化质量（持续心智）")
                val mh = snap?.mind
                ContentCard(modifier = Modifier.fillMaxWidth().padding(16.dp, 0.dp, 16.dp, 4.dp)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        if (mh == null) {
                            Text("尚未运行（今晚 22:00 夜循环首跑）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text("最近消化：${mh.lastVia ?: "—"}", style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.weight(1f))
                                Text("LLM 覆盖率 ${pct(mh.llmCoverage)}", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text("坏批率 ${pct(mh.badRate)}", style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.weight(1f))
                                Text("上次批 ${fmtTime(mh.lastBatch)} · 蒸馏 ${fmtTime(mh.lastDistill)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (mh.attentionTop.isNotEmpty()) {
                                Text("当前关注：${mh.attentionTop.joinToString("；")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            snap?.experiments?.take(0)?.forEach { _ -> } // 占位保持结构
                        }
                    }
                }
            }
            // ─── ③ 实验账（自我进化） ───
            item {
                GroupHeader("实验账（自我进化）")
                val exps = snap?.experiments.orEmpty()
                ContentCard(modifier = Modifier.fillMaxWidth().padding(16.dp, 0.dp, 16.dp, 4.dp)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        if (exps.isEmpty()) {
                            Text("暂无实验（夜间反思可提案；采纳后这里出「进化账」）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            exps.take(6).forEach { e ->
                                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("${e.param}：${e.armA} vs ${e.armB}",
                                            style = MaterialTheme.typography.bodyMedium)
                                        Spacer(Modifier.weight(1f))
                                        Text(e.status, style = MaterialTheme.typography.labelSmall,
                                            color = if (e.status == "adopted") MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(
                                        buildString {
                                            append("信号 a ${e.signalsA} / b ${e.signalsB}")
                                            if (e.status == "running") append(" · 截止 ${fmtTime(e.endsAt)}")
                                            if (e.conclusion.isNotBlank()) append(" · ${e.conclusion}")
                                            if (e.adoptedValue != null) append(" · 已采纳 ${e.adoptedValue}")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // ─── ④ 路由矩阵（档位切换 + 7 天调用/成功率） ───
            item { GroupHeader("路由矩阵（点行循环切档）") }
            items(snap?.fns?.size ?: FUNCTIONS.size) { i ->
                val fn = FUNCTIONS[i]
                val stat = snap?.fns?.getOrNull(i)
                val tier = stat?.tier ?: (overrides[fn.key] ?: fn.default)
                val isOverride = overrides.containsKey(fn.key)
                ContentCard(
                    onClick = {
                        val idx = TIERS.indexOfFirst { it.first == tier }
                        writeOverride(fn, TIERS[(idx + 1).mod(TIERS.size)].first)
                    },
                    modifier = Modifier.fillMaxWidth().padding(16.dp, 6.dp)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(fn.label, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.weight(1f))
                            Text(tierLabel(tier),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isOverride) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            buildString {
                                append(fn.desc)
                                append(" · 7 天调用 ${stat?.calls7d ?: 0}")
                                if (stat?.calls7d ?: 0 > 0) append(" · 成功率 ${pct(stat?.okRate7d)}")
                                stat?.lastTs?.takeIf { it > 0 }?.let { append(" · 最近 ${fmtTime(it)}") }
                                if (isOverride) append(" · 已覆盖（基线 ${tierLabel(fn.default)}）")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            item {
                Text(
                    "埋点与质量数据：工作区 dspace「routing」空间 · pymodels/registry.json · experiments.json。" +
                        "档位即写即生效（Python 下一批消化/打分按新档位走）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp, 8.dp, 20.dp, 20.dp)
                )
            }
        }
    }
}
