package com.pyassist.ui.tools

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import com.pyassist.data.PluginCore
import com.pyassist.data.PluginStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.settings.HelpIconButton
import com.pyassist.ui.settings.SettingsCard
import com.pyassist.ui.settings.SettingsContentScope
import com.pyassist.ui.settings.SettingsGroupHeader
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 插件管理页（P2，docs/插件化运行时施工方案.md §P2）：
 * 插件列表（icon/id/version/六面徽标/启停）+ 安装（.pypack 导入 / 手建目录指引）+
 * 详情（六面清单 + 权限清单）+ 升级/停用/卸载。
 * 六面登记与生命周期归 PluginStore；本页只做展示与动作编排。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginsScreen(onBack: () -> Unit, onOpenWebApp: (String) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pluginStore = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
            .pluginStore()
    }
    var items by remember { mutableStateOf(emptyList<PluginStore.PluginInfo>()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<PluginStore.PluginInfo?>(null) }
    var confirmUninstall by remember { mutableStateOf<PluginStore.PluginInfo?>(null) }

    suspend fun refresh() {
        items = withContext(Dispatchers.IO) { pluginStore.list() }
    }
    LaunchedEffect(Unit) { refresh() }

    // 导入 .pypack（P3 完整链路：解包到临时目录 → 权限确认 → install）
    val packLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            message = null
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = java.io.File(context.cacheDir, "plugin_import_${System.currentTimeMillis()}")
                    tmp.mkdirs()
                    val zip = java.io.File(tmp, "in.pypack")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        zip.outputStream().use { input.copyTo(it) }
                    } ?: error("无法读取文件")
                    val dest = java.io.File(tmp, "unpacked")
                    PluginCore.unpack(zip, dest)
                    val mf = PluginCore.parseManifest(java.io.File(dest, "manifest.json").readText())
                    // v1 自用：安装即全量授权（弹窗在 P3 补；此处直接按声明放行）
                    pluginStore.install(dest, mf.permWires())
                }.getOrElse { PluginStore.Result.err(it.message ?: "导入失败") }
            }
            message = r.message
            busy = false
            refresh()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(title = "插件", onBack = onBack, actions = {
                HelpIconButton(
                    dialogTitle = "插件 = 能力单元",
                    dialogText = "一个插件目录 = manifest.json + 可选六面：服务（upy/Docker）、MCP 工具、WebApp UI、触发器、脚本、人格。\n\n" +
                        "安装时按 manifest.permissions 申请权限；运行时高危能力（无障碍/通知/剪贴板/弹窗/Shizuku/Termux/跨设备）在桥层拦截。\n\n" +
                        "停用 = 停服务 + 禁触发器，数据保留；卸载 = 反登记六面 + 移目录（快照到 .trash）。"
                )
            })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                SettingsGroupHeader("插件")

                SettingsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("安装插件", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "选择 .pypack 文件导入；或把插件目录放到 <工作区>/plugins/ 后重启对账",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        TextButton(
                            enabled = !busy,
                            onClick = { packLauncher.launch(arrayOf("*/*")) }
                        ) { Text("导入 .pypack") }
                    }
                }

                if (message != null) {
                    SettingsCard {
                        Text(
                            message ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }

                if (items.isEmpty()) {
                    SettingsCard {
                        Text(
                            "暂无插件。六面能力（服务/工具/UI/自动化/脚本/人格）打包即插件。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    SettingsCard {
                        items.forEach { p ->
                            PluginRow(
                                info = p,
                                onDetail = { detail = p },
                                onToggle = { enabled ->
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            pluginStore.setEnabled(p.id, enabled)
                                        }
                                        message = r.message
                                        refresh()
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }


    detail?.let { p ->
        GlassDialog(onDismissRequest = { detail = null }) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    "${p.manifest?.icon ?: "🧩"} ${p.id}",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    "v${p.version}  ${if (p.enabled) "已启用" else "已停用"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                p.manifest?.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                    Spacer(modifier = Modifier.height(8.dp))
                }
                Text("权限声明", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (p.manifest == null || p.manifest.permissions.isEmpty()) "（无——高危能力全禁）"
                    else p.manifest.permissions.joinToString("、") { it.wire },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                val faces = p.record?.faces
                Text("已登记能力面", style = MaterialTheme.typography.titleSmall)
                Text(
                    buildString {
                        if (faces != null) {
                            if (faces.services.isNotEmpty()) append("服务 ${faces.services.size}  ")
                            if (faces.mcp.isNotEmpty()) append("MCP ${faces.mcp.size}  ")
                            if (faces.webapp != null) append("WebApp  ")
                            if (faces.triggers.isNotEmpty()) append("触发器 ${faces.triggers.size}  ")
                            if (faces.scripts.isNotEmpty()) append("脚本 ${faces.scripts.size}  ")
                            if (faces.persona != null) append("人格  ")
                        }
                        if (isEmpty()) append("（未登记）")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (p.record?.faces?.webapp != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = {
                        val appId = p.record.faces.webapp
                        detail = null
                        onOpenWebApp(appId)
                    }) { Text("打开 WebApp") }
                }
                p.manifestError?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("manifest 问题：$it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(modifier = Modifier.height(12.dp))
                Row {
                    TextButton(onClick = { detail = null }) { Text("关闭") }
                    TextButton(onClick = {
                        detail = null
                        confirmUninstall = p
                    }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    confirmUninstall?.let { p ->
        GlassDialog(onDismissRequest = { confirmUninstall = null }) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text("卸载「${p.id}」？", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "将停止其服务、禁用触发器并移除六面登记。插件目录会快照到 .trash 以便恢复。",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row {
                    TextButton(onClick = { confirmUninstall = null }) { Text("取消") }
                    TextButton(onClick = {
                        val target = p
                        confirmUninstall = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { pluginStore.uninstall(target.id, keepData = true) }
                            message = r.message
                            refresh()
                        }
                    }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun PluginRow(
    info: PluginStore.PluginInfo,
    onDetail: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        ) {
            Text(
                "${info.manifest?.icon ?: "🧩"} ${info.id}  v${info.version}",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                faceBadge(info),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(checked = info.enabled, onCheckedChange = onToggle)
        TextButton(onClick = onDetail) {
            Text("详情")
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

/** 六面徽标文本（有则列数，无则「无能力面」）。 */
private fun faceBadge(info: PluginStore.PluginInfo): String {
    val f = info.record?.faces ?: return info.manifestError ?: "未登记"
    val parts = mutableListOf<String>()
    if (f.services.isNotEmpty()) parts += "服务${f.services.size}"
    if (f.mcp.isNotEmpty()) parts += "MCP${f.mcp.size}"
    if (f.webapp != null) parts += "WebApp"
    if (f.triggers.isNotEmpty()) parts += "触发${f.triggers.size}"
    if (f.scripts.isNotEmpty()) parts += "脚本${f.scripts.size}"
    if (f.persona != null) parts += "人格"
    return if (parts.isEmpty()) "已安装（无能力面）" else parts.joinToString(" · ")
}
