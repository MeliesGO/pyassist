package com.pyassist.ui.tools

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.pyassist.data.FsApiClient
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// ---------- 文件类型分类 ----------

private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "svg", "ico", "tiff")
private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "flv", "wmv", "m4v", "3gp")
private val AUDIO_EXTS = setOf("mp3", "wav", "flac", "ogg", "aac", "wma", "m4a", "opus")
private val TEXT_EXTS = setOf(
    "txt", "log", "json", "xml", "csv", "tsv", "md", "rst",
    "py", "kt", "java", "js", "ts", "jsx", "tsx", "html", "css", "scss", "less",
    "sh", "bash", "zsh", "bat", "cmd", "ps1",
    "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "env",
    "c", "cpp", "h", "hpp", "go", "rs", "swift", "rb", "php", "lua", "r",
    "sql", "graphql", "dockerfile", "makefile", "gitignore", "editorconfig",
    "srt", "vtt", "ass", "lrc"
)
private val PDF_EXTS = setOf("pdf")

private fun getFileExt(name: String): String = name.substringAfterLast('.', "").lowercase()

private fun getFileType(name: String): String {
    val ext = getFileExt(name)
    return when {
        ext in IMAGE_EXTS -> "image"
        ext in VIDEO_EXTS -> "video"
        ext in AUDIO_EXTS -> "audio"
        ext in TEXT_EXTS || name.startsWith(".") && ext.isEmpty() -> "text"
        ext in PDF_EXTS -> "pdf"
        else -> "unknown"
    }
}

// ---------- 预览页面 ----------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilePreviewScreen(
    deviceHost: String,
    deviceToken: String,
    filePath: String,
    fileName: String,
    fileSize: Long,
    onBack: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fileType = getFileType(fileName)

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = fileName,
                onBack = onBack,
                actions = {
                    TextButton(onClick = {
                        // 下载到本地（协程内执行；页面销毁后 scope 取消，不再写盘后弹 Toast）
                        Toast.makeText(context, "正在下载 $fileName…", Toast.LENGTH_SHORT).show()
                        scope.launch {
                            try {
                                val dest = withContext(Dispatchers.IO) { downloadToLocal(deviceHost, deviceToken, filePath, fileName) }
                                Toast.makeText(context, "已下载: $dest", Toast.LENGTH_LONG).show()
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { Toast.makeText(context, "下载失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                        }
                    }) { Text("下载") }
                }
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (fileType) {
                "image" -> ImagePreview(deviceHost, deviceToken, filePath)
                "text" -> TextPreview(deviceHost, deviceToken, filePath)
                "video" -> VideoPreview(context, deviceHost, deviceToken, filePath)
                "audio" -> AudioPreview(context, deviceHost, deviceToken, filePath, fileName)
                "pdf" -> PdfPreview(context, deviceHost, deviceToken, filePath, fileName)
                else -> UnsupportedPreview(fileName, fileSize)
            }
        }
    }
}

// ---------- 图片预览（支持缩放/拖拽） ----------

@Composable
private fun ImagePreview(host: String, token: String, path: String) {
    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var error by remember { mutableStateOf("") }
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(path) {
        imageBytes = null; error = ""
        try {
            imageBytes = withContext(Dispatchers.IO) { fetchBytes(host, token, path) }
        } catch (e: Exception) { error = e.message ?: "加载失败" }
    }

    if (error.isNotBlank()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error, color = MaterialTheme.colorScheme.error)
        }
    } else if (imageBytes == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    } else {
        val bmp = remember(imageBytes) { BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes!!.size) }
        if (bmp != null) {
            Box(
                modifier = Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.5f, 5f)
                            offsetX += pan.x
                            offsetY += pan.y
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale, scaleY = scale,
                            translationX = offsetX, translationY = offsetY
                        ),
                    contentScale = ContentScale.Fit
                )
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("无法解码图片")
            }
        }
    }
}

// ---------- 文本/代码预览 ----------

@Composable
private fun TextPreview(host: String, token: String, path: String) {
    var content by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(path) {
        content = null; error = ""
        try {
            val bytes = withContext(Dispatchers.IO) { fetchBytes(host, token, path) }
            // 限制预览大小（前 200KB）
            val text = bytes.toString(Charsets.UTF_8)
            content = if (text.length > 200_000) text.take(200_000) + "\n\n... (文件过大，已截断)" else text
        } catch (e: Exception) { error = e.message ?: "读取失败" }
    }

    if (error.isNotBlank()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error, color = MaterialTheme.colorScheme.error)
        }
    } else if (content == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    } else {
        val scrollState = rememberScrollState()
        Box(
            modifier = Modifier.fillMaxSize()
                // 语义深色代码区（跟随主题，不写死 Catppuccin 色值）
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(12.dp)
        ) {
            Text(
                text = content!!,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.verticalScroll(scrollState)
            )
        }
    }
}

// ---------- ExoPlayer 工厂（带认证头） ----------

private fun createExoPlayer(context: Context, url: String, token: String): ExoPlayer {
    val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
        .setDefaultRequestProperties(mapOf("Authorization" to "Bearer $token"))
    val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(httpFactory)
    return ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .build()
        .apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
        }
}

// ---------- 视频预览（ExoPlayer 流式播放） ----------

