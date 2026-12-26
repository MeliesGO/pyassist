package com.pyassist

import com.pyassist.engine.ErrorLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ErrorLocator（报错→行号一键跳 P0）lineOf/summaryOf 纯函数契约用例。 */
class ErrorLocatorTest {

    private val singleFrame = """
        Traceback (most recent call last):
          File "<string>", line 12, in <module>
        NameError: name 'x' is not defined
    """.trimIndent()

    private val multiFrame = """
        正常输出一行
        Traceback (most recent call last):
          File "<string>", line 3, in <module>
          File "/data/files/scripts/a.py", line 20, in main
          File "/data/files/scripts/a.py", line 45, in helper
        ValueError: bad value
    """.trimIndent()

    @Test
    fun lineOf_singleFrame_takesLastFrame() {
        assertEquals(12, ErrorLocator.lineOf(singleFrame))
    }

    @Test
    fun lineOf_multiFrame_takesInnermostFrame() {
        // 末帧（内层）才是出错点，不是入口帧
        assertEquals(45, ErrorLocator.lineOf(multiFrame))
    }

    @Test
    fun lineOf_noTraceback_returnsNull() {
        assertNull(ErrorLocator.lineOf("hello world\n一切正常"))
        assertNull(ErrorLocator.lineOf(""))
        // 单行文件名带 "File" 字样但非 traceback 帧格式
        assertNull(ErrorLocator.lineOf("File not found: xxx"))
    }

    @Test
    fun lineOf_windowsLineEndings() {
        val crlf = singleFrame.replace("\n", "\r\n")
        assertEquals(12, ErrorLocator.lineOf(crlf))
        assertEquals("NameError: name 'x' is not defined", ErrorLocator.summaryOf(crlf))
    }

    @Test
    fun summaryOf_extractsLastNonEmptyLine() {
        assertEquals("NameError: name 'x' is not defined", ErrorLocator.summaryOf(singleFrame))
        assertEquals("ValueError: bad value", ErrorLocator.summaryOf(multiFrame))
    }

    @Test
    fun summaryOf_noTraceback_returnsNull() {
        assertNull(ErrorLocator.summaryOf("普通输出\n没有错误"))
    }

    @Test
    fun summaryOf_trailingBlankLines_ignored() {
        val out = singleFrame + "\n\n\r\n"
        assertEquals("NameError: name 'x' is not defined", ErrorLocator.summaryOf(out))
    }

    @Test
    fun summaryOf_truncatedHeader_fallbackToFrameLine() {
        // 100KB 截断把异常行吃掉：末行只剩 Traceback 头时回退到末帧行，不出无信息摘要
        val out = "Traceback (most recent call last):\n  File \"<string>\", line 7, in <module>\n"
        assertEquals("File \"<string>\", line 7, in <module>", ErrorLocator.summaryOf(out))
    }
}
