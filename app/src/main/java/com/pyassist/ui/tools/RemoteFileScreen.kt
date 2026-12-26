package com.pyassist.ui.tools

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassTextField
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.FsApiClient
import com.pyassist.data.db.DeviceEntity
import com.pyassist.ui.devices.DeviceViewModel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

// ---------- 排序模式 ----------

enum class SortMode(val label: String) { NAME("名称"), SIZE("大小"), TIME("时间"), TYPE("类型") }

// ---------- 设备配置 ----------

data class DeviceFileConfig(
    val rootPath: String = "", val shortcuts: List<Pair<String, String>> = emptyList(),
    val showHidden: Boolean = false, val sortMode: SortMode = SortMode.NAME, val sortAsc: Boolean = true
) {
    fun toJson(): String = JSONObject().apply {
        put("root", rootPath); put("hidden", showHidden); put("sort", sortMode.name); put("asc", sortAsc)
        put("shortcuts", JSONArray().apply { shortcuts.forEach { (p, l) -> put(JSONObject().put("path", p).put("label", l)) } })
    }.toString()

    companion object {
        private val DEFAULT_SHORTCUTS = listOf(
            "/storage/emulated/0" to "内部存储", "/storage/emulated/0/DCIM" to "相机",
            "/storage/emulated/0/Download" to "下载", "/storage/emulated/0/Documents" to "文档",
            "/storage/emulated/0/Pictures" to "图片", "~" to "Home", "/" to "系统根",
        )
        fun defaultFor(name: String): DeviceFileConfig {
            val n = name.lowercase()
            return when {
                "windows" in n || "pc" in n -> DeviceFileConfig("C:\\Users", listOf(
                    "C:\\Users" to "用户", "C:\\Users\\Desktop" to "桌面", "C:\\Users\\Documents" to "文档",
                    "C:\\Users\\Downloads" to "下载", "D:\\" to "D盘", "/" to "根"))
                "linux" in n || "ubuntu" in n -> DeviceFileConfig("~", listOf(
                    "~" to "Home", "~/Desktop" to "桌面", "~/Documents" to "文档",
                    "~/Downloads" to "下载", "/tmp" to "临时", "/" to "系统根"))
                else -> DeviceFileConfig("", DEFAULT_SHORTCUTS)
            }
        }
        fun fromJson(raw: String?, name: String): DeviceFileConfig {
            if (raw.isNullOrBlank()) return defaultFor(name)
            return try {
                val j = JSONObject(raw); val sc = mutableListOf<Pair<String, String>>()
                j.optJSONArray("shortcuts")?.let { a -> for (i in 0 until a.length()) { val o = a.getJSONObject(i); sc.add(o.optString("path") to o.optString("label")) } }
                DeviceFileConfig(j.optString("root",""), sc.ifEmpty { defaultFor(name).shortcuts },
                    j.optBoolean("hidden",false), SortMode.valueOf(j.optString("sort","NAME")), j.optBoolean("asc",true))
            } catch (_: Exception) { defaultFor(name) }
        }
    }
}

// ---------- 下载任务 ----------

data class DownloadTask(
    val name: String, val remotePath: String, val totalBytes: Long,
    var downloadedBytes: Long = 0, var status: Status = Status.DOWNLOADING, var destPath: String = ""
) { enum class Status { DOWNLOADING, DONE, FAILED }; val progress get() = if (totalBytes > 0) downloadedBytes.toFloat() / totalBytes else 0f }

