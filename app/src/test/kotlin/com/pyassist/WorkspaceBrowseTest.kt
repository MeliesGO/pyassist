package com.pyassist

import com.pyassist.data.ScriptRepository
import com.pyassist.ui.workspace.languageOfExt
import com.pyassist.ui.workspace.listEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 工作区浏览纯逻辑用例：目录过滤排序规则 + 扩展名→脚本语言映射。 */
class WorkspaceBrowseTest {

    @Test
    fun `目录列表排除 snapshots 与隐藏项 目录在前按名称排序`() {
        val dir = createTempDir()
        File(dir, "zeta.py").writeText("z")
        File(dir, "Alpha").mkdirs()
        File(dir, "beta").mkdirs()
        File(dir, ".snapshots").mkdirs()           // 快照目录排除
        File(dir, ".git").mkdirs()                  // 隐藏目录排除
        File(dir, ".hidden.txt").writeText("h")     // 隐藏文件排除
        File(dir, "main.py").writeText("m")
        File(dir, "README.md").writeText("r")
        val names = listEntries(dir).map { it.name }
        assertEquals(listOf("Alpha", "beta", "main.py", "README.md", "zeta.py"), names)
        // 目录标记与大小
        val rows = listEntries(dir)
        assertTrue(rows.first { it.name == "Alpha" }.isDir)
        assertTrue(rows.first { it.name == "main.py" }.let { !it.isDir && it.size > 0 })
    }

    @Test
    fun `空目录与不存在目录返回空表`() {
        val dir = createTempDir()
        assertTrue(listEntries(dir).isEmpty())
        assertTrue(listEntries(File(dir, "nosuch")).isEmpty())
    }

    @Test
    fun `扩展名映射 仅 py 与 js 可转脚本`() {
        assertEquals(ScriptRepository.LANG_PYTHON, languageOfExt("py"))
        assertEquals(ScriptRepository.LANG_JS, languageOfExt("js"))
        assertEquals(ScriptRepository.LANG_JS, languageOfExt("JS"))   // 大小写不敏感
        assertNull(languageOfExt("jsx"))
        assertNull(languageOfExt("md"))
        assertNull(languageOfExt(""))
    }
}
