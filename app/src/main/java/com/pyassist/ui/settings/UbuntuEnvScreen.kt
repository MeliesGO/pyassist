package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.UbuntuEnvCore
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.common.OutputConsole
import com.pyassist.ui.common.rememberOutputConsoleState
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Ubuntu 环境设置页（2026-09 UX 重组瘦身版）：只保留环境生命周期——状态卡（含工作区挂载点）、
 * 一键安装、重置。功能件（MCP 服务/常用环境/自定义命令/终端）已迁「工具 → Ubuntu」。
 * 安装与重置走 UbuntuEnvManager（Dispatchers.IO），页面只持有 UI 状态。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UbuntuEnvScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val env = remember { entryPoint.ubuntuEnvManager() }

    var ready by remember { mutableStateOf(env.isReady()) }
    var residue by remember { mutableStateOf(env.hasResidue()) }
    var sharedRoot by remember { mutableStateOf(env.sharedMountRoot().absolutePath) }
    var busy by remember { mutableStateOf(false) }
    var stageText by remember { mutableStateOf<String?>(null) }
    var progressPct by remember { mutableIntStateOf(-1) }   // -1 = 不确定进度
    var failReason by remember { mutableStateOf<String?>(null) }
    val console = rememberOutputConsoleState()
    var confirmReset by remember { mutableStateOf(false) }

    fun refresh() {
        ready = env.isReady()
        residue = env.hasResidue()
        sharedRoot = env.sharedMountRoot().absolutePath
    }

    val statusText = when {
        busy -> stageText ?: "处理中…"
        ready -> "就绪（Ubuntu 24.04 aarch64，proot 隔离运行）"
        failReason != null -> "失败：$failReason"
        residue -> "未安装（有残留文件，可点「重置」清理后重装）"
        else -> "未安装"
    }

    fun runBusy(logStart: String, block: suspend () -> Unit) {
        scope.launch {
            busy = true
            failReason = null
            if (logStart.isNotEmpty()) console.append(logStart)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failReason = e.message ?: e.javaClass.simpleName
                console.append("✗ 失败：$failReason")
            } finally {
                busy = false
                stageText = null
                progressPct = -1
                refresh()
            }
        }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "Ubuntu 环境", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // ─── 状态 ───
                SettingsGroupHeader("状态")
                SettingsCard {
                    Text(
                        statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (failReason != null && !busy) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                    // 就绪时展示工作区挂载点（proot 内 /root/shared ↔ 宿主当前工作区根）
                    if (ready && !busy) {
                        Text(
                            "工作区挂载：${UbuntuEnvCore.SHARED_MOUNT_GUEST} → $sharedRoot",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp)
                        )
                    }
                    if (busy) {
                        if (progressPct >= 0) {
                            LinearProgressIndicator(
                                progress = { progressPct / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                            )
                            Text(
                                "$progressPct%",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                    }
                }

                // ─── 生命周期 ───
                SettingsGroupHeader("环境")
                SettingsCard {
                    EnvActionRow(
                        title = "一键安装",
                        subtitle = "proot 已内置 APK · 下载 Ubuntu 24.04 rootfs（约 61MB）→ 解压 → 就绪",
                        enabled = !busy && !ready
                    ) {
                        runBusy("开始安装…") {
                            env.install(
                                onStage = { stageText = it },
                                onProgress = { progressPct = it },
                                onLog = { console.append(it) }
                            )
                            console.append("✓ 安装完成，环境就绪")
                        }
                    }
                    EnvActionRow(
                        title = "重置",
                        subtitle = "删除整个 Ubuntu 环境（rootfs 与运行库）",
                        enabled = !busy && residue
                    ) {
                        confirmReset = true
                    }
                }

                // ─── 输出（安装/重置日志） ───
                SettingsGroupHeader("输出")
                OutputConsole(console.text)
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // ─── 重置确认 ───
    if (confirmReset) {
        GlassDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("重置 Ubuntu 环境？") },
            text = { Text("将删除整个 files/ubuntu 目录（rootfs、运行库与下载缓存），下次使用需重新安装。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    runBusy("正在重置…") {
                        env.reset()
                        console.clear()
                        console.append("✓ 已重置")
                    }
                }) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } }
        )
    }
}

/** 动作行（标题 + 说明，整行可点，禁用时半透明）；Ubuntu 环境页与工具页共用。 */
@Composable
internal fun EnvActionRow(title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}
