package com.pyassist.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.data.AdoptPending
import com.pyassist.data.AdoptStats
import com.pyassist.data.MigrateStats
import com.pyassist.data.WorkspaceManager
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

/**
 * 工作区位置页（产物归工作区迁移向导）：显示当前位置（默认内部 / 自定义），
 * 「迁移到 /sdcard/Documents/PyAssist」与「恢复默认位置」两个方向共用 WorkspaceManager.migrateTo；
 * 无 MANAGE_EXTERNAL_STORAGE 权限时迁移按钮置灰并给授权引导。
 * P2：「自选目录…」SAF OpenDocumentTree + 持久读写授权；能映射绝对路径的树（Documents/Download
 * 等）转记路径走既有迁移流程，映射不了的以 SAF 兜底通道挂载（脚本不可执行，仅浏览/对账/编辑）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val ws = remember { entryPoint.workspaceManager() }
    val webAppSync = remember { entryPoint.webAppScriptSync() }

    fun allFilesGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    var isCustom by remember { mutableStateOf(ws.isCustomRoot()) }
    var rootPath by remember { mutableStateOf(ws.root().absolutePath) }
    var hasPerm by remember { mutableStateOf(allFilesGranted()) }
    var busyText by remember { mutableStateOf<String?>(null) }
    var confirmTarget by remember { mutableStateOf<java.io.File?>(null) }   // 非空=待确认的迁移目标
    var resultStats by remember { mutableStateOf<MigrateStats?>(null) }
    var adoptPending by remember { mutableStateOf<AdoptPending?>(null) }
    var confirmAdopt by remember { mutableStateOf(false) }
    var adoptResult by remember { mutableStateOf<Pair<Int, AdoptStats>?>(null) }   // (容器迁入数, 库内两族统计)
    var safLost by remember { mutableStateOf(false) }   // SAF 根权限被收回/不可达（临时回落默认根）
    var pendingSafUri by remember { mutableStateOf<Uri?>(null) }   // 待确认的 SAF 兜底挂载
    var cleanupPlan by remember { mutableStateOf<com.pyassist.data.CleanupPlan?>(null) }   // 旧位置残留检测
    var confirmCleanup by remember { mutableStateOf(false) }
    var cleanupResult by remember { mutableStateOf<Int?>(null) }   // 已删残留项数

    fun refresh() {
        isCustom = ws.isCustomRoot()
        hasPerm = allFilesGranted()
        scope.launch {
            // 门面标签（SAF 未映射根显示 tree uri 而非回落路径）与健康检测都含 IPC，放 IO 协程
            rootPath = runCatching { ws.familyIo().rootLabel }.getOrDefault(ws.root().absolutePath)
            safLost = ws.rootHealth() is WorkspaceManager.RootHealth.SafLost
            adoptPending = runCatching { ws.adoptionPending() }.getOrNull()
            cleanupPlan = runCatching { ws.planLegacyCleanup() }.getOrNull()
        }
    }

    // SAF 自选目录：授权持久化 → 能映射绝对路径走既有迁移确认，映射不了弹 SAF 兜底确认
    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val mapped = com.pyassist.data.SafRootMapper.mapToPath(docId)
        if (mapped != null) confirmTarget = mapped else pendingSafUri = uri
    }

    // 首进页面拉一次存量检测
    androidx.compose.runtime.LaunchedEffect(Unit) { refresh() }

    // 从系统授权页回来刷新权限状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "工作区位置", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // ─── 当前位置 ───
                SettingsGroupHeader("当前位置")
                SettingsCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            if (isCustom) "自定义位置" else "默认位置（应用内部）",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            rootPath,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        if (safLost) {
                            Text(
                                "自选目录不可达（授权可能被收回），已临时回落默认位置；重新「自选目录…」授权即恢复。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                        Text(
                            "脚本正文以工作区文件（scripts/ 目录）为真相源，数据库只存索引；App 启动时自动对账，外部放入/改名的文件会被识别。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }

                // ─── 迁移 ───
                SettingsGroupHeader("迁移")
                SettingsCard {
                    if (!isCustom && !hasPerm) {
                        Text(
                            "迁移到共享存储需要「所有文件访问」权限",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        WsActionRow(
                            title = "去授权「所有文件访问」",
                            subtitle = "跳转系统设置页，授权后返回即可迁移",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }
                            }
                        )
                    }
                    if (!isCustom) {
                        WsActionRow(
                            title = "迁移到 /sdcard/Documents/PyAssist",
                            subtitle = "脚本正文按名称存成文件（可用文件管理器查看编辑），工作区既有内容一并搬过去",
                            enabled = hasPerm,
                            onClick = { confirmTarget = WorkspaceManager.documentsRoot() }
                        )
                    }
                    WsActionRow(
                        title = "自选目录…",
                        subtitle = "系统文件选择器授权一个目录（持久授权）；Documents/Download 下的目录直接迁移，其他位置以 SAF 模式挂载（脚本不可执行，仅浏览编辑）",
                        onClick = { safLauncher.launch(null) }
                    )
                    if (isCustom) {
                        WsActionRow(
                            title = "恢复默认位置",
                            subtitle = "工作区整体搬回应用内部目录（files/workspace），脚本索引同步更新",
                            onClick = { confirmTarget = java.io.File(context.filesDir, "workspace") }
                        )
                    }
                }

                // ─── 迁入存量产物（检测到 files/webapps、库内节点/工作流仍有存量时可见） ───
                adoptPending?.takeIf { it.any }?.let { pending ->
                    SettingsGroupHeader("迁入产物")
                    SettingsCard {
                        val families = buildList {
                            if (pending.webapps) add("WebApp 工程")
                            if (pending.nodes) add("节点脚本")
                            if (pending.workflows) add("库内工作流")
                        }
                        Text(
                            "检测到旧位置的存量：${families.joinToString("、")}。迁入后统一由工作区管理（可随工作区整体换位置），旧位置内容移动不复制。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        WsActionRow(
                            title = "迁入 WebApp/工作流/节点",
                            subtitle = "files/webapps 容器目录搬进 <工作区>/webapps；节点脚本落 <工作区>/nodes；库内工作流落 <工作区>/workflows",
                            onClick = { confirmAdopt = true }
                        )
                    }
                }
                // ─── 清理旧位置残留（检测到已迁出副本时可见） ───
                cleanupPlan?.takeIf { it.total > 0 }?.let { plan ->
                    SettingsGroupHeader("清理旧位置残留")
                    SettingsCard {
                        Text(
                            "检测到旧位置还留着已迁出的副本：脚本正文 ${plan.scripts.size} 个、WebApp 容器 ${plan.webapps.size} 个、节点脚本 ${plan.nodes.size} 个（files/scripts、files/webapps、files/nodes）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        WsActionRow(
                            title = "清理旧位置残留",
                            subtitle = "只删已迁出到工作区的副本；未迁出的文件、孤儿文件、杂散目录原样保留",
                            onClick = { confirmCleanup = true }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // ─── 残留清扫确认 ───
    if (confirmCleanup) {
        val plan = cleanupPlan
        GlassDialog(
            onDismissRequest = { confirmCleanup = false },
            title = { Text("清理旧位置残留？") },
            text = {
                Text(
                    "将删除旧位置已迁出的副本：脚本正文 ${plan?.scripts?.size ?: 0} 个、WebApp 容器 ${plan?.webapps?.size ?: 0} 个、节点脚本 ${plan?.nodes?.size ?: 0} 个。只删已迁出的副本，未迁出的原样保留；工作区里的正本不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmCleanup = false
                    val p = cleanupPlan ?: return@TextButton
                    scope.launch {
                        busyText = "正在清理残留…"
                        cleanupResult = runCatching { ws.executeLegacyCleanup(p) }.getOrElse { 0 }
                        busyText = null
                        refresh()
                    }
                }) { Text("删除副本") }
            },
            dismissButton = {
                TextButton(onClick = { confirmCleanup = false }) { Text("取消") }
            }
        )
    }

    // ─── 残留清扫结果 ───
    cleanupResult?.let { n ->
        GlassDialog(
            onDismissRequest = { cleanupResult = null },
            title = { Text("清理完成") },
            text = { Text("已删除 $n 项旧位置残留副本。") },
            confirmButton = {
                TextButton(onClick = { cleanupResult = null }) { Text("知道了") }
            }
        )
    }

    // ─── SAF 兜底挂载确认（目录映射不出绝对路径） ───
    pendingSafUri?.let { uri ->
        GlassDialog(
            onDismissRequest = { pendingSafUri = null },
            title = { Text("以 SAF 模式挂载？") },
            text = {
                Text(
                    "该目录无法映射为本地文件路径，将以 SAF 模式挂载：脚本/节点/工作流可浏览与编辑、外部变更可对账，但脚本不能执行（引擎需要真实文件路径），WebApp/面板/产物仍留在默认位置。建议选择 Documents 或 Download 下的目录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingSafUri = null
                    ws.setSafRoot(uri.toString(), null)
                    runCatching { entryPoint.workspaceWatcher().restart() }
                    runCatching { com.pyassist.trigger.watch.WatchFileObserver.reload(context.applicationContext) }   // file:// 观察器随根重挂
                    scope.launch {
                        runCatching { ws.reconcile() }   // 登记 SAF 树里已有的三族文件
                        refresh()
                    }
                }) { Text("仍要挂载") }
            },
            dismissButton = {
                TextButton(onClick = { pendingSafUri = null }) { Text("取消") }
            }
        )
    }

    // ─── 迁入确认 ───
    if (confirmAdopt) {
        GlassDialog(
            onDismissRequest = { confirmAdopt = false },
            title = { Text("迁入存量产物？") },
            text = {
                Text(
                    "将把旧位置的 WebApp 工程、节点脚本与库内工作流移动到当前工作区（webapps/、nodes/、workflows/ 三个目录），数据库索引同步更新；迁入可重复执行，失败项保留原样。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmAdopt = false
                    scope.launch {
                        busyText = "正在迁入产物…"
                        val result = runCatching {
                            val containers = webAppSync.adoptLegacyContainers()
                            val stats = ws.adoptLegacyArtifacts()
                            webAppSync.syncAll()   // 容器登记行 customPath 随新位置重刷
                            containers to stats
                        }.getOrElse {
                            0 to AdoptStats(0, 0, listOf(it.message ?: it.javaClass.simpleName))
                        }
                        busyText = null
                        refresh()
                        adoptResult = result
                    }
                }) { Text("开始迁入") }
            },
            dismissButton = {
                TextButton(onClick = { confirmAdopt = false }) { Text("取消") }
            }
        )
    }

    // ─── 迁入结果 ───
    adoptResult?.let { (containers, stats) ->
        GlassDialog(
            onDismissRequest = { adoptResult = null },
            title = { Text("迁入完成") },
            text = {
                Text(
                    "WebApp 迁入 $containers 个，节点脚本迁入 ${stats.nodesMoved} 个，工作流落盘 ${stats.workflowsConverted} 个。" +
                        if (stats.failures.isEmpty()) ""
                        else "\n${stats.failures.size} 项失败（保留原样）：${stats.failures.take(5).joinToString("、")}"
                )
            },
            confirmButton = {
                TextButton(onClick = { adoptResult = null }) { Text("知道了") }
            }
        )
    }

    // ─── 迁移确认 ───
    confirmTarget?.let { target ->
        GlassDialog(
            onDismissRequest = { confirmTarget = null },
            title = { Text(if (isCustom) "恢复默认位置？" else "迁移工作区？") },
            text = {
                Column {
                    Text(
                        "目标位置：${target.absolutePath}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "脚本正文文件与工作区既有内容（outbox/shared/config.json 等）将移动到新位置，数据库索引同步更新；迁移可重复执行，失败项保留原样。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmTarget = null
                    scope.launch {
                        busyText = "正在迁移工作区…"
                        val stats = runCatching { ws.migrateTo(target) }.getOrElse {
                            MigrateStats(0, 0, 0, listOf(it.message ?: it.javaClass.simpleName))
                        }
                        runCatching { entryPoint.workspaceWatcher().restart() }   // 根切换，FileObserver 重挂
                        runCatching { com.pyassist.trigger.watch.WatchFileObserver.reload(context.applicationContext) }
                        busyText = null
                        refresh()
                        resultStats = stats
                    }
                }) { Text("开始迁移") }
            },
            dismissButton = {
                TextButton(onClick = { confirmTarget = null }) { Text("取消") }
            }
        )
    }

    // ─── 迁移结果 ───
    resultStats?.let { stats ->
        GlassDialog(
            onDismissRequest = { resultStats = null },
            title = { Text("迁移完成") },
            text = {
                Text(
                    "脚本转换/登记 ${stats.converted} 个，随根搬家 ${stats.movedScripts} 个，工作区目录项 ${stats.movedEntries} 个。" +
                        "\n正在运行的 Python 引擎与 agent 工作区将在 App 重启后完全切换到新位置；点「立即重启」马上生效，或稍后手动重启。" +
                        if (stats.failures.isEmpty()) ""
                        else "\n${stats.failures.size} 项失败（保留原样）：${stats.failures.take(5).joinToString("、")}"
                )
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { resultStats = null }) { Text("知道了") }
                    // 危险五件套（对齐备份恢复闭环）：迁移完成给立即重启出口
                    TextButton(onClick = {
                        entryPoint.fullBackupHelper().killAllAndExit()
                    }) { Text("立即重启") }
                }
            }
        )
    }

    // ─── 忙时遮罩 ───
    busyText?.let {
        GlassDialog(onDismissRequest = { }, title = { Text("请稍候") }, text = { Text(it) }, confirmButton = {})
    }
}

/** 设置页动作行（标题 + 说明，整行可点；enabled=false 置灰不可点），本页专用。 */
@Composable
private fun WsActionRow(title: String, subtitle: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, onClick = onClick)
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
