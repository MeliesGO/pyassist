package com.pyassist

import com.pyassist.data.ScriptRepository
import com.pyassist.webapp.listEditableFiles
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JS 脚本收编 + WebApp 文件选择器的纯逻辑用例。 */
class JsLibraryTest {

    @Test
    fun `语言与扩展名映射契约`() {
        // ExecutionBus 按此后缀分流（.js → 无头 WebView 引擎），改名即破契约
        assertEquals("py", ScriptRepository.extOf(ScriptRepository.LANG_PYTHON))
        assertEquals("js", ScriptRepository.extOf(ScriptRepository.LANG_JS))
        assertEquals("py", ScriptRepository.extOf("未知语言"))   // 未知一律回落 py
    }

    @Test
    fun `JS 模板含宿主 API 提示且不引用 Python`() {
        assertTrue(ScriptRepository.DEFAULT_JS_TEMPLATE.contains("pyassist.notify"))
        assertFalse(ScriptRepository.DEFAULT_JS_TEMPLATE.contains("import"))
    }

    @Test
    fun `状态读取正确解码转义（含引号的 JSON 值不被读烂）`() {
        // 血泪回归：trim('"') 读法会把 JSON 串值读成带 \" 的废串（3D 天气格式化曾因此崩）
        val f = File(createTempDir(), "webapp_t.json")
        f.writeText("""{"values": {"weather_raw": "{\"days\": [1, 2]}", "plain": "x", "num": 42}}""")
        val v = com.pyassist.webapp.WebAppStore.readStateValues(f)
        assertEquals("{\"days\": [1, 2]}", v["weather_raw"])
        assertEquals("x", v["plain"])
        assertEquals("42", v["num"])
    }

    @Test
    fun `WebApp 文件选择器只收文本文件且跳过二进制`() {
        val dir = createTempDir()
        File(dir, "index.js").writeText("// js")
        File(dir, "manifest.json").writeText("{}")
        File(dir, "py").mkdirs()
        File(dir, "py/hello.py").writeText("print(1)")
        File(dir, "assets").mkdirs()
        File(dir, "assets/logo.png").writeBytes(byteArrayOf(0x1, 0x2))   // 二进制不收
        File(dir, "big.txt").writeBytes(ByteArray(600 * 1024))          // 超大不收
        val files = listEditableFiles(dir)
        assertEquals(listOf("index.js", "manifest.json", "py/hello.py"), files)
    }
}
