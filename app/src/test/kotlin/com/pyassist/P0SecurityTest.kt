package com.pyassist

import com.pyassist.trigger.manual.IntentAuth
import com.pyassist.webapp.WebAppBridge
import com.pyassist.webapp.WebAppLoader
import com.pyassist.webapp.WebAppStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0 安全热修单测：Intent 凭证校验、WebApp 桥 token 常量时间比较、WebIDE 文件根围栏。 */
class P0SecurityTest {

    @Test
    fun `Intent 凭证常量时间比较`() {
        assertTrue(IntentAuth.tokenMatches("abc123", "abc123"))
        assertFalse(IntentAuth.tokenMatches("abc123", "abc124"))
        assertFalse(IntentAuth.tokenMatches("abc123", ""))
        assertFalse(IntentAuth.tokenMatches("", "abc123"))
        assertFalse(IntentAuth.tokenMatches(null, "abc123"))
        assertFalse(IntentAuth.tokenMatches("abc123", null))
    }

    @Test
    fun `WebApp 桥凭证校验`() {
        assertTrue(WebAppBridge.tokenMatches("bridge-tok", "bridge-tok"))
        assertFalse(WebAppBridge.tokenMatches("bridge-tok", "other"))
        assertFalse(WebAppBridge.tokenMatches("bridge-tok", ""))
        assertFalse(WebAppBridge.tokenMatches("", ""))
    }

    @Test
    fun `WebApp 壳注入桥 token 且 helper 携带 token 调用原生桥`() {
        val html = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t"), emptyMap(), null, "tok-xyz"
        )
        assertTrue(html.contains("""window.__PYASSIST_BRIDGE_TOKEN="tok-xyz";"""))
        assertTrue(html.contains("__PyAssistNative.invoke(window.__PYASSIST_BRIDGE_TOKEN || '', id, method"))
        // 未传 token 的旧壳（测试默认）仍注入空串凭证，桥侧 fail-closed
        val bare = WebAppLoader.buildShell(WebAppStore.Manifest(name = "t"), emptyMap())
        assertTrue(bare.contains("""window.__PYASSIST_BRIDGE_TOKEN="";"""))
    }

    @Test
    fun `WebIDE 文件路径根围栏`() {
        val root = java.nio.file.Files.createTempDirectory("fsfence").toFile()
        File(root, "docs/a.txt").apply { parentFile?.mkdirs(); writeText("x") }
        val resolved = com.pyassist.webide.WebIdeServer.resolveFsPath("/", root)
        assertEquals(root.canonicalFile, resolved)
        assertEquals(root.canonicalFile, com.pyassist.webide.WebIdeServer.resolveFsPath("~", root))
        assertEquals(
            File(root, "docs/a.txt").canonicalFile,
            com.pyassist.webide.WebIdeServer.resolveFsPath("~/docs/a.txt", root)
        )
        assertEquals(
            File(root, "docs").canonicalFile,
            com.pyassist.webide.WebIdeServer.resolveFsPath("docs", root)
        )
        assertEquals(
            File(root, "docs/a.txt").canonicalFile,
            com.pyassist.webide.WebIdeServer.resolveFsPath(File(root, "docs/a.txt").absolutePath, root)
        )
        // 越界：.. 穿越 / 外部绝对路径 / 无关系统路径一律拒
        assertNull(com.pyassist.webide.WebIdeServer.resolveFsPath("../outside", root))
        assertNull(com.pyassist.webide.WebIdeServer.resolveFsPath("docs/../../etc/passwd", root))
        assertNull(com.pyassist.webide.WebIdeServer.resolveFsPath("/etc/passwd", root))
        assertNull(com.pyassist.webide.WebIdeServer.resolveFsPath("~/../outside", root))
    }
}
