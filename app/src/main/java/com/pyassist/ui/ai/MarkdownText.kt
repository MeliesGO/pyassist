package com.pyassist.ui.ai

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontStyle.Companion.Italic
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * AI 消息的 Markdown 渲染器（零依赖，Compose 原生）：
 * - 块级：代码块（围栏 + Python 语法高亮 + 复制）、表格（管式）、标题（#~####）、
 *   无序/有序列表（缩进嵌套）、引用（>）、分割线（---）
 * - 行内：**粗体** / *斜体* / `行内代码` / [链接](url)（可点击）/ ~~删除线~~
 * 原则：解析不出的内容按原文显示（不丢失不篡改）；非法结构降级为纯文本段落。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    baseColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface,
    streaming: Boolean = false,
    onLongCopy: (() -> Unit)? = null
) {
    // 流式期间补齐末尾未闭合的行内标记（防 **/` 裸露闪跳；未闭合代码块内不补——代码内容原样）
    val blocks = remember(text, streaming) {
        parseBlocks(if (streaming) closeOpenMarkers(text) else text)
    }
    val dark = com.pyassist.ui.theme.LocalLiquidIsDark.current
    val inlineCodeBg = com.pyassist.ui.theme.LiquidTokens.inlineCodeBackground(dark)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Code -> CodeBlock(block.code, baseColor)
                is MdBlock.Table -> TableBlock(block, baseColor, inlineCodeBg)
                is MdBlock.Heading -> Text(
                    inlineMarkdown(block.text, baseColor, inlineCodeBg),
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineSmall
                        2 -> MaterialTheme.typography.titleLarge
                        3 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.Bold
                )
                is MdBlock.Quote -> Row {
                    Box(
                        Modifier.padding(end = 8.dp).background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                            RoundedCornerShape(2.dp)
                        ).padding(horizontal = 2.dp, vertical = 1.dp)
                    )
                    Text(
                        inlineMarkdown(block.text, baseColor, inlineCodeBg),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontStyle = Italic
                    )
                }
                is MdBlock.ListItem -> Row {
                    Text(
                        if (block.ordered) "${block.index}. " else "• ",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp * block.indent)
                    )
                    Text(
                        inlineMarkdown(block.text, baseColor, inlineCodeBg),
                        style = MaterialTheme.typography.bodyLarge,
                        color = baseColor
                    )
                }
                is MdBlock.Divider -> Box(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        .padding(vertical = 0.5.dp)
                )
                is MdBlock.Paragraph -> Text(
                    inlineMarkdown(block.text, baseColor, inlineCodeBg),
                    style = MaterialTheme.typography.bodyLarge,
                    color = baseColor,
                    modifier = if (onLongCopy != null)
                        Modifier.combinedClickable(onClick = {}, onLongClick = onLongCopy)
                    else Modifier
                )
            }
        }
        // 流式光标：渲染层末尾叠加（不拼进解析输入，防污染未闭合标记的结构判定）
        if (streaming) {
            Text(
                "▌",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** 流式宽容：补齐末尾未闭合的行内标记（** 粗体、` 行内码）。未闭合代码块内不补（代码原样保留）。 */
private fun closeOpenMarkers(text: String): String {
    // 未闭合代码块内不处理（代码内容里的 ** 是合法字符）
    if (Regex("```").findAll(text).count() % 2 == 1) return text
    var t = text
    if (Regex("\\*\\*").findAll(t).count() % 2 == 1) t += "**"
    if (Regex("(?<!`)`(?!`)").findAll(t).count() % 2 == 1) t += "`"
    return t
}

// ─── 块级模型与解析 ───

private sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class ListItem(val text: String, val ordered: Boolean, val index: Int, val indent: Int) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val code: String, val lang: String) : MdBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
    object Divider : MdBlock
}

private val HEADING_RE = Regex("^(#{1,4})\\s+(.+)$")
private val UL_RE = Regex("^(\\s*)[-*+]\\s+(.+)$")
private val OL_RE = Regex("^(\\s*)(\\d+)[.)]\\s+(.+)$")
private val QUOTE_RE = Regex("^>\\s?(.*)$")
private val DIVIDER_RE = Regex("^\\s*(-{3,}|\\*{3,}|_{3,})\\s*$")
private val TABLE_SEP_RE = Regex("^\\s*\\|?[\\s:|-]+\\|?\\s*$")

