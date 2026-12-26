package com.pyassist.ui.workspace

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 工作区文件查看页：只读（等宽字体 + 行号；大文件只读前 200KB 并标注截断）。
 * .py/.js 给「转为脚本」（拷贝登记进脚本库，原文件保留）；删除按钮二次确认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFileScreen(
    relPath: String,
    onBack: () -> Unit,
    viewModel: WorkspaceViewModel = hiltViewModel()
) {
    val content by viewModel.fileContent.collectAsState()
    val context = LocalContext.current
    var showConvert by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    val convertible = languageOfExt(relPath.substringAfterLast('.', "")) != null

    LaunchedEffect(relPath) { viewModel.loadFile(relPath) }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = relPath.substringAfterLast('/'),
                onBack = onBack,
                actions = {
                    if (convertible) {
                        TextButton(onClick = { showConvert = true }) { Text("转为脚本") }
                    }
                    GlassIconButton(onClick = { showDelete = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "删除",
                            tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Text(
                relPath,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
            content?.let { (text, truncated) ->
                if (truncated) {
                    Text(
                        "大文件只显示前 200KB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                ) {
                    Text(
                        // 行号前缀（与 pyext/workspace.py read_file 同式 "N | "）
                        text.lines().mapIndexed { i, ln -> "%4d | %s".format(i + 1, ln) }
                            .joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            } ?: Text(
                "加载中…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        }
    }

    // 转为脚本（拷贝登记：名称/描述/分组）
    if (showConvert) {
        var name by remember { mutableStateOf(relPath.substringAfterLast('/').substringBeforeLast('.')) }
        var desc by remember { mutableStateOf("") }
        var folder by remember { mutableStateOf("") }
        GlassDialog(
            onDismissRequest = { showConvert = false },
            title = { Text("转为脚本") },
            text = {
                Column {
                    Text(
                        "内容复制进脚本库，原文件保留在工作区",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("脚本名称") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = desc, onValueChange = { desc = it },
                        label = { Text("描述（可选）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    OutlinedTextField(
                        value = folder, onValueChange = { folder = it },
                        label = { Text("分组文件夹（可选）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        viewModel.convertToScript(relPath, name, desc, folder) { msg ->
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                        showConvert = false
                    }
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showConvert = false }) { Text("取消") } }
        )
    }

    // 删除确认
    if (showDelete) {
        GlassDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("删除文件「${relPath.substringAfterLast('/')}」？") },
            text = { Text("此操作不可撤销（工作区 UI 直删不留快照）。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(relPath) { msg ->
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                    showDelete = false
                    onBack()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("取消") } }
        )
    }
}
