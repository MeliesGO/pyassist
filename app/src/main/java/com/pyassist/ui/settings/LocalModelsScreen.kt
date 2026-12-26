package com.pyassist.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.ModelManager
import com.pyassist.data.ModelManifest
import com.pyassist.data.ModelQuota
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * 设置子页「本地模型」（小模型舰队军港 M1）：四族模型（TTS/ASR/LLM/VLM）统一下载管理——
 * 每型号一行（体积 + 状态徽标 + 下载/取消/删除/试听），顶部配额用量（6GB LRU），
 * 超配额弹 LRU 候选确认删旧（不自动删）。数据全部走 ModelManager（assets/models.json 清单）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalModelsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val entryPoint = remember { EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java) }
    val modelManager = remember { entryPoint.modelManager() }
    val executionBus = remember { entryPoint.executionBus() }
    val scope = rememberCoroutineScope()

    val manifest = remember { modelManager.manifest() }
    val progress by modelManager.progress.collectAsState()

    // 刷新节拍：回前台/操作后 +1，重算状态与配额（状态本身不是 Flow）
    var tick by remember { mutableIntStateOf(0) }
    var usedBytes by remember { mutableStateOf(modelManager.usedBytes()) }

    // 超配额候选弹窗 / 删除确认 / 一般错误提示
    var needSpace by remember { mutableStateOf<List<ModelManager.EvictionCandidate>?>(null) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }
    var errorHint by remember { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun refresh() {
        tick++
        usedBytes = modelManager.usedBytes()
    }

    /** 试听：internal:local_tts 通道（:py 进程 sherpa 合成 + 播放），extras.text 带试听语。 */
    fun audition() {
        modelManager.markUsed(AUDITION_MODEL_ID)
        scope.launch {
            executionBus.startExecutionWithPath(
                scriptId = 0,
                customScriptPath = "internal:local_tts",
                displayName = "TTS 试听",
                triggerType = "manual",
                extras = mapOf("text" to "你好，我是诺诺")
            )
        }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "本地模型", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // ─── 配额用量 ───
                SettingsGroupHeader("模型区配额（LRU 6GB）")
                SettingsCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "已用 ${formatBytes(usedBytes)} / ${formatBytes(ModelQuota.QUOTA_BYTES)}",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "超出时需先删最久未使用的旧模型",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        LinearProgressIndicator(
                            progress = { (usedBytes.toDouble() / ModelQuota.QUOTA_BYTES).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        )
                    }
                }

                // ─── 按族分组 ───
                val families = manifest.groupBy { it.family }
                FAMILY_LABELS.forEach { (family, label) ->
                    val group = families[family] ?: return@forEach
                    SettingsGroupHeader(label)
                    SettingsCard {
                        group.forEach { entry ->
                            val status = remember(tick, progress) { modelManager.statusOf(entry.id) }
                            val pct = progress[entry.id]
                            ModelRow(
                                entry = entry,
                                status = status,
                                percent = pct,
                                onDownload = {
                                    scope.launch {
                                        when (val r = modelManager.download(entry.id)) {
                                            is ModelManager.DownloadResult.Ok -> refresh()
                                            is ModelManager.DownloadResult.NeedSpace -> {
                                                needSpace = r.candidates
                                                refresh()
                                            }
                                            is ModelManager.DownloadResult.Failed -> errorHint = r.message
                                        }
                                    }
                                },
                                onCancel = { modelManager.cancel(entry.id); refresh() },
                                onDelete = { confirmDeleteId = entry.id },
                                onAudition = { audition() }
                            )
                        }
                    }
                }

                Text(
                    "未接线的型号为舰队规划登记，接线后可下载。语音助手/AI 引擎的模型细节配置仍在「语音助手」「AI 引擎」页。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }

    // ─── 删除确认 ───
    confirmDeleteId?.let { id ->
        val entry = manifest.firstOrNull { it.id == id }
        GlassDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("删除模型") },
            text = { Text("删除「${entry?.display ?: id}」？文件移除后需要重新下载。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteId = null
                    modelManager.delete(id)
                    refresh()
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteId = null }) { Text("取消") } }
        )
    }

    // ─── 超配额：LRU 候选，用户逐个确认删，不自动删 ───
    needSpace?.let { candidates ->
        GlassDialog(
            onDismissRequest = { needSpace = null },
            title = { Text("模型区空间不足") },
            text = {
                Column {
                    Text("已装模型 + 新模型超出 6GB 配额。以下为最久未使用的候选，删除足够空间后再点下载：")
                    candidates.forEach { c ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(c.display, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${formatBytes(c.bytes)} · 最近使用：${formatLastUsed(c.lastUsedAt)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    modelManager.delete(c.id)
                                    usedBytes = modelManager.usedBytes()
                                    needSpace = candidates.filterNot { it.id == c.id }
                                }
                            }) { Text("删除") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { needSpace = null }) { Text("知道了") } }
        )
    }

    // ─── 一般错误（未接线点击下载等） ───
    errorHint?.let { hint ->
        GlassDialog(
            onDismissRequest = { errorHint = null },
            title = { Text("提示") },
            text = { Text(hint) },
            confirmButton = { TextButton(onClick = { errorHint = null }) { Text("知道了") } }
        )
    }
}

