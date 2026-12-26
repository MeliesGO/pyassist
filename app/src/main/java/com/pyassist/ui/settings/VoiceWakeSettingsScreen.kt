package com.pyassist.ui.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.voice.VoiceCommandDispatcher
import com.pyassist.trigger.voice.VoiceModelManager
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

/**
 * 语音助手（声音）页（Step 15 初版 / Step 24 拆分 / 设置体系重构 P2 二合一）：语音链路
 * （唤醒总开关、唤醒词、唤醒引擎、指令识别引擎、唤醒反馈、悬浮弹窗、全链路测试）
 * + 语音合成（TTS 引擎/音色/风格/静音不播报，原 TTS 管理页并入「语音合成」组）。
 * ASR/TTS 模型下载统一收编模型库（军港，pyassist://models 深链跳转），本页不再内置下载。
 * 意图解析（LLM）配置在「大脑（LLM）」页（语音/聊天页/脚本共用）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceWakeSettingsScreen(onBack: () -> Unit, onOpenAiEngine: () -> Unit = {}) {
    val context = LocalContext.current
    val prefs = remember { VoiceWakeService.prefs(context) }
    val dispatcher = remember {
        EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java).voiceDispatcher()
    }

    var enabled by remember { mutableStateOf(VoiceWakeService.isEnabled(context)) }
    var micGranted by remember { mutableStateOf(isMicGranted(context)) }
    var wakeWord by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_WAKE_WORD, VoiceWakeService.DEFAULT_WAKE_WORD) ?: VoiceWakeService.DEFAULT_WAKE_WORD)
    }
    // 指令识别引擎（Step 18）：system=系统在线识别；offline=sherpa paraformer 离线（仅 KWS 唤醒模式下生效）
    var asrEngine by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_ASR_ENGINE, VoiceWakeService.ASR_ENGINE_SYSTEM) ?: VoiceWakeService.ASR_ENGINE_SYSTEM)
    }
    var asrMenuExpanded by remember { mutableStateOf(false) }
    // 离线识别/本地合成模型就绪状态（只读展示；下载统一收编模型库，从模型库返回时经 ON_RESUME 重算）
    var modelTick by remember { mutableIntStateOf(0) }
    val asrModelReady = remember(modelTick) { VoiceModelManager.isReady(context, VoiceModelManager.ASR.id) }
    // 离线识别自检（无声：内置「伊迪丝」音频直接解码）
    var asrSelfTesting by remember { mutableStateOf(false) }
    var asrSelfTestResult by remember { mutableStateOf<String?>(null) }
    // ─── 语音合成（P2 二合一：原 TTS 管理页并入本页「语音合成」组） ───
    var ttsEngine by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_TTS_ENGINE, VoiceWakeService.TTS_ENGINE_MIMO) ?: VoiceWakeService.TTS_ENGINE_MIMO)
    }
    var ttsVoice by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_TTS_VOICE, VoiceWakeService.DEFAULT_TTS_VOICE) ?: VoiceWakeService.DEFAULT_TTS_VOICE)
    }
    var ttsStyle by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_TTS_STYLE, VoiceWakeService.DEFAULT_TTS_STYLE) ?: VoiceWakeService.DEFAULT_TTS_STYLE)
    }
    var ttsVoiceMenuExpanded by remember { mutableStateOf(false) }
    val ttsModelReady = remember(modelTick) { VoiceModelManager.isReady(context, VoiceModelManager.TTS.id) }
    var playSound by remember { mutableStateOf(prefs.getBoolean(VoiceWakeService.KEY_PLAY_SOUND, true)) }
    var vibrate by remember { mutableStateOf(prefs.getBoolean(VoiceWakeService.KEY_VIBRATE, true)) }
    // 唤醒引擎（Step 16）：speech=系统语音识别循环；kws=本地离线唤醒（模型内置 assets）
    var wakeEngine by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_WAKE_ENGINE, VoiceWakeService.WAKE_ENGINE_SPEECH) ?: VoiceWakeService.WAKE_ENGINE_SPEECH)
    }
    var engineMenuExpanded by remember { mutableStateOf(false) }
    // 离线引擎自检（无声：注入内置测试音频验证 模型+关键词+JNI 链路）
    var selfTesting by remember { mutableStateOf(false) }
    var selfTestResult by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // 唤醒悬浮条（仿小爱同学）：需悬浮窗权限
    var overlayEnabled by remember { mutableStateOf(prefs.getBoolean(VoiceWakeService.KEY_OVERLAY_ENABLED, true)) }
    var canOverlay by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(context)) }
    var testCommand by remember { mutableStateOf("现在几点了") }

    val busy by dispatcher.busy.collectAsState()
    val lastResult by dispatcher.lastResult.collectAsState()

    // 麦克风权限永久拒绝（勾选「不再询问」）时的引导对话框
    var showMicPermDialog by remember { mutableStateOf(false) }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
        if (granted) {
            prefs.edit().putBoolean(VoiceWakeService.KEY_ENABLED, true).apply()
            VoiceWakeService.start(context)
            enabled = true
        } else {
            // 被拒且 shouldShowRequestPermissionRationale=false = 永久拒绝：
            // 系统不再弹授权框，弹窗引导去系统设置手动开启
            val activity = context as? android.app.Activity
            if (activity != null &&
                !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
                    activity, Manifest.permission.RECORD_AUDIO
                )
            ) {
                showMicPermDialog = true
            }
        }
    }

    // 从系统设置返回时刷新权限状态（权限可能被回收）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                micGranted = isMicGranted(context)
                canOverlay = android.provider.Settings.canDrawOverlays(context)
                modelTick++   // 模型库下载/删除后回前台，重算就绪状态
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "语音助手",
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
            SettingsCard {
            // 总开关：开启即启动 microphone 前台服务持续监听唤醒词
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("语音唤醒", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            enabled && micGranted -> "已开启，说「$wakeWord」唤醒"
                            !micGranted -> "未授权麦克风权限，点开关去授权"
                            else -> "已关闭"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (enabled && !micGranted) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = enabled && micGranted,
                    onCheckedChange = { checked ->
                        if (checked) {
                            if (!micGranted) {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                prefs.edit().putBoolean(VoiceWakeService.KEY_ENABLED, true).apply()
                                VoiceWakeService.start(context)
                                enabled = true
                            }
                        } else {
                            prefs.edit().putBoolean(VoiceWakeService.KEY_ENABLED, false).apply()
                            VoiceWakeService.stop(context)
                            enabled = false
                        }
                    }
                )
            }

            // AI 引擎入口（P2 二合一后 TTS 已在本页，此入口通往「大脑（LLM）」与记忆/用量 hub 页）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenAiEngine)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("AI 引擎与记忆", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "意图解析（大脑）· 云端用量 · 助手记忆（便签）· 向量记忆库",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }

            SettingsGroupHeader("唤醒")

            SettingsCard {

            // 唤醒词：KWS 离线引擎的关键词来自 assets 固定 keywords.txt（内置「伊迪丝」），
            // 自定义词只作用于系统识别链路——KWS 引擎下字段置灰并说明（SettingField 无 enabled
            // 参数，此处内联同结构实现）
            val wakeWordEditable = wakeEngine != VoiceWakeService.WAKE_ENGINE_KWS
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                OutlinedTextField(
                    value = wakeWord,
                    onValueChange = {
                        wakeWord = it
                        prefs.edit().putString(VoiceWakeService.KEY_WAKE_WORD, it.trim()).apply()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("唤醒词") },
                    singleLine = true,
                    enabled = wakeWordEditable
                )
                Text(
                    if (wakeWordEditable)
                        "默认「伊迪丝」自动兼容谐音误识别（伊迪斯/伊蒂丝/Edith…）；改自定义词后只匹配自定义"
                    else
                        "离线唤醒暂不支持自定义唤醒词，唤醒词为内置「伊迪丝」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }

            // 唤醒引擎（Step 16）：切换后重启服务生效
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("唤醒引擎", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (wakeEngine == VoiceWakeService.WAKE_ENGINE_KWS)
                            "离线唤醒：唤醒前不碰网络，低功耗（推荐）"
                        else
                            "系统识别循环：在线识别，功耗较高",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Box {  // 锚点盒：菜单贴按钮弹出
                TextButton(onClick = { engineMenuExpanded = true }) {
                    Text(if (wakeEngine == VoiceWakeService.WAKE_ENGINE_KWS) "离线唤醒" else "系统识别")
                }
                GlassDropdownMenu(
                    expanded = engineMenuExpanded,
                    onDismissRequest = { engineMenuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("系统识别（在线）") },
                        onClick = {
                            wakeEngine = VoiceWakeService.WAKE_ENGINE_SPEECH
                            prefs.edit().putString(VoiceWakeService.KEY_WAKE_ENGINE, wakeEngine).apply()
                            engineMenuExpanded = false
                            restartVoiceServiceIfEnabled(context, prefs)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("离线唤醒（本地模型）") },
                        onClick = {
                            wakeEngine = VoiceWakeService.WAKE_ENGINE_KWS
                            prefs.edit().putString(VoiceWakeService.KEY_WAKE_ENGINE, wakeEngine).apply()
                            engineMenuExpanded = false
                            restartVoiceServiceIfEnabled(context, prefs)
                        }
                    )
                }
                }
            }

            // 离线引擎自检（无声）：注入内置「伊迪丝」测试音频，验证模型链路
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = {
                        selfTesting = true
                        selfTestResult = null
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val r = com.pyassist.trigger.voice.KwsWakeEngine.selfTest(context)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                selfTestResult = r
                                selfTesting = false
                            }
                        }
                    },
                    enabled = !selfTesting
                ) {
                    Text(if (selfTesting) "自检中…" else "离线唤醒自检")
                }
                Text(
                    selfTestResult ?: "注入内置测试音频验证（不出声）",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selfTestResult?.startsWith("自检通过") == true) MaterialTheme.colorScheme.onSurfaceVariant
                    else if (selfTestResult != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }

            SettingsGroupHeader("识别")

            SettingsCard {

            // 指令识别引擎（Step 18）：offline=sherpa paraformer 离线识别，仅离线唤醒（KWS）模式下生效
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("指令识别引擎", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (asrEngine == VoiceWakeService.ASR_ENGINE_OFFLINE)
                            if (!asrModelReady) "离线识别：模型未下载，先去模型库下载"
                            else if (wakeEngine != VoiceWakeService.WAKE_ENGINE_KWS) "离线识别：需配合「离线唤醒」引擎才生效"
                            else "离线识别：唤醒后指令全程不碰网络"
                        else
                            "系统在线识别：识别准、响应快，需联网",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Box {  // 锚点盒：菜单贴按钮弹出
                TextButton(onClick = { asrMenuExpanded = true }) {
                    Text(if (asrEngine == VoiceWakeService.ASR_ENGINE_OFFLINE) "离线识别" else "系统识别")
                }
                GlassDropdownMenu(
                    expanded = asrMenuExpanded,
                    onDismissRequest = { asrMenuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("系统识别（在线）") },
                        onClick = {
                            asrEngine = VoiceWakeService.ASR_ENGINE_SYSTEM
                            prefs.edit().putString(VoiceWakeService.KEY_ASR_ENGINE, asrEngine).apply()
                            asrMenuExpanded = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("离线识别（本地模型）") },
                        onClick = {
                            asrEngine = VoiceWakeService.ASR_ENGINE_OFFLINE
                            prefs.edit().putString(VoiceWakeService.KEY_ASR_ENGINE, asrEngine).apply()
                            asrMenuExpanded = false
                        }
                    )
                }
                }
            }

            // 离线识别模型（只读状态；下载统一收编模型库军港，不再内置下载）
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("离线识别模型", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (asrModelReady) "中文 · 已就绪" else "中文 · 未下载（选离线识别时需先到模型库下载）",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (asrModelReady) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = { openModelHarbor(context) }) { Text("去模型库") }
            }

            // 离线识别自检（无声）：内置「伊迪丝」音频直接送 paraformer 解码
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = {
                        asrSelfTesting = true
                        asrSelfTestResult = null
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val r = com.pyassist.trigger.voice.OfflineAsrEngine.selfTest(context)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                asrSelfTestResult = r
                                asrSelfTesting = false
                            }
                        }
                    },
                    enabled = !asrSelfTesting && asrModelReady
                ) {
                    Text(if (asrSelfTesting) "自检中…" else "离线识别自检")
                }
                Text(
                    asrSelfTestResult ?: if (asrModelReady) "内置测试音频解码验证（不出声）" else "需先在模型库下载离线识别模型",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (asrSelfTestResult?.startsWith("自检通过") == true) MaterialTheme.colorScheme.onSurfaceVariant
                    else if (asrSelfTestResult != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }

            SettingsGroupHeader("语音合成")

            SettingsCard {

            SelectableOptionRow(
                title = "MiMo 云端",
                subtitle = "音色 / 风格可调，需联网",
                selected = ttsEngine == VoiceWakeService.TTS_ENGINE_MIMO,
                onClick = {
                    ttsEngine = VoiceWakeService.TTS_ENGINE_MIMO
                    prefs.edit().putString(VoiceWakeService.KEY_TTS_ENGINE, ttsEngine).apply()
                }
            )
            SelectableOptionRow(
                title = "本地合成（离线）",
                subtitle = if (ttsModelReady) "完全离线（模型已就绪）"
                else "模型未下载，播报时会回退云端",
                selected = ttsEngine == VoiceWakeService.TTS_ENGINE_LOCAL,
                onClick = {
                    ttsEngine = VoiceWakeService.TTS_ENGINE_LOCAL
                    prefs.edit().putString(VoiceWakeService.KEY_TTS_ENGINE, ttsEngine).apply()
                }
            )

            // 音色/风格是云端 MiMo 专属配置，本地合成引擎用不上
            if (ttsEngine == VoiceWakeService.TTS_ENGINE_MIMO) {
                // 音色下拉（MiMo V2.5 TTS 预置音色）；影响面一句话（全局杠杆规范）
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("播报音色", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "影响：语音播报 · AI 回复朗读 · 无头任务播报",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                    Box {  // 锚点盒：菜单贴按钮弹出
                    TextButton(onClick = { ttsVoiceMenuExpanded = true }) {
                        Text(ttsVoice)
                    }
                    GlassDropdownMenu(
                        expanded = ttsVoiceMenuExpanded,
                        onDismissRequest = { ttsVoiceMenuExpanded = false }
                    ) {
                        VOICES.forEach { v ->
                            DropdownMenuItem(
                                text = { Text(v) },
                                onClick = {
                                    ttsVoice = v
                                    prefs.edit().putString(VoiceWakeService.KEY_TTS_VOICE, v).apply()
                                    ttsVoiceMenuExpanded = false
                                }
                            )
                        }
                    }
                    }
                }

                SettingField(
                    label = "播报风格",
                    value = ttsStyle,
                    onValueChange = {
                        ttsStyle = it
                        prefs.edit().putString(VoiceWakeService.KEY_TTS_STYLE, it).apply()
                    },
                    hint = "如「温柔、平静的语气」「东北话」，留空用默认"
                )
            }

            // P3：静音/震动不播报（语音助手发声前的响铃模式检查）
            var muteOnSilent by remember {
                mutableStateOf(prefs.getBoolean(VoiceWakeService.KEY_MUTE_ON_SILENT, true))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("静音/震动时不播报", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "手机静音或震动模式下，语音助手只出文字不发声（会议/夜间场景）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = muteOnSilent,
                    onCheckedChange = {
                        muteOnSilent = it
                        prefs.edit().putBoolean(VoiceWakeService.KEY_MUTE_ON_SILENT, it).apply()
                    }
                )
            }

            // 本地合成模型（只读状态；下载统一收编模型库军港，不再内置下载）
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("本地合成模型", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (ttsModelReady) "中英双语 · 已就绪" else "中英双语 · 未下载（选本地合成时需先到模型库下载）",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ttsModelReady) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = { openModelHarbor(context) }) { Text("去模型库") }
            }
            }

            SettingsGroupHeader("反馈")

            SettingsCard {

            // 唤醒反馈
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("唤醒反馈", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text("提示音", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = playSound,
                    onCheckedChange = {
                        playSound = it
                        prefs.edit().putBoolean(VoiceWakeService.KEY_PLAY_SOUND, it).apply()
                    }
                )
                Text("震动", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
                Switch(
                    checked = vibrate,
                    onCheckedChange = {
                        vibrate = it
                        prefs.edit().putBoolean(VoiceWakeService.KEY_VIBRATE, it).apply()
                    }
                )
            }

            // 唤醒悬浮条开关（仿小爱同学；需悬浮窗权限，未授权点开关跳系统授权页）
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("唤醒悬浮弹窗", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            overlayEnabled && canOverlay -> "唤醒时在屏幕底部弹出悬浮卡片（类似小爱同学）"
                            !canOverlay -> "未授权悬浮窗权限，点开关去授权"
                            else -> "已关闭，唤醒只有提示音/震动反馈"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (overlayEnabled && !canOverlay) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = overlayEnabled && canOverlay,
                    onCheckedChange = { checked ->
                        if (checked && !canOverlay) {
                            context.startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:${context.packageName}")
                                )
                            )
                        } else {
                            overlayEnabled = checked
                            prefs.edit().putBoolean(VoiceWakeService.KEY_OVERLAY_ENABLED, checked).apply()
                        }
                    }
                )
            }

            // P1：播报/执行中唤醒词打断（KWS 离线唤醒模式生效）
            var interruptWithWake by remember {
                mutableStateOf(prefs.getBoolean(VoiceWakeService.KEY_INTERRUPT_WITH_WAKE, true))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("唤醒词打断", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "播报或执行中说唤醒词（如「伊迪丝」）立即停止当前链路；仅离线 KWS 唤醒模式生效",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = interruptWithWake,
                    onCheckedChange = {
                        interruptWithWake = it
                        prefs.edit().putBoolean(VoiceWakeService.KEY_INTERRUPT_WITH_WAKE, it).apply()
                    }
                )
            }
            }

            SettingsGroupHeader("测试")

            SettingsCard {

            // 全链路测试：模拟一句识别结果，走 指令→LLM 解析→执行→TTS 播报 完整链路
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("全链路测试", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "模拟语音指令走完整链路（不开麦克风）：解析 → 执行 → 播报",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                HelpIconButton(
                    dialogTitle = "语音助手使用说明",
                    dialogText = "唤醒后 8 秒内说下一句即为指令；也可以说「$wakeWord，运行 XX」一句话完成。\n\n" +
                        "意图解析（LLM）配置在「大脑（LLM）」页，语音合成在本页「语音合成」组；离线模型统一下载入口在「模型库」。全离线组合 = 离线唤醒 + 离线识别 + 本地模型服务 + 本地合成。"
                )
            }
            OutlinedTextField(
                value = testCommand,
                onValueChange = { testCommand = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                label = { Text("测试指令") },
                singleLine = true
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = { dispatcher.dispatch(testCommand) },
                    enabled = !busy && testCommand.isNotBlank()
                ) {
                    Text(if (busy) "执行中…" else "发送测试指令")
                }
                Text(
                    lastResult.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }
            }
        }
    }

    // 麦克风权限被永久拒绝（不再询问）后的引导：系统不再弹授权框，需去系统设置手动开启
    if (showMicPermDialog) {
        GlassDialog(
            onDismissRequest = { showMicPermDialog = false },
            title = { Text("麦克风权限") },
            text = { Text("麦克风权限已被拒绝且不再询问，系统不会再弹出授权框。请到系统设置中手动开启麦克风权限后，再回来打开语音唤醒。") },
            confirmButton = {
                TextButton(onClick = {
                    showMicPermDialog = false
                    context.startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${context.packageName}")
                        )
                    )
                }) { Text("去设置开启") }
            },
            dismissButton = {
                TextButton(onClick = { showMicPermDialog = false }) { Text("取消") }
            }
        )
    }
}

private fun isMicGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** 引擎切换后重启语音服务（仅在总开关开着时；stop→start 让新引擎配置生效）。 */
private fun restartVoiceServiceIfEnabled(context: Context, prefs: android.content.SharedPreferences) {
    if (prefs.getBoolean(VoiceWakeService.KEY_ENABLED, false)) {
        VoiceWakeService.stop(context)
        VoiceWakeService.start(context)
    }
}

/**
 * 跳模型库（小模型舰队军港）：pyassist://models 深链——MainActivity singleTop 回到自身
 * onNewIntent，handleDeepLink 设 deepLinkRoute 后由 PyNavHost 导航（FloatingBubbleService
 * 深链拉起容器页的同款先例）。下载入口仅此一处（配额/LRU 统一管）。
 */
private fun openModelHarbor(context: Context) {
    context.startActivity(
        android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("pyassist://models"),
            context,
            com.pyassist.MainActivity::class.java
        )
    )
}

/** MiMo V2.5 TTS 预置音色（与 pyext/mimo_tts.VOICES 对齐）。 */
private val VOICES = listOf("冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe", "Milo", "Dean")
