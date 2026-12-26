package com.pyassist.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.pyassist.data.AutoBackupScheduler
import com.pyassist.data.BackupKind
import com.pyassist.data.BackupPreflight
import com.pyassist.data.BackupPurpose
import com.pyassist.data.ExportResult
import com.pyassist.data.FullBackupCore
import com.pyassist.data.FullBackupHelper
import com.pyassist.data.NetTokenStore
import com.pyassist.data.WrongPasswordException
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.http.HttpTriggerServer
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 待恢复来源：staging 临时文件（SAF 选来）或直接是 Documents 里的本地文件。 */
private class PendingRestore(val zip: File, val isTemp: Boolean, val legacyUri: Uri? = null)

/**
 * 备份与恢复页（P0 全量备份）：最近备份列表 / 立即备份（可选密码加密、SAF 自选位置）/
 * 恢复备份（SAF 或列表点选；自动识别加密包与旧版仅脚本 zip）/ 自动备份设置 / 导出到电脑（8765）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val helper = remember { entryPoint.fullBackupHelper() }

    var backups by remember { mutableStateOf(listOf<File>()) }
    var hasStoragePerm by remember { mutableStateOf(true) }
    var busyText by remember { mutableStateOf<String?>(null) }
    var toastMsg by remember { mutableStateOf<String?>(null) }

    // 备份选项弹窗
    var showBackupDialog by remember { mutableStateOf(false) }
    var optWorkspace by remember { mutableStateOf(true) }
    var optPassword by remember { mutableStateOf("") }

    // 恢复流程状态
    var pendingRestore by remember { mutableStateOf<PendingRestore?>(null) }
    var pendingEncrypted by remember { mutableStateOf<PendingRestore?>(null) }
    var restorePassword by remember { mutableStateOf("") }
    var restorePasswordError by remember { mutableStateOf<String?>(null) }
    var confirmPlan by remember { mutableStateOf<Pair<PendingRestore, BackupPreflight>?>(null) }
    var legacyPending by remember { mutableStateOf<PendingRestore?>(null) }
    var restoreError by remember { mutableStateOf<String?>(null) }
    var needRestart by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<File?>(null) }

    // 自动备份
    var autoMode by remember { mutableStateOf(AutoBackupScheduler.mode(context)) }
    var showAutoDialog by remember { mutableStateOf(false) }

    // 导出到电脑
    var lanIp by remember { mutableStateOf<String?>(null) }
    var showExportDialog by remember { mutableStateOf(false) }

    fun refresh() {
        hasStoragePerm = android.os.Build.VERSION.SDK_INT < 30 ||
            android.os.Environment.isExternalStorageManager()
        backups = if (hasStoragePerm) FullBackupHelper.listBackups() else emptyList()
    }

    LaunchedEffect(Unit) {
        refresh()
        lanIp = withContext(Dispatchers.IO) { HttpTriggerServer.localIpAddress() }
    }
    LaunchedEffect(toastMsg) {
        toastMsg?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show()
            toastMsg = null
        }
    }

    fun finishTempRestore(pr: PendingRestore) {
        if (pr.isTemp) helper.clearStaging()
    }

    /** 识别后的统一分流：FULL → 预检+确认；ENCRYPTED → 密码框；LEGACY → 旧版确认；UNKNOWN → 报错。 */
    fun routeDetected(pr: PendingRestore, kind: BackupKind) {
        when (kind) {
            BackupKind.FULL -> scope.launch {
                busyText = "正在校验备份包…"
                try {
                    val pf = helper.preflight(pr.zip)
                    confirmPlan = pr to pf
                } catch (e: Exception) {
                    restoreError = e.message ?: "备份包校验失败"
                    finishTempRestore(pr)
                } finally {
                    busyText = null
                }
            }
            BackupKind.ENCRYPTED -> {
                restorePassword = ""
                restorePasswordError = null
                pendingEncrypted = pr
            }
            BackupKind.LEGACY_SCRIPTS -> legacyPending = pr
            BackupKind.UNKNOWN -> {
                restoreError = "无法识别的备份文件（不是 PyAssist 备份包）"
                finishTempRestore(pr)
            }
        }
    }

    // SAF 恢复：OpenDocument 选 .pabackup / 旧 zip
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyText = "正在读取备份文件…"
            val (kind, staging) = helper.stageAndDetect(uri)
            busyText = null
            if (staging == null) {
                restoreError = "读取所选文件失败"
            } else {
                routeDetected(PendingRestore(staging, isTemp = true, legacyUri = uri), kind)
            }
        }
    }

    // SAF 备份到自选位置：CreateDocument
    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyText = "正在备份…"
            val r = helper.createBackupToUri(uri, BackupPurpose.MANUAL, optWorkspace, optPassword.trim())
            busyText = null
            toastMsg = when (r) {
                is ExportResult.Success -> "已备份到所选位置"
                is ExportResult.Error -> "备份失败：${r.msg}"
                ExportResult.NoPermission -> "备份失败"
            }
        }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "备份与恢复", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // ─── 备份 ───
                SettingsGroupHeader("备份")
                SettingsCard {
                    ActionRow(
                        title = "立即备份",
                        subtitle = "脚本/触发器/面板/WebApp/向量库/设置全量打包，可设密码加密",
                        onClick = { showBackupDialog = true }
                    )
                    ActionRow(
                        title = "恢复备份",
                        subtitle = "选择 .pabackup 全量备份或旧版脚本 zip；恢复前会自动做当前快照",
                        onClick = { openLauncher.launch(arrayOf("*/*")) }
                    )
                }

                // ─── 最近备份 ───
                SettingsGroupHeader("最近备份（/sdcard/Documents）")
                SettingsCard {
                    when {
                        !hasStoragePerm -> Text(
                            "未授权「所有文件访问」，无法读写默认备份目录（可用「立即备份 → 自选位置」绕过）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp)
                        )
                        backups.isEmpty() -> Text(
                            "暂无备份",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                        else -> Column {
                            backups.take(20).forEach { f ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { routeDetected(PendingRestore(f, isTemp = false), helper.detectLocal(f)) }
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(f.name, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            "${formatBackupTime(f.name)} · ${formatSize(f.length())} · 点击恢复",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = { deleteTarget = f }) { Text("删除") }
                                }
                            }
                        }
                    }
                }

                // ─── 自动备份 ───
                SettingsGroupHeader("自动备份")
                SettingsCard {
                    ActionRow(
                        title = "自动备份",
                        subtitle = "当前：${autoModeLabel(autoMode)} · 凌晨 3:00 · 轮转保留最近 ${FullBackupHelper.AUTO_KEEP} 份",
                        onClick = { showAutoDialog = true }
                    )
                }

                // ─── 导出到电脑 ───
                SettingsGroupHeader("导出到电脑")
                SettingsCard {
                    ActionRow(
                        title = "局域网下载链接",
                        subtitle = "电脑浏览器打开即可下载最近一份全量备份（需 HTTP 触发服务开启）",
                        onClick = { showExportDialog = true }
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // ─── 备份选项弹窗 ───
    if (showBackupDialog) {
        GlassDialog(
            onDismissRequest = { showBackupDialog = false },
            title = { Text("立即备份") },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("包含工作区", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "当前工作区根（config.json/shared/panels 等；产物目录 outbox/ 始终排除）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = optWorkspace, onCheckedChange = { optWorkspace = it })
                    }
                    OutlinedTextField(
                        value = optPassword,
                        onValueChange = { optPassword = it },
                        label = { Text("加密密码（可选）") },
                        supportingText = { Text("设密码则整个备份包 AES-GCM 加密，恢复时需输入同一密码；留空为普通 zip") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showBackupDialog = false
                    scope.launch {
                        busyText = "正在备份…"
                        val r = helper.createBackup(BackupPurpose.MANUAL, optWorkspace, optPassword.trim())
                        busyText = null
                        refresh()
                        toastMsg = when (r) {
                            is ExportResult.Success -> "已备份：${r.path.substringAfterLast('/')}"
                            ExportResult.NoPermission -> "未授权「所有文件访问」，请改用「自选位置」或先到权限页授权"
                            is ExportResult.Error -> "备份失败：${r.msg}"
                        }
                    }
                }) { Text("备份到默认位置") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showBackupDialog = false
                    createLauncher.launch(FullBackupCore.fullName(FullBackupCore.timestamp()))
                }) { Text("自选位置…") }
            }
        )
    }

    // ─── 自动备份设置弹窗 ───
    if (showAutoDialog) {
        GlassDialog(
            onDismissRequest = { showAutoDialog = false },
            title = { Text("自动备份") },
            text = {
                Column {
                    SelectableOptionRow("每日", "每天凌晨 3:00 全量备份", autoMode == AutoBackupScheduler.MODE_DAILY) {
                        AutoBackupScheduler.setMode(context, AutoBackupScheduler.MODE_DAILY)
                        autoMode = AutoBackupScheduler.MODE_DAILY
                    }
                    SelectableOptionRow("每周", "每 7 天凌晨 3:00 全量备份", autoMode == AutoBackupScheduler.MODE_WEEKLY) {
                        AutoBackupScheduler.setMode(context, AutoBackupScheduler.MODE_WEEKLY)
                        autoMode = AutoBackupScheduler.MODE_WEEKLY
                    }
                    SelectableOptionRow("关闭", "不做自动备份", autoMode == AutoBackupScheduler.MODE_OFF) {
                        AutoBackupScheduler.setMode(context, AutoBackupScheduler.MODE_OFF)
                        autoMode = AutoBackupScheduler.MODE_OFF
                    }
                    Text(
                        "自动备份不加密、包含工作区，保留最近 ${FullBackupHelper.AUTO_KEEP} 份。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showAutoDialog = false }) { Text("完成") } }
        )
    }

    // ─── 导出到电脑弹窗 ───
    if (showExportDialog) {
        // /backup/latest 走 HTTP 触发口：用该口分权 token（旧共用 token 兜底仍可用，但给用户最新凭证）
        val token = remember { NetTokenStore.tokenFor(context, NetTokenStore.NetPort.HTTP_TRIGGER) }
        val latest = backups.firstOrNull()
        val url = "http://${lanIp ?: "…"}:${HttpTriggerServer.PORT}/backup/latest" +
            if (token.isNotBlank()) "?token=$token" else ""
        GlassDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("导出到电脑") },
            text = {
                Column {
                    Text(
                        if (latest != null) "当前可下载：${latest.name}（${formatSize(latest.length())}）"
                        else "暂无可下载的备份，请先「立即备份」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SelectionContainer {
                        Text(
                            url,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                    Text(
                        "手机与电脑需同一局域网；HTTP 触发服务在「我的 → 互联设置」开关。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(url))
                    toastMsg = "下载链接已复制"
                }) { Text("复制链接") }
            },
            dismissButton = { TextButton(onClick = { showExportDialog = false }) { Text("关闭") } }
        )
    }

    // ─── 加密备份密码框 ───
    pendingEncrypted?.let { pr ->
        GlassDialog(
            onDismissRequest = {
                pendingEncrypted = null
                finishTempRestore(pr)
            },
            title = { Text("加密备份") },
            text = {
                Column {
                    Text("该备份包已加密，请输入备份时设置的密码：")
                    OutlinedTextField(
                        value = restorePassword,
                        onValueChange = { restorePassword = it; restorePasswordError = null },
                        label = { Text("密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = restorePasswordError != null,
                        supportingText = { restorePasswordError?.let { Text(it) } },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        busyText = "正在解密…"
                        try {
                            helper.decryptStaged(pr.zip, restorePassword)
                            val pf = helper.preflight(pr.zip)
                            pendingEncrypted = null
                            confirmPlan = pr to pf
                        } catch (e: WrongPasswordException) {
                            restorePasswordError = e.message
                        } catch (e: Exception) {
                            pendingEncrypted = null
                            restoreError = e.message ?: "解密失败"
                            finishTempRestore(pr)
                        } finally {
                            busyText = null
                        }
                    }
                }) { Text("解密并校验") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingEncrypted = null
                    finishTempRestore(pr)
                }) { Text("取消") }
            }
        )
    }

    // ─── 旧版仅脚本备份确认 ───
    legacyPending?.let { pr ->
        GlassDialog(
            onDismissRequest = {
                legacyPending = null
                finishTempRestore(pr)
            },
            title = { Text("旧版脚本备份") },
            text = {
                Text("这是旧版仅脚本备份（不含触发器/面板/设置），将导入其中的脚本（同名跳过）。要继续吗？")
            },
            confirmButton = {
                TextButton(onClick = {
                    legacyPending = null
                    finishTempRestore(pr)
                    val uri = pr.legacyUri ?: return@TextButton
                    scope.launch {
                        busyText = "正在导入脚本…"
                        val msg = try {
                            val (imported, skipped) = entryPoint.backupHelper().importBackup(uri)
                            "导入 $imported 个脚本，跳过 $skipped 个已存在"
                        } catch (e: Exception) {
                            "恢复失败：${e.message ?: e.javaClass.simpleName}"
                        }
                        busyText = null
                        toastMsg = msg
                    }
                }) { Text("导入脚本") }
            },
            dismissButton = {
                TextButton(onClick = {
                    legacyPending = null
                    finishTempRestore(pr)
                }) { Text("取消") }
            }
        )
    }

    // ─── 恢复确认（内容清单 + 覆盖警告） ───
    confirmPlan?.let { (pr, pf) ->
        val meta = pf.meta
        GlassDialog(
            onDismissRequest = {
                confirmPlan = null
                finishTempRestore(pr)
            },
            title = { Text("确认恢复？") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "备份时间：${formatEpoch(meta.createdAt)}\n" +
                            "来源设备：${meta.deviceModel} · App ${meta.appVersionName}(${meta.appVersionCode}) · 库结构 v${meta.dbSchemaVersion}\n" +
                            "文件数：${meta.files.size}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("内容清单：", style = MaterialTheme.typography.bodySmall)
                    meta.categories.forEach { (cat, bytes) ->
                        Text(
                            "· ${categoryLabel(cat)}：${formatSize(bytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "注意：恢复将覆盖现有数据（备份中未包含的类目保持不变）。恢复前会自动保存一份当前状态快照（pyassist_prerestore_*.pabackup）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        busyText = "正在恢复（先做当前快照）…"
                        val r = helper.applyRestore(pr.zip, pf)
                        busyText = null
                        confirmPlan = null
                        when (r) {
                            is ExportResult.Success -> needRestart = true
                            is ExportResult.Error -> {
                                restoreError = r.msg
                                finishTempRestore(pr)
                            }
                            ExportResult.NoPermission -> {
                                restoreError = "未授权「所有文件访问」"
                                finishTempRestore(pr)
                            }
                        }
                    }
                }) { Text("覆盖并恢复") }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmPlan = null
                    finishTempRestore(pr)
                }) { Text("取消") }
            }
        )
    }

    // ─── 恢复完成：需要重启 ───
    if (needRestart) {
        GlassDialog(
            onDismissRequest = { },
            title = { Text("恢复完成") },
            text = { Text("数据已替换。为避免旧进程读写已更换的数据文件，App 需要退出后手动重新打开。") },
            confirmButton = {
                TextButton(onClick = { helper.killAllAndExit() }) { Text("立即退出") }
            }
        )
    }

    // ─── 恢复错误 ───
    restoreError?.let { msg ->
        GlassDialog(
            onDismissRequest = { restoreError = null },
            title = { Text("无法恢复") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { restoreError = null }) { Text("知道了") } }
        )
    }

    // ─── 删除备份确认 ───
    deleteTarget?.let { f ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除备份？") },
            text = { Text(f.name) },
            confirmButton = {
                TextButton(onClick = {
                    f.delete()
                    deleteTarget = null
                    refresh()
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }

    // ─── 忙时遮罩 ───
    busyText?.let {
        GlassDialog(onDismissRequest = { }, title = { Text("请稍候") }, text = { Text(it) }, confirmButton = {})
    }
}

/** 设置页动作行（标题 + 说明，整行可点），本页专用简化版。 */
@Composable
private fun ActionRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

private fun autoModeLabel(mode: String): String = when (mode) {
    AutoBackupScheduler.MODE_WEEKLY -> "每周"
    AutoBackupScheduler.MODE_OFF -> "关闭"
    else -> "每日"
}

/** 类目键 → 中文标签（确认弹窗内容清单用）。 */
private fun categoryLabel(cat: String): String = when (cat) {
    "db" -> "数据库（脚本/触发器/日志/工作流等）"
    "prefs" -> "设置与密钥"
    "scripts" -> "脚本正文"
    "script_versions" -> "脚本历史版本"
    "webapps" -> "WebApp 工程"
    "panel_state" -> "面板状态"
    "zvec_vdb" -> "向量库"
    "zvec_vdb_sem" -> "语义向量库"
    "vdb_space_bind.json" -> "向量空间后端绑定"
    "pyext_store.json" -> "pyext 键值存储"
    "dataspace.db" -> "数据空间"
    "scriptdata" -> "脚本私有数据"
    "nodes" -> "自定义节点"
    "workflows" -> "工作流正文"
    "embedding_config.json" -> "embedding 配置"
    "workspace" -> "工作区"
    else -> cat
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** 从文件名时间戳（yyyyMMdd_HHmmss）格式化展示；解析失败回退原串。 */
private fun formatBackupTime(name: String): String {
    val m = Regex("_(\\d{8}_\\d{6})\\.").find(name) ?: return name
    return runCatching {
        val d = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(m.groupValues[1])!!
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(d)
    }.getOrDefault(name)
}

private fun formatEpoch(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))