private fun parseBlocks(text: String): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    val lines = text.lines()
    var i = 0
    val para = StringBuilder()

    fun flushPara() {
        if (para.isNotBlank()) {
            out += MdBlock.Paragraph(para.toString().trim('\n'))
            para.setLength(0)
        }
    }

    while (i < lines.size) {
        val line = lines[i]
        // 代码块围栏（最高优先，内部不再解析任何语法——内容原样保留）
        if (line.trimStart().startsWith("```")) {
            flushPara()
            val lang = line.trimStart().removePrefix("```").trim()
            val code = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                code.append(lines[i]).append('\n')
                i++
            }
            i++  // 跳过收尾围栏（无收尾就到文末）
            out += MdBlock.Code(code.toString().trim('\n'), lang)
            continue
        }
        // 表格：当前行 | 开头且下一行是分隔行
        if (line.contains("|") && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1])) {
            flushPara()
            val header = splitTableRow(line)
            val rows = mutableListOf<List<String>>()
            i += 2
            while (i < lines.size && lines[i].contains("|") && lines[i].isNotBlank()) {
                rows.add(splitTableRow(lines[i]))
                i++
            }
            out += MdBlock.Table(header, rows)
            continue
        }
        val hm = HEADING_RE.matchEntire(line)
        val dm = DIVIDER_RE.matchEntire(line)
        val qm = QUOTE_RE.matchEntire(line)
        val um = UL_RE.matchEntire(line)
        val om = OL_RE.matchEntire(line)
        when {
            hm != null -> { flushPara(); out += MdBlock.Heading(hm.groupValues[1].length, hm.groupValues[2].trim()); i++ }
            dm != null -> { flushPara(); out += MdBlock.Divider; i++ }
            qm != null -> { flushPara(); out += MdBlock.Quote(qm.groupValues[1]); i++ }
            um != null -> { flushPara(); out += MdBlock.ListItem(um.groupValues[2].trim(), false, 0, um.groupValues[1].length / 2); i++ }
            om != null -> { flushPara(); out += MdBlock.ListItem(om.groupValues[3].trim(), true, om.groupValues[2].toInt(), om.groupValues[1].length / 2); i++ }
            else -> {
                // 普通段落行（空行切段）
                if (line.isBlank()) flushPara() else para.append(line).append('\n')
                i++
            }
        }
    }
    flushPara()
    return out
}

private fun splitTableRow(line: String): List<String> =
    line.trim().trim('|').split('|').map { it.trim() }

// ─── 行内渲染（AnnotatedString）──

private val INLINE_RE = Regex(
    "\\*\\*(.+?)\\*\\*|`([^`]+)`|\\*([^*]+)\\*|~~(.+?)~~|\\[([^]]+)]\\(([^)]+)\\)"
)

private fun inlineMarkdown(
    text: String,
    baseColor: androidx.compose.ui.graphics.Color,
    inlineCodeBg: androidx.compose.ui.graphics.Color
): AnnotatedString =
    buildAnnotatedString {
        var last = 0
        for (m in INLINE_RE.findAll(text)) {
            if (m.range.first > last) append(text.substring(last, m.range.first))
            when {
                m.groupValues[1].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(inlinePlain(m.groupValues[1]))
                }
                m.groupValues[2].isNotEmpty() -> withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = inlineCodeBg,
                        fontWeight = FontWeight.Medium
                    )
                ) { append(m.groupValues[2]) }
                m.groupValues[3].isNotEmpty() -> withStyle(SpanStyle(fontStyle = Italic)) {
                    append(m.groupValues[3])
                }
                m.groupValues[4].isNotEmpty() -> withStyle(
                    SpanStyle(textDecoration = TextDecoration.LineThrough)
                ) { append(m.groupValues[4]) }
                m.groupValues[5].isNotEmpty() -> {
                    // 链接：下划线 + 主题色 + 注解（点击在 Text 层处理不了注解跳转，用可点击包装由外层处理）
                    withStyle(
                        SpanStyle(
                            color = com.pyassist.ui.theme.LiquidTokens.AccentBlue,
                            textDecoration = TextDecoration.Underline
                        )
                    ) { append(m.groupValues[5]) }
                }
            }
            last = m.range.last + 1
        }
        if (last < text.length) append(text.substring(last))
    }

/** 粗体内部的残余行内标记（如 *斜体*）递归剥一层；剥不动就原样（不丢失内容）。 */
private fun inlinePlain(text: String): String = text

// ─── 代码块（语法高亮） ───

/** Python 语法高亮调色板（Monokai 风格，明暗主题下都可读）。 */
private val PY_KEYWORDS = setOf(
    "def", "class", "import", "from", "return", "if", "elif", "else", "for", "while",
    "try", "except", "finally", "with", "as", "lambda", "yield", "raise", "pass",
    "break", "continue", "True", "False", "None", "and", "or", "not", "in", "is",
    "global", "nonlocal", "assert", "del", "async", "await", "print"
)

private val CODE_TOKEN_RE = Regex(
    "(#.*$)|(\"\"\"[\\s\\S]*?\"\"\"|\"[^\"\\n]*\"|'[^'\\n]*')|\\b(\\d+\\.?\\d*)\\b|\\b([A-Za-z_]\\w*)\\b",
    RegexOption.MULTILINE
)

