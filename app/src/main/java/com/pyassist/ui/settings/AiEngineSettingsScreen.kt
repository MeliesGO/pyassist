package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.FlowRow
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.EmbeddingBackendStore
import com.pyassist.data.EmbeddingConfigStore
import com.pyassist.data.OpenAiProfileStore
import com.pyassist.trigger.voice.VoiceModelManager
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 引擎与记忆 hub（设置体系重构 P2：记忆与知识合一重排）：
 * 「大脑（LLM）」入口（意图解析引擎 + API Key + 云端用量）·「声音」入口（语音助手/语音合成）·
 * 「向量记忆库」组（Agent 主记忆入口 + 语义搜索开关/语义搜索引擎/重建语义索引）·
 * 「助手记忆（便签）」组 + 每日反思。配置同时服务语音助手 / AI 聊天页 / 脚本，与唤醒链路无关。
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AiEngineSettingsScreen(
    onBack: () -> Unit,
    onOpenLlm: () -> Unit,
    onOpenApiKeys: () -> Unit,
    onOpenTts: () -> Unit,
    onOpenVectorMemory: () -> Unit = {}
) {
    val context = LocalContext.current
    val prefs = remember { VoiceWakeService.prefs(context) }

    // 各入口的实时状态摘要：子页修改后返回会重建组合，直接在组合期读 prefs 即为最新值
    val llmProvider = VoiceWakeService.llmProvider(prefs)
    val ollamaModel = prefs.getString(VoiceWakeService.KEY_OLLAMA_MODEL, VoiceWakeService.DEFAULT_OLLAMA_MODEL) ?: VoiceWakeService.DEFAULT_OLLAMA_MODEL
    val activeOpenAi = OpenAiProfileStore.activeProfile(prefs)
    val llmTimeoutSec = VoiceWakeService.llmTimeoutSec(prefs)
    val visionModel = prefs.getString(VoiceWakeService.KEY_VISION_MODEL, "") ?: ""
    val configuredKeyCount = API_KEY_SPECS.count { !(prefs.getString(it.prefKey, "") ?: "").isBlank() } +
        OpenAiProfileStore.load(prefs).count { it.apiKey.isNotBlank() }
    val voiceWakeEnabled = VoiceWakeService.isEnabled(context)
    val ttsEngine = prefs.getString(VoiceWakeService.KEY_TTS_ENGINE, VoiceWakeService.TTS_ENGINE_MIMO) ?: VoiceWakeService.TTS_ENGINE_MIMO
    val ttsVoice = prefs.getString(VoiceWakeService.KEY_TTS_VOICE, VoiceWakeService.DEFAULT_TTS_VOICE) ?: VoiceWakeService.DEFAULT_TTS_VOICE
    val ttsModelReady = VoiceModelManager.isReady(context, VoiceModelManager.TTS.id)
    // 云端用量统计版本号 + 清零确认（危险五件套：不可回滚，确认后才执行）
    var usageVersion by remember { mutableIntStateOf(0) }
    var showClearUsageConfirm by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "AI 引擎与记忆",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
            // ─── 大脑（LLM）：意图解析引擎 / API Key / 云端用量 ───
            SettingsGroupHeader("大脑（LLM）")

            SettingsCard {
            // 调研缺口 9：OpenAI 分支入口副标题 = 激活平台 + 超时 + 视觉模型 摘要
            SettingsEntryRow(
                title = "意图解析引擎",
                subtitle = when (llmProvider) {
                    VoiceWakeService.LLM_PROVIDER_OLLAMA ->
                        "本地模型服务 · $ollamaModel · 超时 ${llmTimeoutSec} 秒"
                    else ->
                        if (activeOpenAi == null)
                            "OpenAI 兼容 · 未配置平台（默认走内置 MiMo 端点）· 超时 ${llmTimeoutSec} 秒"
                        else "OpenAI 兼容 · ${activeOpenAi.name} · ${activeOpenAi.model.ifBlank { "未配置模型" }}" +
                            " · 超时 ${llmTimeoutSec} 秒 · 视觉模型 ${visionModel.ifBlank { "未配置" }}"
                },
                icon = Icons.Default.Star,
                onClick = onOpenLlm
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            SettingsEntryRow(
                title = "API Key",
                subtitle = "已配置 $configuredKeyCount 个（MiMo + OpenAI 各平台）· 掩码展示 / 复制 / 编辑 / 清除",
                icon = Icons.Default.Lock,
                onClick = onOpenApiKeys
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

            // P3：云端大模型用量统计（ai_usage.jsonl，意图解析+代码生成共用）+ P2-6 聊天反馈赞踩闭环
            val usageSummary = remember(usageVersion) {
                val usageText = try {
                    val f = java.io.File(context.filesDir, "ai_usage.jsonl")
                    if (!f.exists()) "暂无记录（首次云端调用后自动统计）" else {
                        var calls = 0; var prompt = 0L; var completion = 0L
                        f.readLines().forEach { line ->
                            try {
                                val o = org.json.JSONObject(line)
                                calls++
                                prompt += o.optLong("prompt")
                                completion += o.optLong("completion")
                            } catch (_: Exception) {
                            }
                        }
                        "累计 $calls 次调用 · 输入 $prompt tokens · 输出 $completion tokens"
                    }
                } catch (_: Exception) {
                    "暂无记录（首次云端调用后自动统计）"
                }
                // 聊天页 👍/👎 反馈汇总（ai_feedback.jsonl；有数据才追加一行）
                val feedbackText = try {
                    val f = java.io.File(context.filesDir, "ai_feedback.jsonl")
                    if (!f.exists()) null else {
                        var up = 0; var down = 0
                        f.readLines().forEach { line ->
                            try {
                                when (org.json.JSONObject(line).optInt("vote")) {
                                    1 -> up++
                                    -1 -> down++
                                }
                            } catch (_: Exception) {
                            }
                        }
                        if (up + down == 0) null else "聊天反馈：有帮助 $up · 无帮助 $down"
                    }
                } catch (_: Exception) {
                    null
                }
                usageText + (feedbackText?.let { "\n$it" } ?: "")
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("云端用量统计", style = MaterialTheme.typography.titleMedium)
                    Text(
                        usageSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                // 五件套：清零不可回滚，先弹确认对话框
                TextButton(onClick = { showClearUsageConfirm = true }) { Text("清零") }
            }
            }

            // ─── 声音：语音助手（唤醒/识别）+ 语音合成 ───
            SettingsGroupHeader("声音")

            SettingsCard {
            SettingsEntryRow(
                title = "语音助手（语音合成在内）",
                subtitle = "语音唤醒${if (voiceWakeEnabled) "已开启" else "已关闭"} · " + if (ttsEngine == VoiceWakeService.TTS_ENGINE_LOCAL) {
                    if (ttsModelReady) "本地合成 · 模型已就绪（完全离线）" else "本地合成 · 模型未下载，播报回退云端"
                } else "云端 MiMo · 音色 $ttsVoice",
                icon = Icons.Default.PlayArrow,
                onClick = onOpenTts
            )
            }

            // ─── 向量记忆库：Agent 主记忆入口 + 语义搜索核心开关（详细页仍 VectorMemoryScreen） ───
            // P4：云端语义模型配置 + 语义库重建。配置文件 filesDir/embedding_config.json
            // （:py 侧 pyext/embedder 直读；开启后 webapp:/shared: 空间走语义库，agent/script: 永远本地哈希）
            var embCfg by remember { mutableStateOf(EmbeddingConfigStore.load(context)) }
            var showEmbDialog by remember { mutableStateOf(false) }
            val embScope = rememberCoroutineScope()
            var embTesting by remember { mutableStateOf(false) }
            var embTestResult by remember { mutableStateOf<String?>(null) }
            var rebuildRunning by remember { mutableStateOf(false) }
            var rebuildText by remember { mutableStateOf<String?>(null) }
            // 语义搜索引擎路由键（pyext.store embedding_backend；local=Ubuntu upy worker 的 bge-small-zh，离线免费）
            var embBackend by remember { mutableStateOf(EmbeddingBackendStore.load(context)) }
            var showBackendDialog by remember { mutableStateOf(false) }
            SettingsGroupHeader("向量记忆库")

            SettingsCard {
            // 向量记忆库 = agent 的主记忆（长期语义记忆，跨会话跨 AI 共享，MCP 也读写它）；
            // 与下方「助手记忆（便签）」两套独立存储
            SettingsEntryRow(
                title = "向量记忆库（Agent 主记忆）",
                subtitle = "查看 / 检索 / 清理 · 引擎与空间配额 · 记忆蒸馏（与助手便签独立）",
                icon = Icons.Default.Star,
                onClick = onOpenVectorMemory
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            // 语义搜索开关（云端语义模型配置）
            SettingsEntryRow(
                title = "云端语义模型",
                subtitle = if (embCfg.enabled && embCfg.valid)
                    "已启用 · ${embCfg.model} · ${embCfg.dims} 维（共享空间走语义库）"
                else if (embCfg.enabled) "已启用但配置不完整（缺端点/模型）"
                else "未启用 · 全部空间用内置本地向量（离线可用）",
                icon = Icons.Default.Star,
                onClick = { showEmbDialog = true }
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            SettingsEntryRow(
                title = "语义搜索引擎",
                subtitle = when (embBackend) {
                    EmbeddingBackendStore.LOCAL -> "本地 · bge-small-zh（离线免费 · 512 维）"
                    EmbeddingBackendStore.CLOUD -> "云端 · OpenAI 兼容端点（上方配置）"
                    else -> "自动 · 本地可用就本地，失败回落云端"
                },
                icon = Icons.Default.Build,
                onClick = { showBackendDialog = true }
            )
            if (embCfg.enabled && embCfg.valid) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !rebuildRunning) {
                            rebuildRunning = true
                            rebuildText = "重建中…（存量共享空间条目重新嵌入，可能需要几分钟）"
                            embScope.launch {
                                val sb = StringBuilder()
                                try {
                                    val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                                        context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
                                    )
                                    // P1：重建前轻量快照（仅向量库 + db）——维度不兼容清空分支的最后保险；
                                    // 失败不阻断重建（快照本身尽力而为）
                                    val snap = withContext(Dispatchers.IO) {
                                        runCatching {
                                            ep.fullBackupHelper().createBackup(
                                                com.pyassist.data.BackupPurpose.PRE_VDB_REBUILD,
                                                includeWorkspace = false
                                            )
                                        }.getOrNull()
                                    }
                                    sb.append(
                                        when (snap) {
                                            is com.pyassist.data.ExportResult.Success ->
                                                "[快照] 重建前已自动备份，出问题可恢复\n"
                                            is com.pyassist.data.ExportResult.NoPermission ->
                                                "[快照] 未授权「所有文件访问」，跳过快照\n"
                                            else -> "[快照] 快照失败（继续重建）：${(snap as? com.pyassist.data.ExportResult.Error)?.msg ?: "已取消"}\n"
                                        }
                                    )
                                    val bus = ep.executionBus()
                                    val logId = withContext(Dispatchers.IO) {
                                        bus.startExecutionWithPath(
                                            -3L, "internal:vdbrebuild", "语义索引重建", "manual",
                                            timeoutMs = 600_000
                                        )
                                    }
                                    val collector = launch {
                                        bus.outputEvents.collect { ev -> if (ev.logId == logId) sb.append(ev.text) }
                                    }
                                    kotlinx.coroutines.withTimeoutOrNull(600_000) {
                                        bus.statusEvents.first { it.logId == logId }
                                    }
                                    collector.cancel()
                                    rebuildText = sb.toString().ifBlank { "（无输出，可查看运行日志）" }
                                } catch (t: Throwable) {
                                    rebuildText = "重建失败：${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    rebuildRunning = false
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("重建语义索引", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "把存量共享空间条目全部迁到当前默认引擎重新嵌入（源库副本保留，可回退；逐空间重建见向量记忆页）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        if (rebuildRunning) "运行中…" else "开始",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            }

            if (showBackendDialog) {
                var sel by remember { mutableStateOf(embBackend) }
                val workerMgr = remember {
                    dagger.hilt.android.EntryPointAccessors.fromApplication(
                        context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
                    ).upyWorkerManager()
                }
                var wsStatus by remember { mutableStateOf<com.pyassist.data.UpyWorkerManager.WorkerStatus?>(null) }
                var installRunning by remember { mutableStateOf(false) }
                var installStage by remember { mutableStateOf("") }
                var installPct by remember { mutableIntStateOf(-1) }
                var installLog by remember { mutableStateOf("") }
                LaunchedEffect(Unit) { wsStatus = workerMgr.workerStatus() }
                GlassDialog(
                    onDismissRequest = { if (!installRunning) showBackendDialog = false },
                    title = { Text("语义搜索引擎") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            listOf(
                                EmbeddingBackendStore.AUTO to "自动 · 本地可用就本地，失败回落云端",
                                EmbeddingBackendStore.LOCAL to "本地 · bge-small-zh（离线免费，512 维）",
                                EmbeddingBackendStore.CLOUD to "云端 · OpenAI 兼容端点"
                            ).forEach { (v, label) ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !installRunning) { sel = v }
                                ) {
                                    RadioButton(selected = sel == v, onClick = { if (!installRunning) sel = v })
                                    Text(label, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            if (sel == EmbeddingBackendStore.LOCAL) {
                                val st = wsStatus
                                Text(
                                    when {
                                        st == null -> "本地环境状态查询中…"
                                        !st.envReady -> "Linux 运行环境未安装（先去设置页「Linux 运行环境」一键安装）"
                                        st.modelInstalled && st.healthy -> "模型已就绪 · 服务运行中"
                                        st.modelInstalled -> "模型已就绪 · 服务未运行（首次使用自动启动）"
                                        else -> "本地模型未安装"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                                if ((st != null && st.envReady && !st.modelInstalled) || installRunning) {
                                    TextButton(
                                        enabled = !installRunning,
                                        onClick = {
                                            installRunning = true
                                            installLog = ""
                                            installStage = ""
                                            embScope.launch {
                                                val ok = workerMgr.installModel(
                                                    onStage = { installStage = it },
                                                    onProgress = { installPct = it },
                                                    onLog = { installLog += it + "\n" }
                                                )
                                                installStage = if (ok) "本地语义模型已就绪" else "安装失败（见日志）"
                                                wsStatus = workerMgr.workerStatus()
                                                installRunning = false
                                            }
                                        }
                                    ) { Text(if (installRunning) "安装中…" else "一键安装本地语义模型（约 95MB）") }
                                }
                                if (installRunning || installLog.isNotBlank()) {
                                    Text(
                                        (listOf(installStage + if (installPct >= 0) " $installPct%" else "") +
                                            installLog.trim().lines().takeLast(8)).joinToString("\n"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                            }
                            Text(
                                "本地模式在 Linux 运行环境内常驻（bge-small-zh，模型常驻内存，App 冷启动不自动起、首次调用自动启动）。切换默认引擎只影响新建空间——已有空间记住创建时的后端绑定（向量记忆页可逐空间查看/重建），老空间免重建。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(enabled = !installRunning, onClick = { showBackendDialog = false }) { Text("取消") }
                    },
                    confirmButton = {
                        TextButton(enabled = !installRunning, onClick = {
                            EmbeddingBackendStore.save(context, sel)
                            embBackend = EmbeddingBackendStore.load(context)
                            showBackendDialog = false
                        }) { Text("保存") }
                    }
                )
            }

            if (showEmbDialog) {
                var url by remember { mutableStateOf(embCfg.url) }
                var key by remember { mutableStateOf(embCfg.key) }
                var model by remember { mutableStateOf(embCfg.model) }
                var dims by remember { mutableStateOf(embCfg.dims.toString()) }
                var enabled by remember { mutableStateOf(embCfg.enabled) }
                GlassDialog(
                    onDismissRequest = { showEmbDialog = false },
                    title = { Text("云端语义模型") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("启用云端语义模型", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = enabled, onCheckedChange = { enabled = it })
                            }
                            OutlinedTextField(
                                value = url, onValueChange = { url = it },
                                label = { Text("端点 Base URL（如 https://dashscope.aliyuncs.com/compatible-mode/v1）") },
                                singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            )
                            OutlinedTextField(
                                value = key, onValueChange = { key = it },
                                label = { Text("API Key") },
                                singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            )
                            OutlinedTextField(
                                value = model, onValueChange = { model = it },
                                label = { Text("模型（如 text-embedding-v4 / embedding-3）") },
                                singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            )
                            OutlinedTextField(
                                value = dims, onValueChange = { dims = it.filter(Char::isDigit) },
                                label = { Text("模型维度") },
                                supportingText = { Text("点「测试连接」自动识别，一般不用改") },
                                singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            )
                            Row(
                                modifier = Modifier.padding(top = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    enabled = !embTesting,
                                    onClick = {
                                        embTesting = true
                                        embTestResult = null
                                        embScope.launch {
                                            val r = EmbeddingConfigStore.testConnection(
                                                EmbeddingConfigStore.Config(true, url.trim(), key, model.trim(), dims.toIntOrNull() ?: 1024)
                                            )
                                            embTestResult = r.map { "连接成功 · 实际维度 $it" }
                                                .getOrElse { "失败：${it.message ?: it.javaClass.simpleName}" }
                                            embTesting = false
                                        }
                                    }
                                ) { Text(if (embTesting) "测试中…" else "测试连接") }
                                embTestResult?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (it.startsWith("连接成功")) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            }
                            Text(
                                "开启后新写入的语义向量走该端点；断网时写入自动回退内置本地向量存主库（点「重建语义索引」可重新嵌入搬入）。测试显示的实际维度与填写不符时以实际为准并修改。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showEmbDialog = false }) { Text("取消") }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val cfg = EmbeddingConfigStore.Config(
                                enabled, url.trim(), key, model.trim(), dims.toIntOrNull() ?: 1024
                            )
                            EmbeddingConfigStore.save(context, cfg)
                            embCfg = EmbeddingConfigStore.load(context)
                            showEmbDialog = false
                        }) { Text("保存") }
                    }
                )
            }

            rebuildText?.let {
                GlassDialog(
                    onDismissRequest = { if (!rebuildRunning) rebuildText = null },
                    title = { Text("语义索引重建") },
                    text = {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.verticalScroll(rememberScrollState()))
                    },
                    confirmButton = {
                        TextButton(enabled = !rebuildRunning, onClick = { rebuildText = null }) { Text("关闭") }
                    }
                )
            }

            // 云端用量清零确认（危险五件套：不可回滚，确认后才执行）
            if (showClearUsageConfirm) {
                GlassDialog(
                    onDismissRequest = { showClearUsageConfirm = false },
                    title = { Text("清零云端用量？") },
                    text = { Text("将删除累计调用与 token 统计、聊天反馈赞踩记录，清零后不可恢复。确定清零吗？") },
                    confirmButton = {
                        TextButton(onClick = {
                            java.io.File(context.filesDir, "ai_usage.jsonl").delete()
                            java.io.File(context.filesDir, "ai_feedback.jsonl").delete()
                            usageVersion++
                            showClearUsageConfirm = false
                        }) { Text("清零", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showClearUsageConfirm = false }) { Text("取消") }
                    }
                )
            }

            // ─── 助手记忆（便签）：语音助手 remember/forget 语意的存储落点（与向量记忆库独立） ───
            SettingsGroupHeader("助手记忆（便签）")

            SettingsCard {

            // P1：长期记忆管理（remember/forget 语意的存储落点）
            val dispatcher = remember {
                dagger.hilt.android.EntryPointAccessors.fromApplication(
                    context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
                ).voiceDispatcher()
            }
            var memoryVersion by remember { mutableIntStateOf(0) }
            val memoryList = remember(memoryVersion) { dispatcher.loadMemory() }
            var showMemoryDialog by remember { mutableStateOf(false) }
            var showClearMemoryConfirm by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("助手记忆", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (memoryList.isEmpty()) "还没有记忆；对助手说「记住…」即可写入"
                        else "${memoryList.size} 条记忆（说「忘掉 XX」可删）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (memoryList.isNotEmpty()) {
                    // 一键直清不可恢复，先弹确认对话框
                    TextButton(onClick = { showClearMemoryConfirm = true }) {
                        Text("清空", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = { showMemoryDialog = true }, enabled = memoryList.isNotEmpty()) {
                    Text("查看")
                }
            }
            if (showMemoryDialog) {
                com.pyassist.ui.theme.GlassDialog(
                    onDismissRequest = { showMemoryDialog = false },
                    title = { Text("助手记忆（${memoryList.size}）") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            memoryList.forEach { m ->
                                Text(
                                    "· $m",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showMemoryDialog = false }) { Text("关闭") }
                    }
                )
            }
            // 清空记忆二次确认：清空不可恢复，确认后才执行
            if (showClearMemoryConfirm) {
                GlassDialog(
                    onDismissRequest = { showClearMemoryConfirm = false },
                    title = { Text("清空助手记忆") },
                    text = { Text("将删除全部 ${memoryList.size} 条助手记忆，清空后不可恢复。确定清空吗？") },
                    confirmButton = {
                        TextButton(onClick = {
                            dispatcher.clearMemory()
                            memoryVersion++
                            showClearMemoryConfirm = false
                        }) { Text("清空", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showClearMemoryConfirm = false }) { Text("取消") }
                    }
                )
            }
            }

            // ─── A+B Phase 3：每日反思（静默 agent → 自愈/建议收件箱），原位保留 ───
            val reflect = com.pyassist.trigger.reflect.ReflectionScheduler
            var reflectEnabled by remember { mutableStateOf(reflect.isEnabled(context)) }
            var reflectHour by remember { mutableIntStateOf(reflect.prefs(context).getInt("hour", 21)) }
            var showHourPicker by remember { mutableStateOf(false) }
            SettingsCard {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("每日反思", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (reflectEnabled)
                            "每天 %02d:00 静默体检：修失败脚本、提炼通知规律、提交建议收件箱".format(reflectHour)
                        else "已关闭；可在聊天页随时手动发起反思",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = reflectEnabled,
                    onCheckedChange = { on ->
                        reflectEnabled = on
                        reflect.setEnabled(context, on)
                    }
                )
            }
            if (reflectEnabled) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showHourPicker = true }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("反思时刻", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(
                        "%02d:00".format(reflectHour),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            if (showHourPicker) {
                GlassDialog(
                    onDismissRequest = { showHourPicker = false },
                    title = { Text("选择反思时刻") },
                    text = {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            (0..23).forEach { h ->
                                FilterChip(
                                    selected = h == reflectHour,
                                    onClick = {
                                        reflectHour = h
                                        reflect.prefs(context).edit().putInt("hour", h).apply()
                                        reflect.schedule(context)
                                        showHourPicker = false
                                    },
                                    label = { Text("%02d".format(h)) }
                                )
                            }
                        }
                    },
                    confirmButton = { TextButton(onClick = { showHourPicker = false }) { Text("关闭") } }
                )
            }
            }
        }
    }
    }
}
