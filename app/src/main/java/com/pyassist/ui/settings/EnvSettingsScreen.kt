package com.pyassist.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.api.ShizukuBridge
import com.pyassist.data.ServiceSupervisorCore
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.bottomBarScrollSink
import com.pyassist.ui.tools.ShizukuToolDialog
import com.pyassist.webide.McpClientStore
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay

/**
 * 运行环境聚合页（设置体系重构 P3）：Ubuntu 环境 / 服务管家 / MCP 客户端 / 插件 / Shizuku 的
 * 配置入口归并到此一处（工具页只留功能操作）；每行副标题带实时状态（best-effort，进页加载一次 +
 * 5s 轮询服务/Shizuku 运行态），全部指向既有路由/弹窗，不新增能力页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnvSettingsScreen(
    onBack: () -> Unit,
    onOpenUbuntuEnv: () -> Unit,
    onOpenServices: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenPlugins: () -> Unit
) {
    val context = LocalContext.current
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val env = remember { entryPoint.ubuntuEnvManager() }
    val svc = remember { entryPoint.servicesManager() }
    val pluginStore = remember { entryPoint.pluginStore() }

    var ubuntuReady by remember { mutableStateOf<Boolean?>(null) }
    var runningCount by remember { mutableIntStateOf(-1) }      // -1=未知（Ubuntu 未装/查询失败）
    var mcpSummary by remember { mutableStateOf<String?>(null) }
    var pluginSummary by remember { mutableStateOf<String?>(null) }
    var shizukuState by remember { mutableStateOf(ShizukuBridge.State.NOT_INSTALLED) }
    var shizukuEnabled by remember { mutableStateOf(false) }
    var showShizuku by remember { mutableStateOf(false) }

    // 状态轮询（5s）：服务运行数/Shizuku 状态实时刷新；MCP/插件清单读文件，进页一次即可
    LaunchedEffect(Unit) {
        while (true) {
            ubuntuReady = runCatching { env.isReady() }.getOrDefault(false)
            runningCount = if (ubuntuReady == true) {
                runCatching {
                    svc.listServices().count { it.state == ServiceSupervisorCore.ServiceState.RUNNING }
                }.getOrDefault(-1)
            } else -1
            shizukuState = ShizukuBridge.state(context)
            shizukuEnabled = ShizukuBridge.isEnabled(context)
            delay(5_000)
        }
    }
    LaunchedEffect(Unit) {
        mcpSummary = runCatching {
            val list = McpClientStore.list(context)
            val on = list.count { it.enabled }
            if (list.isEmpty()) "未注册外部服务" else "已注册 ${list.size} 个 · 启用 $on 个"
        }.getOrNull()
        pluginSummary = runCatching {
            val list = pluginStore.list()
            val on = list.count { it.enabled }
            if (list.isEmpty()) "未安装插件" else "已安装 ${list.size} 个 · 启用 $on 个"
        }.getOrNull()
    }

    val scrollState = rememberScrollState()
    Scaffold(
        topBar = {
            LiquidTopBar(title = "运行环境", onBack = onBack, scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(scrollState))
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .bottomBarScrollSink()
                .padding(bottom = com.pyassist.ui.theme.LiquidTabBarClearance)
        ) {
            SettingsContentScope {
                SettingsGroupHeader("Linux 与容器")
                SettingsCard {
                    SettingsEntryRow(
                        title = "Ubuntu 环境",
                        subtitle = when (ubuntuReady) {
                            true -> "已安装就绪 · 终端与 Docker 在「工具 → Ubuntu」"
                            false -> "未安装 · 内置 Linux 环境的一键安装与重置"
                            null -> "检测中…"
                        },
                        icon = Icons.Default.Build,
                        onClick = onOpenUbuntuEnv
                    )
                    SettingsEntryRow(
                        title = "服务管家",
                        subtitle = when {
                            ubuntuReady != true -> "需先安装 Ubuntu 环境"
                            runningCount < 0 -> "常驻服务状态检测失败"
                            runningCount == 0 -> "暂无运行中的常驻服务"
                            else -> "$runningCount 个服务运行中（含自启守护）"
                        },
                        icon = Icons.Default.PlayArrow,
                        onClick = onOpenServices
                    )
                }

                SettingsGroupHeader("扩展连接")
                SettingsCard {
                    SettingsEntryRow(
                        title = "MCP 客户端",
                        subtitle = mcpSummary ?: "外部 MCP 服务清单管理（注册/启停/调用记录）",
                        icon = Icons.Default.Share,
                        onClick = onOpenMcp
                    )
                    SettingsEntryRow(
                        title = "插件",
                        subtitle = pluginSummary ?: "插件的安装、启停与卸载",
                        icon = Icons.Default.Star,
                        onClick = onOpenPlugins
                    )
                    SettingsEntryRow(
                        title = "Shizuku",
                        subtitle = when (shizukuState) {
                            ShizukuBridge.State.NOT_INSTALLED -> "未安装（Shell 级命令执行，可选能力）"
                            ShizukuBridge.State.NOT_RUNNING -> "已安装，服务未启动"
                            ShizukuBridge.State.NOT_AUTHORIZED -> "服务运行中，未授权 PyAssist"
                            ShizukuBridge.State.READY ->
                                if (shizukuEnabled) "● 就绪 · 脚本调用已开启" else "● 就绪 · 脚本调用未开启"
                        },
                        icon = Icons.Default.Lock,
                        onClick = { showShizuku = true }
                    )
                }
                Text(
                    "服务与 Shizuku 状态每 5 秒刷新一次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
    if (showShizuku) ShizukuToolDialog(onDismiss = { showShizuku = false })
}
