package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Ubuntu 行式终端页（P3）：长活 bash 会话（UbuntuTerminalSession @Singleton 持有，离开保留、
 * 回来重连全量回放）——等宽滚动输出区 + 底部输入行（回车发送）+ 历史 / Ctrl+C / 关闭会话。
 * 不支持 vim/nano/htop 等全屏 TUI（无 tty），页面顶部说明条明示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UbuntuTerminalScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val term = remember { entryPoint.ubuntuTerminalSession() }
    val output by term.output.collectAsState()
    var input by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }

    // 进页即确保会话拉起（幂等；未就绪时输出区有提示行）
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { term.ensureStarted() } }

    fun send() {
        val c = input.trim()
        if (c.isEmpty()) return
        input = ""
        term.send(c)
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "Ubuntu 终端", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            SettingsContentScope {
                // 说明条：行式终端的能力边界
                SettingsCard {
                    Text(
                        "行式终端：不支持 vim/nano/htop 等全屏 TUI；cd 与环境变量随会话保持；" +
                            "离开页面会话保留，回来自动重连",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
            // 输出区（等宽 + 自动滚底，weight 吃满剩余高度；直接 ContentCard 与 SettingsCard 同材质）
            com.pyassist.ui.theme.ContentCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                shape = MaterialTheme.shapes.medium
            ) {
                val outScroll = rememberScrollState()
                LaunchedEffect(output) { outScroll.scrollTo(outScroll.maxValue) }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(outScroll)
                ) {
                    SelectionContainer {
                        Text(
                            output.ifEmpty { "（暂无输出）" },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
            SettingsContentScope {
                // 输入行（回车/发送按钮发命令）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("输入命令，回车发送") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { send() }, enabled = input.isNotBlank()) { Text("发送") }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                ) {
                    TextButton(onClick = { showHistory = true }) { Text("历史") }
                    TextButton(onClick = { term.interrupt() }, enabled = term.alive) { Text("Ctrl+C") }
                    TextButton(onClick = { term.close() }, enabled = term.alive) { Text("关闭会话") }
                }
            }
        }
    }

    // ─── 命令历史 ───
    if (showHistory) {
        val items = remember(term.history.list()) { term.history.list().asReversed().take(30) }
        GlassDialog(
            onDismissRequest = { showHistory = false },
            title = { Text("命令历史") },
            text = {
                if (items.isEmpty()) {
                    Text("（暂无历史）")
                } else {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        items.forEach { cmd ->
                            Text(
                                cmd,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        input = cmd
                                        showHistory = false
                                    }
                                    .padding(vertical = 6.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showHistory = false }) { Text("关闭") } }
        )
    }
}
