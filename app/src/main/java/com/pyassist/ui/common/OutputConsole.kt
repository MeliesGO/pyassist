package com.pyassist.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.ui.settings.SettingsCard

/**
 * 输出控制台（服务管家 / MCP 客户端 / Ubuntu 工具 / Ubuntu 环境四页「输出」区的单一来源）：
 * [OutputConsoleState] 负责逐行追加与 100KB 截头（防 OOM 兜底）；[OutputConsole] 负责渲染——
 * SettingsCard 玻璃卡内嵌自动滚底、可长按选中复制的等宽 11sp 文本，空内容显示占位文案。
 */

/** 输出文本状态 holder：append 逐行追加，总量封顶 100KB、超长截头保尾。 */
class OutputConsoleState {
    var text by mutableStateOf("")
        private set

    /** 追加一行（首行不带换行）；合并后超 100KB 时截头并补「早期输出已截断」提示行。 */
    fun append(line: String) {
        text = (if (text.isEmpty()) line else "$text\n$line").let {
            if (it.length > MAX_CHARS) "…（早期输出已截断）\n" + it.takeLast(MAX_CHARS) else it
        }
    }

    /** 清空全部输出。 */
    fun clear() {
        text = ""
    }

    private companion object {
        const val MAX_CHARS = 100_000
    }
}

/** 在组合中记住一个 [OutputConsoleState]（作用域语义同原页面的 remember mutableStateOf）。 */
@Composable
fun rememberOutputConsoleState(): OutputConsoleState = remember { OutputConsoleState() }

/**
 * 输出区渲染：玻璃卡 + 内容变化自动滚底 + SelectionContainer 可选中 + 等宽 11sp。
 * [minHeight]/[maxHeight] 参数化各页高度区间（默认 120–360dp；服务管家页传 60–240dp）。
 */
@Composable
fun OutputConsole(
    text: String,
    modifier: Modifier = Modifier,
    minHeight: Dp = 120.dp,
    maxHeight: Dp = 360.dp
) {
    SettingsCard {
        val outScroll = rememberScrollState()
        LaunchedEffect(text) { outScroll.scrollTo(outScroll.maxValue) }
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = minHeight, max = maxHeight)
                .verticalScroll(outScroll)
        ) {
            SelectionContainer {
                Text(
                    text.ifEmpty { "（暂无输出）" },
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
}