// ---------- 主页面 ----------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RemoteFileScreen(
    onBack: () -> Unit = {},
    onPreviewFile: (host: String, token: String, path: String, name: String, size: Long) -> Unit = { _, _, _, _, _ -> },
    viewModel: DeviceViewModel = hiltViewModel()
) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    val devices by viewModel.devices.collectAsState()
    val prefs = remember { context.getSharedPreferences("remote_files", Context.MODE_PRIVATE) }

    var selectedDevice by remember { mutableStateOf<DeviceEntity?>(null) }
    var config by remember { mutableStateOf(DeviceFileConfig()) }
    var currentPath by remember { mutableStateOf("/") }; var rootPath by remember { mutableStateOf("/") }
    var files by remember { mutableStateOf<List<FileInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }; var error by remember { mutableStateOf("") }
    val downloads = remember { mutableStateListOf<DownloadTask>() }
    var showDownloads by remember { mutableStateOf(false) }; var showSettings by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // 文件操作状态
    var contextMenuFile by remember { mutableStateOf<FileInfo?>(null) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf<FileInfo?>(null) }
    var deleteConfirmFile by remember { mutableStateOf<FileInfo?>(null) }  // 单个删除确认目标
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }       // 批量删除确认
    var showDetailsFile by remember { mutableStateOf<FileInfo?>(null) }
    var previewFile by remember { mutableStateOf<FileInfo?>(null) }
    var previewContent by remember { mutableStateOf<String?>(null) }
    var fullPreviewFile by remember { mutableStateOf<FileInfo?>(null) }  // 视频/音频/PDF 全屏预览
    var showOverflowMenu by remember { mutableStateOf(false) }

    // 多选
    var multiSelectMode by remember { mutableStateOf(false) }
    val selectedFiles = remember { mutableStateListOf<FileInfo>() }

    // 复制/移动
    var copyMoveMode by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // (path, isCopy)
    var copyMoveTarget by remember { mutableStateOf("") }

    // 跨设备分享
    var showShareDialog by remember { mutableStateOf(false) }
    var shareFile by remember { mutableStateOf<FileInfo?>(null) }

    fun loadConfig(dev: DeviceEntity) = DeviceFileConfig.fromJson(prefs.getString("cfg_${dev.address}", null), dev.name)
    fun saveConfig(dev: DeviceEntity, cfg: DeviceFileConfig) { prefs.edit().putString("cfg_${dev.address}", cfg.toJson()).apply(); config = cfg }
    fun filterFiles(list: List<FileInfo>) = if (config.showHidden) list else list.filter { !it.name.startsWith(".") }
    fun sortFiles(list: List<FileInfo>): List<FileInfo> {
        val sorted = when (config.sortMode) {
            SortMode.NAME -> list.sortedBy { it.name.lowercase() }
            SortMode.SIZE -> list.sortedBy { it.size }
            SortMode.TIME -> list.sortedBy { it.mtime }
            SortMode.TYPE -> list.sortedBy { it.name.substringAfterLast('.', "").lowercase() }
        }
        return if (config.sortAsc) sorted else sorted.reversed()
    }

    fun loadDir(path: String, dev: DeviceEntity = selectedDevice!!, cfg: DeviceFileConfig = config) {
        loading = true; error = ""
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { fetchFsList(dev.address, dev.token, path) }
                if (result.ok) { currentPath = result.path; files = sortFiles(filterFiles(result.files)) }
                else error = result.error
            } catch (e: Exception) { error = e.message ?: "加载失败" }
            loading = false
        }
    }

    fun downloadFile(remotePath: String, name: String, fileSize: Long) {
        val dev = selectedDevice ?: return
        if (downloads.any { it.remotePath == remotePath && it.status == DownloadTask.Status.DOWNLOADING }) return
        val task = DownloadTask(name, remotePath, fileSize); downloads.add(0, task); showDownloads = true
        scope.launch {
            try {
                val dest = withContext(Dispatchers.IO) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream"); put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PyAssist") })
                            ?: throw Exception("无法创建文件")
                        val os = context.contentResolver.openOutputStream(uri) ?: throw Exception("无法写入")
                        fetchFsDownloadWithProgress(dev.address, dev.token, remotePath, os) { dl, total -> val i = downloads.indexOfFirst { it.remotePath == remotePath }; if (i >= 0) downloads[i] = downloads[i].copy(downloadedBytes = dl, totalBytes = total) }
                        "/storage/emulated/0/Download/PyAssist/$name"
                    } else {
                        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PyAssist"); dir.mkdirs()
                        val dest = File(dir, name)
                        fetchFsDownloadWithProgress(dev.address, dev.token, remotePath, dest.outputStream()) { dl, total -> val i = downloads.indexOfFirst { it.remotePath == remotePath }; if (i >= 0) downloads[i] = downloads[i].copy(downloadedBytes = dl, totalBytes = total) }
                        dest.absolutePath
                    }
                }
                val i = downloads.indexOfFirst { it.remotePath == remotePath }
                if (i >= 0) downloads[i] = downloads[i].copy(downloadedBytes = downloads[i].totalBytes, status = DownloadTask.Status.DONE, destPath = dest)
                Toast.makeText(context, "已下载: $name", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { val i = downloads.indexOfFirst { it.remotePath == remotePath }; if (i >= 0) downloads[i] = downloads[i].copy(status = DownloadTask.Status.FAILED); Toast.makeText(context, "下载失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun deleteFile(path: String, name: String) {
        val dev = selectedDevice ?: return
        scope.launch {
            try { if (withContext(Dispatchers.IO) { fsDelete(dev.address, dev.token, path) }) { Toast.makeText(context, "已删除: $name", Toast.LENGTH_SHORT).show(); loadDir(currentPath) } else Toast.makeText(context, "删除失败", Toast.LENGTH_SHORT).show() }
            catch (e: Exception) { Toast.makeText(context, "删除失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun renameFile(path: String, newName: String) {
        val dev = selectedDevice ?: return
        scope.launch {
            try { if (withContext(Dispatchers.IO) { fsRename(dev.address, dev.token, path, newName) }) { Toast.makeText(context, "已重命名", Toast.LENGTH_SHORT).show(); loadDir(currentPath) } else Toast.makeText(context, "重命名失败", Toast.LENGTH_SHORT).show() }
            catch (e: Exception) { Toast.makeText(context, "重命名失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun createFolder(name: String) {
        val dev = selectedDevice ?: return
        scope.launch {
            try { if (withContext(Dispatchers.IO) { fsMkdir(dev.address, dev.token, "$currentPath/$name".replace("//", "/")) }) { Toast.makeText(context, "已创建: $name", Toast.LENGTH_SHORT).show(); loadDir(currentPath) } else Toast.makeText(context, "创建失败", Toast.LENGTH_SHORT).show() }
            catch (e: Exception) { Toast.makeText(context, "创建失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun copyMove(src: String, dst: String, isCopy: Boolean) {
        val dev = selectedDevice ?: return
        scope.launch {
            try { if (withContext(Dispatchers.IO) { fsMove(dev.address, dev.token, src, dst, isCopy) }) { Toast.makeText(context, if (isCopy) "已复制" else "已移动", Toast.LENGTH_SHORT).show(); loadDir(currentPath) } else Toast.makeText(context, "操作失败", Toast.LENGTH_SHORT).show() }
            catch (e: Exception) { Toast.makeText(context, "操作失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun previewRemoteFile(f: FileInfo) {
        val dev = selectedDevice ?: return
        val fullPath = "$currentPath/${f.name}".replace("//", "/")
        val ext = f.name.substringAfterLast('.', "").lowercase()
        val videoExts = setOf("mp4","mkv","webm","avi","mov","flv","wmv","m4v","3gp")
        val audioExts = setOf("mp3","wav","flac","ogg","aac","wma","m4a","opus")
        val pdfExts = setOf("pdf")
        when {
            ext in listOf("jpg","jpeg","png","gif","bmp","webp","svg") -> {
                previewFile = f; previewContent = "image:$fullPath"
            }
            ext in listOf("txt","md","py","json","xml","yaml","yml","log","csv","sh","bat","ini","conf","cfg","kt","java","js","ts","html","css","c","cpp","h","go","rs","toml","properties") -> {
                previewFile = f; previewContent = "loading"
                scope.launch {
                    try {
                        val content = withContext(Dispatchers.IO) { fetchFsText(dev.address, dev.token, fullPath) }
                        previewContent = content.take(50000)
                    } catch (e: Exception) { previewContent = "读取失败: ${e.message}" }
                }
            }
            ext in videoExts || ext in audioExts || ext in pdfExts -> {
                fullPreviewFile = f  // 全屏预览（视频/音频/PDF）
            }
            else -> Toast.makeText(context, "不支持预览此文件类型", Toast.LENGTH_SHORT).show()
        }
    }

    // 上传
    val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val dev = selectedDevice ?: return@rememberLauncherForActivityResult
        // SAF 下 uri.lastPathSegment 常是乱码文档 id，展示名/大小走 OpenableColumns 查询
        var displayName: String? = null; var size = -1L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) { if (ni >= 0) displayName = c.getString(ni); if (si >= 0 && !c.isNull(si)) size = c.getLong(si) }
            }
        }
        val fileName = displayName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "upload"
        val destPath = "$currentPath/$fileName".replace("//", "/")
        val sizeForUpload = size
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri) ?: throw Exception("读取失败")
                    input.use { FsApiClient.upload(dev.address, dev.token, destPath, it, sizeForUpload) }
                }
                if (!ok) throw Exception("服务器拒绝写入")
                Toast.makeText(context, "已上传: $fileName", Toast.LENGTH_SHORT).show()
                loadDir(currentPath)
            } catch (e: Exception) { Toast.makeText(context, "上传失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    val displayFiles = if (searchQuery.isBlank()) files else files.filter { it.name.contains(searchQuery, ignoreCase = true) }

    BackHandler(enabled = selectedDevice != null) {
        if (multiSelectMode) { multiSelectMode = false; selectedFiles.clear() }
        else if (copyMoveMode != null) { copyMoveMode = null }
        else if (currentPath != rootPath && currentPath != "/" && currentPath != "~") loadDir(currentPath.substringBeforeLast("/").ifEmpty { "/" })
        else selectedDevice = null
    }

    LaunchedEffect(selectedDevice) {
        selectedDevice?.let { dev -> val cfg = loadConfig(dev); config = cfg; scope.launch {
            val paths = mutableListOf<String>(); if (cfg.rootPath.isNotBlank()) paths.add(cfg.rootPath); paths.addAll(listOf("/storage/emulated/0", "~"))
            for (p in paths) { val r = withContext(Dispatchers.IO) { fetchFsList(dev.address, dev.token, p) }; if (r.ok) { rootPath = r.path; currentPath = r.path; files = sortFiles(filterFiles(r.files)); return@launch } }
        } }
    }

    Scaffold(topBar = {
        LiquidTopBar(
            title = if (multiSelectMode) "已选 ${selectedFiles.size} 项" else (selectedDevice?.let { "文件: ${it.name}" } ?: "远程文件"),
            onBack = {
                if (multiSelectMode) { multiSelectMode = false; selectedFiles.clear() }
                else if (copyMoveMode != null) { copyMoveMode = null }
                else if (selectedDevice != null) selectedDevice = null else onBack()
            },
            actions = {
            if (selectedDevice != null) {
                if (multiSelectMode) {
                    GlassIconButton(onClick = { selectedFiles.clear(); selectedFiles.addAll(displayFiles) }) { Icon(Icons.Default.Done, "全选", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    GlassIconButton(onClick = { selectedFiles.forEach { downloadFile("$currentPath/${it.name}".replace("//","/"), it.name, it.size) }; multiSelectMode = false; selectedFiles.clear() }) { Icon(Icons.Default.Refresh, "批量下载", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    GlassIconButton(onClick = { if (selectedFiles.isNotEmpty()) showBatchDeleteConfirm = true }) { Icon(Icons.Default.Delete, "批量删除", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error) }
                } else if (copyMoveMode != null) {
                    TextButton(onClick = {
                        val (src, isCopy) = copyMoveMode!!
                        val dst = "$currentPath/${src.substringAfterLast("/")}".replace("//", "/")
                        copyMove(src, dst, isCopy); copyMoveMode = null
                    }) { Text("粘贴到此处") }
                } else {
                    // 上传
                    GlassIconButton(onClick = { uploadLauncher.launch("*/*") }) { Icon(Icons.Default.Send, "上传", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    // 下载列表
                    if (downloads.isNotEmpty()) {
                        TextButton(onClick = { showDownloads = !showDownloads }) { Text("${downloads.size}", fontSize = 12.sp) }
                    }
                    // 刷新
                    GlassIconButton(onClick = { loadDir(currentPath) }) { Icon(Icons.Default.Refresh, "刷新", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    // 三点菜单
                    Box {
                        GlassIconButton(onClick = { showOverflowMenu = true }) { Icon(Icons.Default.MoreVert, "更多", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                        GlassDropdownMenu(expanded = showOverflowMenu, onDismissRequest = { showOverflowMenu = false }) {
                            DropdownMenuItem(text = { Text("新建文件夹") }, onClick = { showOverflowMenu = false; showNewFolderDialog = true },
                                leadingIcon = { Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp)) })
                            DropdownMenuItem(text = { Text("回到首页") }, onClick = { showOverflowMenu = false; loadDir(rootPath) },
                                leadingIcon = { Icon(Icons.Default.Home, null, modifier = Modifier.size(18.dp)) })
                            DropdownMenuItem(text = { Text("设置") }, onClick = { showOverflowMenu = false; showSettings = true },
                                leadingIcon = { Icon(Icons.Default.Settings, null, modifier = Modifier.size(18.dp)) })
                            Divider()
                            SortMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text("按${mode.label}${if (config.sortMode == mode) if (config.sortAsc) " ↑" else " ↓" else ""}") },
                                    onClick = {
                                        val newCfg = if (config.sortMode == mode) config.copy(sortAsc = !config.sortAsc) else config.copy(sortMode = mode, sortAsc = true)
                                        config = newCfg; selectedDevice?.let { saveConfig(it, newCfg) }; files = sortFiles(filterFiles(files))
                                        showOverflowMenu = false
                                    },
                                    leadingIcon = { if (config.sortMode == mode) Icon(Icons.Default.Done, null, modifier = Modifier.size(18.dp)) }
                                )
                            }
                        }
                    }
                }
            }
        })
    }) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            // 设备选择
            if (selectedDevice == null) {
                Text("选择设备", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 8.dp))
                val httpDevices = devices.filter { it.channel == "HTTP" }
                if (httpDevices.isEmpty()) Text("没有已绑定的 HTTP 设备", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else LazyColumn { items(httpDevices) { dev ->
                    ContentCard(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { selectedDevice = dev }) {
                        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) { Text(dev.name, style = MaterialTheme.typography.titleSmall); Text(dev.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            Text("→", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                } }
                return@Column
            }

            // 快捷路径
            LazyRow(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(horizontal = 2.dp)) {
                items(config.shortcuts) { (path, label) -> AssistChip(onClick = { loadDir(path) }, label = { Text(label, fontSize = 11.sp, maxLines = 1) }, enabled = !loading) }
            }

            // 路径 + 当前排序指示
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(currentPath, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${config.sortMode.label}${if (config.sortAsc) "↑" else "↓"}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
            }

            // 搜索框
            GlassTextField(value = searchQuery, onValueChange = { searchQuery = it }, placeholder = "搜索文件名...", modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))

            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

            // 复制/移动提示
            if (copyMoveMode != null) {
                ContentCard(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)) {
                    Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (copyMoveMode!!.second) "复制中：选择目标文件夹后点「粘贴到此处」" else "移动中：选择目标文件夹后点「粘贴到此处」",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { copyMoveMode = null }) { Text("取消") }
                    }
                }
            }

            // 下载列表
            AnimatedVisibility(visible = showDownloads && downloads.isNotEmpty()) {
                ContentCard(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Text("下载列表", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f)); TextButton(onClick = { downloads.clear() }) { Text("清空", fontSize = 11.sp) } }
                        downloads.forEach { DownloadItem(it) }
                    }
                }
            }

            // 文件列表
            if (loading) CircularProgressIndicator(modifier = Modifier.padding(24.dp))
            else LazyColumn(modifier = Modifier.weight(1f)) {
                if (currentPath != rootPath && currentPath != "/" && currentPath != "~") {
                    item { FileRow("..", true, "", "", multiSelectMode, false, {}, {}) }
                }
                items(displayFiles) { f ->
                    val fullPath = "$currentPath/${f.name}".replace("//", "/")
                    val isSelected = selectedFiles.any { it.name == f.name }
                    FileRow(f.name, f.isDir, if (f.isDir) "" else formatSize(f.size), formatTime(f.mtime), multiSelectMode, isSelected,
                        onClick = {
                            if (multiSelectMode) { if (isSelected) selectedFiles.removeAll { it.name == f.name } else selectedFiles.add(f) }
                            else if (f.isDir) loadDir(fullPath)
                            else { previewRemoteFile(f) }
                        },
                        onLongClick = { contextMenuFile = f })
                }
            }
        }
    }

    // ---------- 对话框们 ----------

    // 文件操作菜单
    contextMenuFile?.let { f ->
        val fp = "$currentPath/${f.name}".replace("//", "/")
        GlassDialog(onDismissRequest = { contextMenuFile = null }, title = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, text = {
            Column {
                Text(if (f.isDir) "文件夹" else "文件  ${formatSize(f.size)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Divider(modifier = Modifier.padding(vertical = 6.dp))
                if (!f.isDir) { Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; downloadFile(fp, f.name, f.size) }.padding(10.dp)) { Text("下载") } }
                if (!f.isDir) { Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; previewRemoteFile(f) }.padding(10.dp)) { Text("预览") } }
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; showRenameDialog = f }.padding(10.dp)) { Text("重命名") }
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; copyMoveMode = fp to true }.padding(10.dp)) { Text("复制") }
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; copyMoveMode = fp to false }.padding(10.dp)) { Text("移动") }
                if (!f.isDir) { Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; shareFile = f; showShareDialog = true }.padding(10.dp)) { Text("分享到其他设备") } }
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; showDetailsFile = f }.padding(10.dp)) { Text("详情") }
                Divider()
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; multiSelectMode = true; selectedFiles.clear(); selectedFiles.add(f) }.padding(10.dp)) { Text("多选") }
                Divider()
                Row(modifier = Modifier.fillMaxWidth().clickable { contextMenuFile = null; deleteConfirmFile = f }.padding(10.dp)) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = {}, dismissButton = { TextButton(onClick = { contextMenuFile = null }) { Text("取消") } })
    }

    // 删除确认（单个）— 后端对文件夹是递归删除（WebIdeServer deleteRecursively），文案需说明含全部内容
    deleteConfirmFile?.let { f ->
        GlassDialog(onDismissRequest = { deleteConfirmFile = null }, title = { Text("删除${if (f.isDir) "文件夹" else "文件"}") },
            text = { Text(if (f.isDir) "将从设备删除文件夹「${f.name}」及其中全部内容，此操作不可撤销。" else "将从设备删除「${f.name}」，此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = { deleteFile("$currentPath/${f.name}".replace("//", "/"), f.name); deleteConfirmFile = null }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteConfirmFile = null }) { Text("取消") } })
    }

    // 删除确认（批量）
    if (showBatchDeleteConfirm) {
        GlassDialog(onDismissRequest = { showBatchDeleteConfirm = false }, title = { Text("批量删除") },
            text = { Text("确定删除 ${selectedFiles.size} 个文件/文件夹吗？将从设备删除（文件夹含其中全部内容），此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    val targets = selectedFiles.toList(); showBatchDeleteConfirm = false
                    targets.forEach { deleteFile("$currentPath/${it.name}".replace("//", "/"), it.name) }
                    multiSelectMode = false; selectedFiles.clear()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") } })
    }

    // 预览对话框
    previewFile?.let { f ->
        GlassDialog(onDismissRequest = { previewFile = null; previewContent = null },
            title = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp) },
            text = {
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    when {
                        previewContent == null || previewContent == "loading" -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        previewContent!!.startsWith("image:") -> {
                            val dev = selectedDevice
                            if (dev != null) {
                                var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
                                LaunchedEffect(previewContent) {
                                    imageBytes = withContext(Dispatchers.IO) { fetchFsBytes(dev.address, dev.token, previewContent!!.removePrefix("image:")) }
                                }
                                val bytes = imageBytes
                                if (bytes != null) {
                                    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                    if (bmp != null) {
                                        androidx.compose.foundation.Image(bitmap = bmp.asImageBitmap(), contentDescription = f.name,
                                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Fit)
                                    } else Text("无法解码图片")
                                } else CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                            }
                        }
                        else -> {
                            Text(previewContent ?: "", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                                modifier = Modifier.verticalScroll(rememberScrollState()))
                        }
                    }
                }
            },
            confirmButton = { if (previewContent != "loading" && previewContent != null && !previewContent!!.startsWith("image:")) TextButton(onClick = { previewFile = null; previewContent = null }) { Text("关闭") } },
            dismissButton = { TextButton(onClick = { previewFile = null; previewContent = null }) { Text("关闭") } })
    }

    // 详情对话框
    showDetailsFile?.let { f ->
        val fp = "$currentPath/${f.name}".replace("//", "/")
        var details by remember { mutableStateOf<JSONObject?>(null) }
        LaunchedEffect(f) { details = withContext(Dispatchers.IO) { fsInfo(selectedDevice!!.address, selectedDevice!!.token, fp) } }
        GlassDialog(onDismissRequest = { showDetailsFile = null }, title = { Text("文件详情") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val d = details
                if (d == null) CircularProgressIndicator(modifier = Modifier.padding(16.dp))
                else {
                    DetailRow("名称", d.optString("name")); DetailRow("路径", d.optString("path"))
                    DetailRow("类型", if (d.optBoolean("is_dir")) "文件夹" else "文件")
                    DetailRow("大小", formatSize(d.optLong("size", 0)))
                    DetailRow("修改时间", formatTime(d.optLong("mtime", 0)))
                    DetailRow("读取权限", if (d.optBoolean("readable")) "可读" else "不可读")
                    d.optString("mime", "").takeIf { it.isNotBlank() }?.let { DetailRow("MIME", it) }
                }
            }
        }, confirmButton = { TextButton(onClick = { showDetailsFile = null }) { Text("关闭") } })
    }

    // 新建文件夹
    if (showNewFolderDialog) { var name by remember { mutableStateOf("") }; GlassDialog(onDismissRequest = { showNewFolderDialog = false }, title = { Text("新建文件夹") },
        text = { GlassTextField(value = name, onValueChange = { name = it }, placeholder = "文件夹名称", modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { if (name.isNotBlank()) { createFolder(name); showNewFolderDialog = false } }) { Text("创建") } },
        dismissButton = { TextButton(onClick = { showNewFolderDialog = false }) { Text("取消") } }) }

    // 重命名
    showRenameDialog?.let { f -> var newName by remember { mutableStateOf(f.name) }; GlassDialog(onDismissRequest = { showRenameDialog = null }, title = { Text("重命名") },
        text = { GlassTextField(value = newName, onValueChange = { newName = it }, placeholder = "新名称", modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { if (newName.isNotBlank() && newName != f.name) { renameFile("$currentPath/${f.name}".replace("//","/"), newName); showRenameDialog = null } }) { Text("确认") } },
        dismissButton = { TextButton(onClick = { showRenameDialog = null }) { Text("取消") } }) }

    // 跨设备分享
    if (showShareDialog) shareFile?.let { f ->
        val httpDevices = devices.filter { it.channel == "HTTP" && it.address != selectedDevice?.address }
        GlassDialog(onDismissRequest = { showShareDialog = false; shareFile = null }, title = { Text("分享「${f.name}」到...") }, text = {
            if (httpDevices.isEmpty()) Text("没有其他可用设备")
            else Column { httpDevices.forEach { dev ->
                Row(modifier = Modifier.fillMaxWidth().clickable {
                    showShareDialog = false; shareFile = null
                    val dev2 = selectedDevice!!
                    scope.launch {
                        try {
                            Toast.makeText(context, "正在分享到 ${dev.name}...", Toast.LENGTH_SHORT).show()
                            withContext(Dispatchers.IO) {
                                val bytes = fetchFsBytes(dev2.address, dev2.token, "$currentPath/${f.name}".replace("//","/"))
                                fsUpload(dev.address, dev.token, "/storage/emulated/0/Download/${f.name}", bytes)
                            }
                            Toast.makeText(context, "已分享到 ${dev.name}", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) { Toast.makeText(context, "分享失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                    }
                }.padding(12.dp)) { Column { Text(dev.name, style = MaterialTheme.typography.bodyMedium); Text(dev.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                Divider()
            } }
        }, confirmButton = {}, dismissButton = { TextButton(onClick = { showShareDialog = false; shareFile = null }) { Text("取消") } })
    }

    // 设置
    if (showSettings) {
        val dev = selectedDevice; var rootInput by remember { mutableStateOf(config.rootPath) }; var hiddenInput by remember { mutableStateOf(config.showHidden) }
        var editShortcuts by remember { mutableStateOf(config.shortcuts.toMutableList()) }; var addingShortcut by remember { mutableStateOf(false) }
        var newPathInput by remember { mutableStateOf("") }; var newLabelInput by remember { mutableStateOf("") }
        GlassDialog(onDismissRequest = { showSettings = false }, title = { Text("${dev?.name ?: "设备"} 文件设置") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("起始目录", style = MaterialTheme.typography.labelMedium)
                GlassTextField(value = rootInput, onValueChange = { rootInput = it }, placeholder = "留空使用默认", modifier = Modifier.fillMaxWidth())
                Text("连接后自动进入的目录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Divider()
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) { Text("显示隐藏文件", style = MaterialTheme.typography.bodyMedium); Text("以 . 开头的文件和目录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Switch(checked = hiddenInput, onCheckedChange = { hiddenInput = it })
                }
                Divider()
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("快捷路径", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = { addingShortcut = true }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Add, "添加", modifier = Modifier.size(18.dp)) }
                }
                editShortcuts.forEachIndexed { idx, (path, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(60.dp))
                        Text(path, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { editShortcuts = editShortcuts.toMutableList().apply { removeAt(idx) } }, modifier = Modifier.size(24.dp)) { Icon(Icons.Default.Close, "删除", modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                if (addingShortcut) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        GlassTextField(value = newLabelInput, onValueChange = { newLabelInput = it }, placeholder = "名称", modifier = Modifier.width(70.dp))
                        GlassTextField(value = newPathInput, onValueChange = { newPathInput = it }, placeholder = "路径", modifier = Modifier.weight(1f))
                        IconButton(onClick = { if (newPathInput.isNotBlank()) { editShortcuts = editShortcuts.toMutableList().apply { add(newPathInput to (newLabelInput.ifBlank { newPathInput.substringAfterLast("/") })) }; newPathInput = ""; newLabelInput = ""; addingShortcut = false } }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.CheckCircle, "确认", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp)) }
                    }
                }
                Divider(); Text("下载保存位置", style = MaterialTheme.typography.labelMedium); Text("Download/PyAssist/", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
            }
        }, confirmButton = { TextButton(onClick = { val c = DeviceFileConfig(rootInput.trim(), editShortcuts.toList(), hiddenInput, config.sortMode, config.sortAsc); dev?.let { saveConfig(it, c) }; if (selectedDevice != null) files = sortFiles(filterFiles(files)); showSettings = false }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("取消") } })
    }

    // 全屏预览（视频/音频/PDF）— 覆盖在 RemoteFileScreen 上方，返回时状态不丢失
    fullPreviewFile?.let { f ->
        BackHandler { fullPreviewFile = null }
        val dev = selectedDevice ?: return@let
        val fullPath = "$currentPath/${f.name}".replace("//", "/")
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            FilePreviewScreen(
                deviceHost = dev.address, deviceToken = dev.token,
                filePath = fullPath, fileName = f.name, fileSize = f.size,
                onBack = { fullPreviewFile = null }
            )
        }
    }
}

// ---------- 子组件 ----------

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text("$label: ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(70.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}

@Composable
private fun DownloadItem(task: DownloadTask) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(task.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            when (task.status) { DownloadTask.Status.DOWNLOADING -> Text("${formatSize(task.downloadedBytes)} / ${formatSize(task.totalBytes)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant); DownloadTask.Status.DONE -> Icon(Icons.Default.CheckCircle, "完成", tint = StatusColors.success, modifier = Modifier.size(16.dp)); DownloadTask.Status.FAILED -> Icon(Icons.Default.Close, "失败", tint = StatusColors.danger, modifier = Modifier.size(16.dp)) }
        }
        if (task.status == DownloadTask.Status.DOWNLOADING) LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth().height(4.dp).padding(top = 2.dp), trackColor = MaterialTheme.colorScheme.surfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(name: String, isDir: Boolean, size: String, mtime: String, multiSelect: Boolean, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(vertical = 6.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (multiSelect) Checkbox(checked = selected, onCheckedChange = { onClick() }, modifier = Modifier.size(24.dp).padding(end = 4.dp))
        Icon(
            if (isDir) Icons.Default.List else Icons.Default.List,
            contentDescription = null,
            tint = if (isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 8.dp).size(18.dp)
        )
        Text(name, style = MaterialTheme.typography.bodyMedium, fontFamily = if (isDir) FontFamily.Default else FontFamily.Monospace, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (size.isNotBlank()) Text(size, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(64.dp))
        if (mtime.isNotBlank()) Text(mtime, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------- API（统一走 data/FsApiClient，以下为保持调用点不变的薄封装） ----------

data class FileInfo(val name: String, val size: Long, val isDir: Boolean, val mtime: Long)
data class FsListResult(val ok: Boolean, val path: String, val files: List<FileInfo>, val error: String)

private fun fetchFsList(host: String, token: String, path: String): FsListResult {
    val r = FsApiClient.list(host, token, path)
    return FsListResult(r.ok, r.path, r.files.map { FileInfo(it.name, it.size, it.isDir, it.mtime) }, r.error)
}

private fun fetchFsDownloadWithProgress(host: String, token: String, path: String, output: java.io.OutputStream, onProgress: (Long, Long) -> Unit) =
    FsApiClient.download(host, token, path, output, onProgress)

private fun fetchFsBytes(host: String, token: String, path: String): ByteArray = FsApiClient.getBytes(host, token, path)

private fun fetchFsText(host: String, token: String, path: String): String = fetchFsBytes(host, token, path).toString(Charsets.UTF_8)

private fun fsInfo(host: String, token: String, path: String): JSONObject? = FsApiClient.info(host, token, path)

private fun fsDelete(host: String, token: String, path: String) = FsApiClient.post(host, token, "/api/fs/delete", JSONObject().put("path", path))
private fun fsRename(host: String, token: String, path: String, newName: String) = FsApiClient.post(host, token, "/api/fs/rename", JSONObject().put("path", path).put("new_name", newName))
private fun fsMkdir(host: String, token: String, path: String) = FsApiClient.post(host, token, "/api/fs/mkdir", JSONObject().put("path", path))
private fun fsMove(host: String, token: String, src: String, dst: String, copy: Boolean) = FsApiClient.post(host, token, "/api/fs/move", JSONObject().put("src", src).put("dst", dst).put("copy", copy))

private fun fsUpload(host: String, token: String, path: String, data: ByteArray): Boolean =
    FsApiClient.upload(host, token, path, data.inputStream(), data.size.toLong())

private fun formatSize(b: Long) = when { b < 1024 -> "$b B"; b < 1024*1024 -> "${b/1024} KB"; b < 1024*1024*1024 -> String.format("%.1f MB", b/1024.0/1024); else -> String.format("%.1f GB", b/1024.0/1024/1024) }
private fun formatTime(m: Long) = if (m == 0L) "" else SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(Date(m))
