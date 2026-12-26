package com.pyassist

import com.pyassist.webide.WebIdeServer
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web IDE WebApp 容器编辑面单测：appId/相对路径消毒、容器内校验、文本文件清单过滤（读/写共用的纯函数）。 */
class WebIdeWebAppTest {

    @Test
    fun `相对路径消毒（合法放行 穿越与非法类型拒收）`() {
        assertEquals("index.js", WebIdeServer.sanitizeWebAppRel("index.js"))
        assertEquals("src/pages/Home.js", WebIdeServer.sanitizeWebAppRel("src/pages/Home.js"))
        assertEquals("src/pages/Home.js", WebIdeServer.sanitizeWebAppRel("src\\pages\\Home.js"))  // 反斜杠归一
        assertEquals("manifest.json", WebIdeServer.sanitizeWebAppRel("/manifest.json"))          // 前导斜杠归一
        for (bad in listOf("../evil.py", "a/../../evil.py", "src//x.js", "./x.js", "x/./y.js",
            "evil.sh", "noext", "assets/logo.png", "", "  ")) {
            assertNull("应拒收：$bad", WebIdeServer.sanitizeWebAppRel(bad))
        }
        assertNull(WebIdeServer.sanitizeWebAppRel(null))
    }

    @Test
    fun `容器目录解析（仅 webapps 直接子目录）`() {
        val filesDir = createTempDir()
        File(filesDir, "webapps/天气").mkdirs()
        assertEquals("天气", WebIdeServer.webAppDir(filesDir, "天气")?.name)
        for (bad in listOf("不存在", "a/b", "..", "../x", "", "  ")) {
            assertNull("应拒收：$bad", WebIdeServer.webAppDir(filesDir, bad))
        }
        assertNull(WebIdeServer.webAppDir(filesDir, null))
    }

    @Test
    fun `读写目标解析（容器内 canonical 校验）`() {
        val filesDir = createTempDir()
        val dir = File(filesDir, "webapps/天气").apply { mkdirs() }
        val f = WebIdeServer.webAppFile(filesDir, "天气", "src/app.js")!!
        assertTrue(f.path.startsWith(dir.canonicalPath + File.separator))
        // 消毒层挡住的穿越，webAppFile 同样拒收
        assertNull(WebIdeServer.webAppFile(filesDir, "天气", "../webapps/其他/index.js"))
        assertNull(WebIdeServer.webAppFile(filesDir, "天气", "py/x.exe"))
        assertNull(WebIdeServer.webAppFile(filesDir, "不存在", "index.js"))
    }

    @Test
    fun `文本文件清单（跳 logs 与二进制超大文件 按路径排序）`() {
        val dir = createTempDir()
        File(dir, "index.js").writeText("x")
        File(dir, "src/pages").mkdirs()
        File(dir, "src/pages/Home.js").writeText("x")
        File(dir, "py").mkdirs()
        File(dir, "py/hello.py").writeText("x")
        File(dir, "logs").mkdirs()
        File(dir, "logs/runtime.log").writeText("x")                          // 运行日志不进编辑面
        File(dir, "assets").mkdirs()
        File(dir, "assets/logo.png").writeBytes(byteArrayOf(1, 2, 3))         // 二进制不进编辑面
        File(dir, "big.js").writeBytes(ByteArray(WebIdeServer.WEBAPP_FILE_MAX + 1))  // 超 2MB 不进
        assertEquals(
            listOf("index.js", "py/hello.py", "src/pages/Home.js"),
            WebIdeServer.listWebAppTextFiles(dir).map { it.first }
        )
    }
}