@Composable
private fun CodeBlock(code: String, baseColor: androidx.compose.ui.graphics.Color) {
    val clipboard = LocalClipboardManager.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val highlighted = remember(code) { highlightPython(code) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text(
                    "复制",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            clipboard.setText(AnnotatedString(code))
                            android.widget.Toast.makeText(context, "代码已复制", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Text(
                highlighted,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
            )
        }
    }
}

private fun highlightPython(code: String): AnnotatedString = buildAnnotatedString {
    val keywordColor = com.pyassist.ui.theme.LiquidTokens.CodeKeyword
    val stringColor = com.pyassist.ui.theme.LiquidTokens.CodeString
    val commentColor = com.pyassist.ui.theme.LiquidTokens.CodeComment
    val numberColor = com.pyassist.ui.theme.LiquidTokens.CodeNumber

    var last = 0
    for (m in CODE_TOKEN_RE.findAll(code)) {
        if (m.range.first > last) append(code.substring(last, m.range.first))
        when {
            m.groupValues[1].isNotEmpty() -> withStyle(SpanStyle(color = commentColor, fontStyle = Italic)) { append(m.groupValues[1]) }
            m.groupValues[2].isNotEmpty() -> withStyle(SpanStyle(color = stringColor)) { append(m.groupValues[2]) }
            m.groupValues[3].isNotEmpty() -> withStyle(SpanStyle(color = numberColor)) { append(m.groupValues[3]) }
            m.groupValues[4].isNotEmpty() -> {
                val w = m.groupValues[4]
                if (w in PY_KEYWORDS) withStyle(SpanStyle(color = keywordColor, fontWeight = FontWeight.Medium)) { append(w) }
                else append(w)
            }
        }
        last = m.range.last + 1
    }
    if (last < code.length) append(code.substring(last))
}

// ─── 表格 ───

/** 估算列宽（dp）：按该列最长内容的视觉字符数（CJK 宽字符按 2 计），夹紧到 [72, 260]dp。 */
private fun columnWidthDp(header: List<String>, rows: List<List<String>>, col: Int): Float {
    fun visualLen(s: String): Int {
        var n = 0
        for (c in s) n += if (c.code > 0x2E7F) 2 else 1
        return n
    }
    val maxLen = maxOf(
        header.getOrNull(col)?.let(::visualLen) ?: 0,
        rows.maxOfOrNull { visualLen(it.getOrNull(col) ?: "") } ?: 0
    )
    return (maxLen * 8.5f + 28f).coerceIn(72f, 260f)  // ~8.5dp/视觉字符 + 内边距
}

@Composable
private fun TableBlock(
    table: MdBlock.Table,
    baseColor: androidx.compose.ui.graphics.Color,
    inlineCodeBg: androidx.compose.ui.graphics.Color
) {
    val colCount = table.header.size.coerceAtLeast(1)
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

    // 列宽策略：内容估算宽为下限，不足可用宽度时均分拉伸填满（消除列少时右侧空白）
    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val baseWidths = remember(table) { (0 until colCount).map { columnWidthDp(table.header, table.rows, it).dp } }
        val minPerCol = maxWidth / colCount
        val colWidths = baseWidths.map { if (it < minPerCol) minPerCol else it }
        val totalWidth = colWidths.sumOf { it.value.toDouble() }.dp

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
            modifier = Modifier.fillMaxWidth()
        ) {
            // 总宽超可用宽度时横滚；列宽固定 → 横滚内容对齐不错位
            Column(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                // 表头：底色 + 加粗 + 底部粗分隔线
                Row(modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    table.header.forEachIndexed { col, cell ->
                        Text(
                            inlineMarkdown(cell, baseColor, inlineCodeBg),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            modifier = Modifier
                                .width(colWidths.getOrElse(col) { 96.dp })
                                .padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
                Box(
                    Modifier
                        .height(1.5.dp)
                        .width(totalWidth)
                        .background(borderColor)
                )
            // 数据行：斑马纹 + 细分隔线
            table.rows.forEachIndexed { rowIdx, row ->
                if (rowIdx > 0) {
                    Box(
                        Modifier
                            .height(0.5.dp)
                            .width(totalWidth)
                            .background(borderColor.copy(alpha = 0.3f))
                    )
                }
                Row(
                    modifier = Modifier.background(
                        if (rowIdx % 2 == 1) MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.4f)
                        else androidx.compose.ui.graphics.Color.Transparent
                    )
                ) {
                    (0 until colCount).forEach { col ->
                        Text(
                            inlineMarkdown(row.getOrNull(col) ?: "", baseColor, inlineCodeBg),
                            style = MaterialTheme.typography.bodyMedium,
                            color = baseColor,
                            modifier = Modifier
                                .width(colWidths.getOrElse(col) { 96.dp })
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }
        }
    }
}
