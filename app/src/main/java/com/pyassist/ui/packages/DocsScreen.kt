package com.pyassist.ui.packages

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * pyext/pyassist API 文档页（包管理页入口的子页面）：全屏展示 assets/pyassist_skill.md，
 * 等宽字体、可滚动、可复制；内容从 assets 异步加载。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // 异步读 assets（IO 线程），null = 加载中
    val content by produceState<String?>(initialValue = null) {
        value = withContext(Dispatchers.IO) {
            try {
                context.assets.open("pyassist_skill.md").bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                "加载文档失败：${e.message}"
            }
        }
    }
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "pyext/pyassist API 文档",
                onBack = onBack
            )
        }
    ) { padding ->
        SelectionContainer(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(16.dp)
        ) {
            Text(
                content ?: "加载中…",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}
