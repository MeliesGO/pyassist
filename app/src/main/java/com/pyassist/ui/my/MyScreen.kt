package com.pyassist.ui.my

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.Persona
import com.pyassist.data.PersonaStore
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.ai.PersonaAvatar
import com.pyassist.ui.theme.ContentSectionRow
import com.pyassist.ui.theme.ContentSection
import com.pyassist.ui.theme.ContentSectionDivider
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.theme.topBarScrollProgress
import com.pyassist.ui.settings.SettingsEntryRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「我的」个人中枢页：当前助手人格摘要 + 高频入口（语音/主动行为/算力/本地模型）+ 设备与数据 + 设置入口。
 * 完整设置收进二级页 SettingsScreen（我的 → 设置），本页只做个人主页与快捷直达。
 */
@Composable
fun MyScreen(
    onOpenSettings: () -> Unit,
    onOpenAssistant: () -> Unit,
    onOpenVoiceWake: () -> Unit,
    onOpenBodySettings: () -> Unit,
    onOpenModelRouting: () -> Unit,
    onOpenLocalModels: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenLogs: () -> Unit
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshKey by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val persona by produceState(
        initialValue = PersonaStore.PRESETS.first { it.id == PersonaStore.PRESET_EDITH_ID },
        refreshKey
    ) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                PersonaStore.ensureSeeded(context)
                PersonaStore.current(context)
            }.getOrElse { PersonaStore.PRESETS.first { it.id == PersonaStore.PRESET_EDITH_ID } }
        }
    }
    val voiceSubtitle = remember(refreshKey) { voiceStatus(context) }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "我的",
                scrollProgress = topBarScrollProgress(listState),
                actions = {
                    GlassIconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = "设置",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .bottomBarScrollSink(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                AssistantHeroCard(persona = persona, onClick = onOpenAssistant)
            }

            item { ContentSectionHeader("常用") }
            item {
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    SettingsEntryRow(
                        title = "语音助手",
                        subtitle = voiceSubtitle,
                        icon = Icons.Default.Face,
                        onClick = onOpenVoiceWake
                    )
                    ContentSectionDivider()
                    SettingsEntryRow(
                        title = "主动行为",
                        subtitle = "主动开口时机，以及追求/交情/感官/飞轮开关",
                        icon = Icons.Default.Home,
                        onClick = onOpenBodySettings
                    )
                    ContentSectionDivider()
                    SettingsEntryRow(
                        title = "算力路由",
                        subtitle = "每类任务用云端还是本地、大模型还是小模型",
                        icon = Icons.Default.Share,
                        onClick = onOpenModelRouting
                    )
                    ContentSectionDivider()
                    SettingsEntryRow(
                        title = "本地模型",
                        subtitle = "离线语音与本地大模型的下载、配额与试听",
                        icon = Icons.Default.Build,
                        onClick = onOpenLocalModels
                    )
                }
            }

            item { ContentSectionHeader("设备与数据") }
            item {
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    SettingsEntryRow(
                        title = "设备管理",
                        subtitle = "多设备配对与电脑端联动",
                        icon = Icons.Default.Build,
                        onClick = onOpenDevices
                    )
                    ContentSectionDivider()
                    SettingsEntryRow(
                        title = "备份与恢复",
                        subtitle = "全量备份、自动备份与恢复",
                        icon = Icons.Default.Refresh,
                        onClick = onOpenBackup
                    )
                    ContentSectionDivider()
                    SettingsEntryRow(
                        title = "运行日志",
                        subtitle = "最近执行记录与失败原因",
                        icon = Icons.Default.PlayArrow,
                        onClick = onOpenLogs
                    )
                }
            }

            item { ContentSectionHeader("设置") }
            item {
                ContentSection(modifier = Modifier.fillMaxWidth()) {
                    SettingsEntryRow(
                        title = "全部设置",
                        subtitle = "模型与引擎、助手、连接、安全、数据与外观",
                        icon = Icons.Default.Settings,
                        onClick = onOpenSettings
                    )
                }
            }
        }
    }
}

/** 当前助手人格头区：开放排版行（头像 + 名称 + 一句话人设），点击进入对话。 */
@Composable
private fun AssistantHeroCard(persona: Persona, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        ContentSectionRow(onClick = onClick, contentPadding = PaddingValues(vertical = 10.dp)) {
            PersonaAvatar(persona.avatar, 48.dp)
            Column(modifier = Modifier.weight(1f).padding(start = 14.dp)) {
                Text(
                    "我的助手",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.4.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    persona.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
                Text(
                    persona.tagline.ifBlank { "点击开始对话" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        ContentSectionDivider()
    }
}

private fun voiceStatus(context: Context): String {
    val enabled = VoiceWakeService.isEnabled(context)
    val micGranted = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
    val wakeWord = VoiceWakeService.prefs(context)
        .getString(VoiceWakeService.KEY_WAKE_WORD, VoiceWakeService.DEFAULT_WAKE_WORD)
        ?: VoiceWakeService.DEFAULT_WAKE_WORD
    return when {
        enabled && micGranted -> "已开启，说「$wakeWord」唤醒"
        enabled -> "已开启，但麦克风权限被回收"
        else -> "已关闭，开启后说「$wakeWord」唤醒"
    }
}