/** 模型一行：display + 体积/说明 + 状态徽标 + 尾部操作（下载/取消/删除/试听）。 */
@Composable
private fun ModelRow(
    entry: ModelManifest.ModelEntry,
    status: ModelManager.ModelStatus,
    percent: Int?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onAudition: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.display, style = MaterialTheme.typography.titleSmall)
            Text(
                buildString {
                    if (entry.sizeBytes > 0) append(formatBytes(entry.sizeBytes))
                    if (entry.desc.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(entry.desc)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (status == ModelManager.ModelStatus.DOWNLOADING) {
                LinearProgressIndicator(
                    progress = { ((percent ?: 0).toFloat() / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
            }
        }

        // 状态徽标
        val (badge, badgeColor) = when {
            !entry.wired -> "未接线" to MaterialTheme.colorScheme.onSurfaceVariant
            status == ModelManager.ModelStatus.READY -> "已就绪" to MaterialTheme.colorScheme.primary
            status == ModelManager.ModelStatus.DOWNLOADING ->
                "下载中 %d%%".format(percent ?: 0) to MaterialTheme.colorScheme.primary
            else -> "未下载" to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(
            badge,
            style = MaterialTheme.typography.bodySmall,
            color = badgeColor,
            modifier = Modifier.padding(horizontal = 8.dp)
        )

        // 尾部操作
        if (entry.wired && status == ModelManager.ModelStatus.READY && entry.family == "tts") {
            TextButton(onClick = onAudition) { Text("试听") }
        }
        when {
            !entry.wired -> Unit
            status == ModelManager.ModelStatus.DOWNLOADING -> {
                // voice 族（VoiceModelManager）无取消语义，不显示取消钮
                if (!entry.delegate.startsWith("voice:")) {
                    TextButton(onClick = onCancel) { Text("取消") }
                }
            }
            status == ModelManager.ModelStatus.READY -> TextButton(onClick = onDelete) { Text("删除") }
            else -> TextButton(onClick = onDownload) { Text("下载") }
        }
    }
}

/** 试听目标型号（默认 TTS），试听即视为使用、戳 LRU 时间戳。 */
private const val AUDITION_MODEL_ID = "vits-melo-tts-zh_en"

private val FAMILY_LABELS = listOf(
    "tts" to "语音合成（TTS）",
    "asr" to "语音识别（ASR）",
    "llm" to "本地大模型（LLM）",
    "vlm" to "视觉模型（VLM）"
)

private fun formatBytes(bytes: Long): String =
    if (bytes >= 1L shl 30) "%.1f GB".format(bytes.toDouble() / (1L shl 30))
    else "%.0f MB".format(bytes.toDouble() / (1L shl 20))

private fun formatLastUsed(at: Long): String =
    if (at <= 0L) "从未记录"
    else SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(at))
