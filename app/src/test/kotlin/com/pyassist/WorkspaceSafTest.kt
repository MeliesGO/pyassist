package com.pyassist

import com.pyassist.data.FileWorkspaceIo
import com.pyassist.data.SafRootMapper
import com.pyassist.data.WorkspaceManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SAF 自选目录纯逻辑用例：tree uri→绝对路径映射两态 + SAF 伪路径约定 + File 门面通道行为。 */
class WorkspaceSafTest {

    // ─── treeDocumentId → 绝对路径候选（能映射/不能映射两态） ───

    @Test
    fun `内置存储 primary 卷映射到 emulated 0`() {
        assertEquals(
            listOf("/storage/emulated/0/Documents/PyAssist"),
            SafRootMapper.candidatesForDocId("primary:Documents/PyAssist")
        )
        // 根目录（无相对路径）
        assertEquals(listOf("/storage/emulated/0"), SafRootMapper.candidatesForDocId("primary:"))
        // 大小写不敏感
        assertEquals(
            listOf("/storage/emulated/0/Download"),
            SafRootMapper.candidatesForDocId("PRIMARY:Download")
        )
    }

    @Test
    fun `可移动卷按卷名映射 home 与空输入不可映射`() {
        assertEquals(listOf("/storage/1234-5678/Docs"), SafRootMapper.candidatesForDocId("1234-5678:Docs"))
        // 文档提供器 home 目录无稳定映射 → 回落 SAF 通道
        assertTrue(SafRootMapper.candidatesForDocId("home:Documents").isEmpty())
        assertTrue(SafRootMapper.candidatesForDocId("").isEmpty())
        assertTrue(SafRootMapper.candidates(null).isEmpty())
    }

    @Test
    fun `mapToPath 候选都不存在且无父目录可建时回落 null（SAF 通道兜底）`() {
        // JVM 环境无 /storage 树，primary 候选必不存在 → null（两态中的「映射不了」态）
        assertNull(SafRootMapper.mapToPath("primary:PyAssistNoSuchDir/Sub"))
        assertNull(SafRootMapper.mapToPath("home:Documents"))
        assertNull(SafRootMapper.mapToPath(null))
    }

    // ─── SAF 伪路径约定（登记行 customPath 形态：/saf/<族>/<名>） ───

    @Test
    fun `伪路径前缀与拆分约定`() {
        assertEquals("/saf/", WorkspaceManager.SAF_PATH_PREFIX)
        val pseudo = WorkspaceManager.SAF_PATH_PREFIX + "scripts/天气.py"
        assertTrue(pseudo.startsWith("/saf/"))
        val rest = pseudo.removePrefix("/saf/")
        assertEquals("scripts", rest.substringBefore('/'))
        assertEquals("天气.py", rest.substringAfter('/', ""))
        // 普通绝对路径不含伪前缀（真实工作区路径不会被误判为 SAF 行）
        assertFalse("/sdcard/Documents/PyAssist/scripts/天气.py".startsWith("/saf/"))
        // 伪路径 File 名称语义正常（计划器 nameWithoutExtension 依赖）
        assertEquals("天气", File(pseudo).nameWithoutExtension)
        assertEquals("py", File(pseudo).extension)
    }

    // ─── File 门面通道行为（与 SAF 通道同一接口语义，兜底面门的参照实现） ───

    @Test
    fun `FileWorkspaceIo 列目录只出文件 读写改名删除闭环`() {
        val root = createTempDir("wsio")
        val io = FileWorkspaceIo(root)
        io.writeText("scripts", "a.py", "# @uuid u1\nprint(1)")
        io.writeText("scripts", "b.js", "x()")
        File(root, "scripts/sub").mkdirs()   // 子目录不应入列表
        File(root, "scripts/sub/inner.py").writeText("y")

        assertEquals(listOf("a.py", "b.js"), io.list("scripts").map { it.name }.sorted())
        assertEquals(listOf("# @uuid u1", "print(1)"), io.readHead("scripts", "a.py", 2))
        assertEquals("x()", io.readText("scripts", "b.js"))
        // 重名去重（-2 递增）
        assertEquals("a-2.py", io.uniqueName("scripts", "a", "py"))
        assertEquals("c.py", io.uniqueName("scripts", "c", "py"))
        // 改名 + realFile
        assertTrue(io.rename("scripts", "b.js", "c.js"))
        assertEquals(File(root, "scripts/c.js"), io.realFile("scripts", "c.js"))
        // 删除
        assertTrue(io.delete("scripts", "c.js"))
        assertFalse(io.delete("scripts", "c.js"))
        assertEquals(listOf("a.py"), io.list("scripts").map { it.name })
        // 不存在目录按空表（不崩）
        assertTrue(io.list("nosuch").isEmpty())
    }
}
