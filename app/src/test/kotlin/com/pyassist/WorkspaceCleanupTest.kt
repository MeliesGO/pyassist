package com.pyassist

import com.pyassist.data.WorkspaceCleanup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 旧位置残留清扫纯函数用例：已迁出才入选，未迁出/孤儿/杂散一律排除。 */
class WorkspaceCleanupTest {

    // ─── files/scripts 旧格式正文 ───

    @Test
    fun `脚本残留 已迁出才入选 customPath 空一律不动`() {
        val files = listOf("1.py", "2.js", "3.py", "天气.py", "README.md", "4.py")
        val rows = mapOf(
            1L to "/sdcard/PyAssist/scripts/天气.py",   // 已迁出（工作区文件存在）
            2L to "/sdcard/PyAssist/scripts/备份.js",    // 已迁出
            3L to "",                                     // 未迁出（旧格式行）→ 不动
            4L to "/sdcard/PyAssist/scripts/丢失.py"     // customPath 指向但文件失踪 → 不动
        )
        val exists = { p: String -> !p.contains("丢失") }
        assertEquals(
            listOf("1.py", "2.js"),
            WorkspaceCleanup.planScripts(files, rows, exists)
        )
        // 无 DB 行的同名文件（非数字名）与孤儿数字文件（5.py 无行）都不入选
        assertTrue(WorkspaceCleanup.planScripts(listOf("5.py"), rows, exists).isEmpty())
    }

    // ─── files/nodes 旧节点文件 ───

    @Test
    fun `节点残留 已迁出才入选 孤儿与未迁出不动`() {
        val legacy = "/data/files/nodes/"
        val files = listOf("1.py", "2.py", "3.py", "4.py", "note.txt")
        val rows = mapOf(
            1L to "/sdcard/PyAssist/nodes/天气.py",      // 已迁出
            2L to "/data/files/nodes/2.py",              // scriptPath 仍在旧目录（未迁出）→ 不动
            3L to "",                                     // 无正文路径 → 不动
            4L to "/sdcard/PyAssist/nodes/丢失.py"       // 目标失踪 → 不动
            // 5.py 不在 rows（孤儿）→ 不动
        )
        val exists = { p: String -> !p.contains("丢失") }
        assertEquals(
            listOf("1.py"),
            WorkspaceCleanup.planNodes(files + "5.py", rows, legacy, exists)
        )
        // 非 .py 文件不入选
        assertTrue(WorkspaceCleanup.planNodes(listOf("1.txt"), rows, legacy, exists).isEmpty())
    }

    // ─── files/webapps 旧容器 ───

    @Test
    fun `webapp 残留 uuid 命中工作区才入选 无 manifest 杂散目录不动`() {
        val legacy = mapOf(
            "weather" to "uuid-w",      // 工作区有同 uuid → 已迁入
            "clock" to "uuid-c",        // 工作区无 → 未迁入，不动
            "stray" to null,            // 无 manifest/uuid（杂散）→ 不动
            "empty" to ""               // uuid 空 → 不动
        )
        assertEquals(
            listOf("weather"),
            WorkspaceCleanup.planWebapps(legacy, setOf("uuid-w", "uuid-x"))
        )
        // 全不匹配 → 空
        assertTrue(WorkspaceCleanup.planWebapps(legacy, emptySet()).isEmpty())
    }
}
