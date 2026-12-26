package com.pyassist.engine

/**
 * 运行输出 traceback 定位器（纯函数）：从 Python stderr 合并输出里解析出错行号与错误摘要，
 * 供运行输出面板/日志详情页「跳到出错行」使用。兼容 \r\n 换行。
 */
object ErrorLocator {

    /** traceback 栈帧行：`File "<...>", line N`（文件名任意、容忍内部转义）。 */
    private val FRAME_RE = Regex("""File "(?:[^"\\]|\\.)*", line (\d+)""")

    /**
     * 出错行号（1-based）：取**最后一个**栈帧——traceback 自外向内展开，
     * 末帧才是抛错点（首帧是入口 `File "<string>"`）。无 traceback 返回 null。
     */
    fun lineOf(output: String): Int? =
        FRAME_RE.findAll(output).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    /**
     * 错误摘要：traceback 最后一行非空文本（如 "NameError: name 'x' is not defined"）。
     * 无 traceback（[lineOf] 为 null）返回 null；末行只剩 "Traceback (most recent call last):"
     * 头（异常行被 100KB 截断吃掉）时回退到末帧行，避免摘要显示无信息头部。
     */
    fun summaryOf(output: String): String? {
        if (lineOf(output) == null) return null
        val lines = output.lineSequence()
            .map { it.trimEnd('\r').trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Traceback (most recent call last)") }
            .toList()
        return lines.lastOrNull()
    }
}
