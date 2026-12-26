package com.pyassist.trigger.manual

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import com.pyassist.ui.theme.GlassModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.data.db.ScriptEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * 分享内容载荷：文本或图片二选一。
 * type=text → text 有效；type=image → path（已落盘 workspace/shared 的绝对路径）与 mime 有效。
 */
data class SharePayload(
    val type: String,
    val text: String = "",
    val path: String = "",
    val mime: String = ""
) {
    companion object {
        const val TYPE_TEXT = "text"
        const val TYPE_IMAGE = "image"
    }
}

/** 分享菜单处理：解析 ACTION_SEND 文本/图片流，底部弹窗列出脚本供选择。 */
object ShareHandler {

    /** 从 ACTION_SEND intent 取分享文本；非文本分享或无文本返回 null。 */
    fun extractText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val type = intent.type ?: return null
        if (!type.startsWith("text/")) return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
    }

    /**
     * ACTION_SEND 带 EXTRA_STREAM（图片等二进制分享）：把流复制到 filesDir/workspace/shared/<时间戳>.<扩展名>。
     * workspace 即脚本工作目录（持久化），脚本经 extras["path"] 拿绝对路径后自行 open 读取。
     * @return 落盘成功的图片载荷；无流或复制失败返回 null。
     */
    suspend fun saveStream(ctx: Context, intent: Intent?): SharePayload? = withContext(Dispatchers.IO) {
        if (intent?.action != Intent.ACTION_SEND) return@withContext null
        // 版本分流取流：API 33+ 用带类型的新 API，旧版本用已弃用重载（Deprecation 抑制）
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri == null) return@withContext null
        val mime = intent.type
            ?: runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
            ?: "application/octet-stream"
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: uri.lastPathSegment?.substringAfterLast('.', "")?.takeIf { it.length in 1..5 }
            ?: "bin"
        // contentResolver 覆盖 content:// 与带授权的 file://；裸 file:// 读不了时按路径直接读兜底
        var input: InputStream? = null
        try {
            input = ctx.contentResolver.openInputStream(uri)
        } catch (_: Exception) {
        }
        if (input == null) {
            val p = uri.path
            if (p != null) {
                try {
                    input = File(p).inputStream()
                } catch (_: Exception) {
                }
            }
        }
        if (input == null) return@withContext null
        val dir = File(ctx.filesDir, "workspace/shared").apply { mkdirs() }
        val out = File(dir, "${System.currentTimeMillis()}.$ext")
        val ok = runCatching {
            input.use { src -> out.outputStream().use { dst -> src.copyTo(dst) } }
        }.isSuccess
        if (!ok) {
            out.delete()
            return@withContext null
        }
        SharePayload(SharePayload.TYPE_IMAGE, path = out.absolutePath, mime = mime)
    }
}

/** 分享/选中文本目标选择底部弹窗：显示内容摘要 + 全部脚本列表，点选后回调 onPick。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareScriptPickerSheet(
    summary: String,
    scripts: List<ScriptEntity>,
    onPick: (ScriptEntity) -> Unit,
    onDismiss: () -> Unit,
    title: String = "用脚本处理分享内容"
) {
    GlassModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
            )
        }
        if (scripts.isEmpty()) {
            Text(
                "还没有脚本，请先在 PyAssist 里新建",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        } else {
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                items(scripts, key = { it.id }) { script ->
                    ListItem(
                        headlineContent = { Text(script.name) },
                        supportingContent = { Text("运行 ${script.runCount} 次") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(script) }
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
