package com.pyassist.ui.devices

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.InboxItem
import com.pyassist.data.InboxStore
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 跨端产物收件箱（Step 42）：设备管理「能力调用」拿到的 artifacts 自动落盘在此；
 * 脚本侧 remote.call_file 的 save_dir 指到 workspace/inbox/ 下也会出现。
 * 图片给缩略图（点开全屏预览），其他文件给名称/大小/来源；支持逐条删除。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { InboxStore(context.applicationContext) }
    var items by remember { mutableStateOf<List<InboxItem>?>(null) }
    var preview by remember { mutableStateOf<InboxItem?>(null) }
    var deleteTarget by remember { mutableStateOf<InboxItem?>(null) }

    suspend fun reload() {
        items = withContext(Dispatchers.IO) { store.list() }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) { reload() }

    Scaffold(
        topBar = {
            LiquidTopBar(title = "收件箱", onBack = onBack)
        }
    ) { padding ->
        val list = items
        when {
            list == null -> Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) { CircularProgressIndicator() }

            list.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "暂无产物\n\n设备管理页调用能力返回的文件会自动存到这里；\n脚本里 remote.call_file 的 save_dir 指到 inbox/ 下也会出现在此。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(list, key = { it.file.absolutePath }) { item ->
                    InboxRow(
                        item = item,
                        onClick = { if (item.isImage) preview = item },
                        onDelete = { deleteTarget = item }
                    )
                }
            }
        }
    }

    // 图片全屏预览
    preview?.let { item ->
        GlassDialog(
            onDismissRequest = { preview = null },
            confirmButton = { TextButton(onClick = { preview = null }) { Text("关闭") } },
            text = {
                Column {
                    Text(
                        item.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val bmp by produceState<ImageBitmap?>(null, item.file.absolutePath) {
                        value = withContext(Dispatchers.IO) {
                            BitmapFactory.decodeFile(item.file.absolutePath)?.asImageBitmap()
                        }
                    }
                    bmp?.let {
                        Image(
                            bitmap = it,
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                    }
                }
            }
        )
    }

    deleteTarget?.let { item ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除产物") },
            text = { Text("确定删除「${item.name}」？") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    if (store.delete(item)) {
                        Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                    }
                    // 删除后直接重列（少量文件，重扫无压力）
                    preview = null
                    items = items?.filter { it.file.absolutePath != item.file.absolutePath }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 收件箱一行：图片缩略图/文件图标 + 名称 + 来源·大小·时间 + 删除钮。 */
@Composable
private fun InboxRow(item: InboxItem, onClick: () -> Unit, onDelete: () -> Unit) {
    ContentCard(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (item.isImage) {
                val bmp by produceState<ImageBitmap?>(null, item.file.absolutePath) {
                    value = withContext(Dispatchers.IO) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(item.file.absolutePath, bounds)
                        val sample = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 192)
                        BitmapFactory.decodeFile(
                            item.file.absolutePath,
                            BitmapFactory.Options().apply { inSampleSize = sample }
                        )?.asImageBitmap()
                    }
                }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.size(56.dp)
                ) {
                    bmp?.let {
                        Image(
                            bitmap = it,
                            contentDescription = item.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            } else {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.size(56.dp)
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            Icons.Default.List,
                            contentDescription = "文件",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(
                    buildString {
                        if (item.source.isNotBlank()) append(item.source).append(" · ")
                        append(formatSize(item.size)).append(" · ")
                        append(SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.mtime)))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}