@Composable
private fun VideoPreview(context: Context, host: String, token: String, path: String) {
    var exoPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(path) {
        exoPlayer?.release(); exoPlayer = null; error = ""
        try {
            val url = withContext(Dispatchers.IO) { buildUrl(host, token, path) }
            exoPlayer = createExoPlayer(context, url, token)
        } catch (e: Exception) { error = e.message ?: "加载失败" }
    }

    // 离开时释放播放器（用 var 捕获最新引用，不依赖 recomposition）
    DisposableEffect(Unit) {
        onDispose {
            // 延迟释放，避免与 PlayerView 生命周期冲突
            exoPlayer?.let { p ->
                p.stop()
                p.release()
            }
        }
    }

    when {
        error.isNotBlank() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error, color = MaterialTheme.colorScheme.error)
        }
        exoPlayer == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

// ---------- 音频预览（ExoPlayer + 进度条） ----------

@Composable
private fun AudioPreview(context: Context, host: String, token: String, path: String, fileName: String) {
    var exoPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(path) {
        exoPlayer?.release(); exoPlayer = null; error = ""
        try {
            val url = withContext(Dispatchers.IO) { buildUrl(host, token, path) }
            exoPlayer = createExoPlayer(context, url, token)
        } catch (e: Exception) { error = e.message ?: "加载失败" }
    }

    var isPlaying by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0L) }
    var duration by remember { mutableStateOf(0L) }

    // 进度更新
    LaunchedEffect(exoPlayer) {
        val player = exoPlayer ?: return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(500)
            isPlaying = player.isPlaying
            position = player.currentPosition
            duration = player.duration.coerceAtLeast(1)
        }
    }

    DisposableEffect(Unit) { onDispose { exoPlayer?.let { it.stop(); it.release() } } }

    if (error.isNotBlank()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(error, color = MaterialTheme.colorScheme.error) }
        return
    }
    if (exoPlayer == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(fileName, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(32.dp))

        if (duration > 0) {
            LinearProgressIndicator(
                progress = { position.toFloat() / duration.toFloat() },
                modifier = Modifier.fillMaxWidth().height(6.dp),
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatDuration(position), fontSize = 12.sp, color = Color.Gray)
                Text(formatDuration(duration), fontSize = 12.sp, color = Color.Gray)
            }
        }

        Spacer(Modifier.height(24.dp))

        // 播放/暂停
        TextButton(onClick = {
            exoPlayer?.let { if (it.isPlaying) it.pause() else it.play() }
        }) {
            Text(if (isPlaying) "⏸ 暂停" else "▶ 播放", fontSize = 20.sp)
        }
    }
}

// ---------- PDF 预览（下载到缓存 + 系统查看器） ----------

@Composable
private fun PdfPreview(context: Context, host: String, token: String, path: String, fileName: String) {
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(path) {
        loading = true; error = ""
        try {
            val bytes = withContext(Dispatchers.IO) { fetchBytes(host, token, path) }
            val cacheFile = File(context.cacheDir, fileName)
            cacheFile.writeBytes(bytes)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", cacheFile
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            loading = false
        } catch (e: Exception) {
            error = e.message ?: "无法打开 PDF"
            loading = false
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text("正在下载 PDF…")
            }
            error.isNotBlank() -> Text(error, color = MaterialTheme.colorScheme.error)
            else -> Text("已在外部应用打开", color = Color.Gray)
        }
    }
}

// ---------- 不支持预览 ----------

@Composable
private fun UnsupportedPreview(fileName: String, fileSize: Long) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.List,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(16.dp))
            Text(fileName, style = MaterialTheme.typography.titleMedium)
            Text(formatSize(fileSize), color = Color.Gray)
            Spacer(Modifier.height(16.dp))
            Text("不支持预览此文件类型", color = Color.Gray)
            Text("请使用「下载」按钮保存到本地后打开", color = Color.Gray, fontSize = 12.sp)
        }
    }
}

// ---------- 工具函数（/api/fs 请求统一走 data/FsApiClient） ----------

/** 远端下载完整 URL（ExoPlayer 用；端口探测带缓存，认证头由播放器侧加）。 */
private fun buildUrl(host: String, token: String, path: String): String = FsApiClient.downloadUrl(host, token, path)

/**
 * 拉取文件全部字节；首次失败时清端口缓存重探测再试一次（应对设备换端口），
 * 仍失败则抛出保留原始原因的异常（网络异常/超时/HTTP 状态码，不再统一误报 404）。
 */
private fun fetchBytes(host: String, token: String, path: String): ByteArray =
    try { FsApiClient.getBytes(host, token, path) }
    catch (e: Exception) { FsApiClient.invalidate(host); FsApiClient.getBytes(host, token, path) }

/** 下载到 Download/PyAssist/ 并返回目标绝对路径；须在 Dispatchers.IO 上调用。 */
private fun downloadToLocal(host: String, token: String, path: String, name: String): String {
    val bytes = fetchBytes(host, token, path)
    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PyAssist")
    dir.mkdirs()
    val dest = File(dir, name)
    dest.writeBytes(bytes)
    return dest.absolutePath
}

private fun formatSize(b: Long) = when {
    b < 1024 -> "$b B"; b < 1024 * 1024 -> "${b / 1024} KB"
    b < 1024 * 1024 * 1024 -> String.format("%.1f MB", b / 1024.0 / 1024)
    else -> String.format("%.1f GB", b / 1024.0 / 1024 / 1024)
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}
