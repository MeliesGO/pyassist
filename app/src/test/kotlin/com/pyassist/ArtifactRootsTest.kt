package com.pyassist

import com.pyassist.data.ArtifactRoots
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 产物 outbox 根解析用例：新落点 `<ws>/artifacts/outbox`，旧 `<ws>/outbox` 与 files/workspace/outbox 只读兜底。 */
class ArtifactRootsTest {

    @Test
    fun `默认根候选去重 新落点优先`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(filesDir, "workspace")   // 默认根
        val cands = ArtifactRoots.candidates(filesDir, ws, 42)
        // 默认根下 <ws>/outbox 与 files/workspace/outbox 同路径 → 去重后两个候选
        assertEquals(2, cands.size)
        assertEquals(File(ws, "artifacts/outbox/42"), cands[0])
        assertEquals(File(ws, "outbox/42"), cands[1])
    }

    @Test
    fun `自定义根三候选 旧根兜底链完整`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(tmp, "sdcard/PyAssist").apply { mkdirs() }   // 自定义根
        val cands = ArtifactRoots.candidates(filesDir, ws, 7)
        assertEquals(
            listOf(
                File(ws, "artifacts/outbox/7"),
                File(ws, "outbox/7"),
                File(filesDir, "workspace/outbox/7")
            ),
            cands
        )
    }

    @Test
    fun `resolveDir 新根优先 旧根兜底 全无不返回`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(tmp, "sdcard/PyAssist").apply { mkdirs() }
        // 全无 → null
        assertNull(ArtifactRoots.resolveDir(filesDir, ws, 1))
        // 只有旧 files/workspace/outbox → 兜底命中
        File(filesDir, "workspace/outbox/1").mkdirs()
        assertEquals(File(filesDir, "workspace/outbox/1"), ArtifactRoots.resolveDir(filesDir, ws, 1))
        // <ws>/outbox（P0/P1 时代）优先于 files 旧根
        File(ws, "outbox/1").mkdirs()
        assertEquals(File(ws, "outbox/1"), ArtifactRoots.resolveDir(filesDir, ws, 1))
        // 新落点最优先
        File(ws, "artifacts/outbox/1").mkdirs()
        assertEquals(File(ws, "artifacts/outbox/1"), ArtifactRoots.resolveDir(filesDir, ws, 1))
    }

    @Test
    fun `resolveFile 逐文件跨根兜底`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(tmp, "sdcard/PyAssist").apply { mkdirs() }
        // 新根有 a.txt，旧根有 b.txt 与同名 c.txt（新根 c.txt 胜）
        File(ws, "artifacts/outbox/9").mkdirs()
        File(ws, "artifacts/outbox/9/a.txt").writeText("new-a")
        File(ws, "artifacts/outbox/9/c.txt").writeText("new-c")
        File(filesDir, "workspace/outbox/9").mkdirs()
        File(filesDir, "workspace/outbox/9/b.txt").writeText("old-b")
        File(filesDir, "workspace/outbox/9/c.txt").writeText("old-c")

        assertEquals("new-a", ArtifactRoots.resolveFile(filesDir, ws, 9, "a.txt")?.readText())
        assertEquals("old-b", ArtifactRoots.resolveFile(filesDir, ws, 9, "b.txt")?.readText())
        assertEquals("new-c", ArtifactRoots.resolveFile(filesDir, ws, 9, "c.txt")?.readText())
        assertNull(ArtifactRoots.resolveFile(filesDir, ws, 9, "none.txt"))
        // 写入落点恒为新根
        assertEquals(File(ws, "artifacts/outbox/9"), ArtifactRoots.outboxDir(ws, 9))
    }

    // ─── outbox 生命周期：孤儿判定 + 背压（纯函数） ───

    @Test
    fun `孤儿判定 logId 不在存活集合即删`() {
        val e1 = ArtifactRoots.OutboxEntry(File("/x/1"), 1, 100)
        val e2 = ArtifactRoots.OutboxEntry(File("/x/2"), 2, 200)
        val e3 = ArtifactRoots.OutboxEntry(File("/x/3"), 3, 300)
        val orphans = ArtifactRoots.selectOrphans(listOf(e1, e2, e3), setOf(1L, 3L))
        assertEquals(listOf(e2), orphans)
        // 全存活 → 无孤儿；全不存活 → 全孤儿
        assertTrue(ArtifactRoots.selectOrphans(listOf(e1, e2), setOf(1L, 2L)).isEmpty())
        assertEquals(2, ArtifactRoots.selectOrphans(listOf(e1, e2), emptySet()).size)
    }

    @Test
    fun `背压 目录数闸保留最新 删最旧`() {
        val newest = ArtifactRoots.OutboxEntry(File("/x/3"), 3, mtime = 300, bytes = 10)
        val mid = ArtifactRoots.OutboxEntry(File("/x/2"), 2, mtime = 200, bytes = 10)
        val oldest = ArtifactRoots.OutboxEntry(File("/x/1"), 1, mtime = 100, bytes = 10)
        val over = ArtifactRoots.selectOverCap(listOf(oldest, mid, newest), maxDirs = 2, maxBytes = 1_000_000)
        assertEquals(listOf(oldest), over)   // 保留最新 2，最旧出局
    }

    @Test
    fun `背压 字节闸新到旧贪心 累计超限的出局`() {
        val newest = ArtifactRoots.OutboxEntry(File("/x/3"), 3, mtime = 300, bytes = 60)
        val mid = ArtifactRoots.OutboxEntry(File("/x/2"), 2, mtime = 200, bytes = 50)
        val oldest = ArtifactRoots.OutboxEntry(File("/x/1"), 1, mtime = 100, bytes = 40)
        // 预算 100：留 60（新）→ 50 会到 110 超限跳过 → 40 累计 100 留下；mid 出局
        val over = ArtifactRoots.selectOverCap(listOf(oldest, mid, newest), maxDirs = 10, maxBytes = 100)
        assertEquals(listOf(mid), over)
    }

    @Test
    fun `背压 双闸均未触及则不删`() {
        val a = ArtifactRoots.OutboxEntry(File("/x/1"), 1, 100, bytes = 10)
        val b = ArtifactRoots.OutboxEntry(File("/x/2"), 2, 200, bytes = 10)
        assertTrue(ArtifactRoots.selectOverCap(listOf(a, b), maxDirs = 500, maxBytes = 1_000_000).isEmpty())
    }

    // ─── outbox 生命周期：清理 IO（临时目录集成） ───

    @Test
    fun `cleanupOutbox 跨根删孤儿 保留存活 忽略非数字目录`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(tmp, "sdcard/PyAssist").apply { mkdirs() }
        // 新根：logId 1/2 存活，3 孤儿；非数字目录 tmp 不动
        for (id in listOf(1, 2, 3)) {
            File(ws, "artifacts/outbox/$id").mkdirs()
            File(ws, "artifacts/outbox/$id/a.txt").writeText("x")
        }
        File(ws, "artifacts/outbox/tmp").mkdirs()
        // 旧兜底根：logId 4 孤儿
        File(filesDir, "workspace/outbox/4").mkdirs()
        File(filesDir, "workspace/outbox/4/b.txt").writeText("y")

        val removed = ArtifactRoots.cleanupOutbox(filesDir, ws, keepLogIds = setOf(1L, 2L))
        assertEquals(2, removed)   // 3 + 4
        assertTrue(File(ws, "artifacts/outbox/1").isDirectory)
        assertTrue(File(ws, "artifacts/outbox/2").isDirectory)
        assertFalse(File(ws, "artifacts/outbox/3").exists())
        assertFalse(File(filesDir, "workspace/outbox/4").exists())
        assertTrue(File(ws, "artifacts/outbox/tmp").isDirectory)   // 非数字名跳过
        // 幂等：再清返回 0
        assertEquals(0, ArtifactRoots.cleanupOutbox(filesDir, ws, setOf(1L, 2L)))
    }

    @Test
    fun `cleanupOutbox 存活目录超目录闸删最旧`() {
        val tmp = createTempDir("art")
        val filesDir = File(tmp, "files").apply { mkdirs() }
        val ws = File(tmp, "ws").apply { mkdirs() }
        // 三个存活目录，mtime 递增（1 最旧 → 3 最新）
        for (id in listOf(1, 2, 3)) {
            val d = File(ws, "artifacts/outbox/$id").apply { mkdirs() }
            File(d, "a.txt").writeText("x")
            d.setLastModified(id * 1000L)
        }
        val removed = ArtifactRoots.cleanupOutbox(filesDir, ws, setOf(1L, 2L, 3L), maxDirs = 2)
        assertEquals(1, removed)
        assertFalse(File(ws, "artifacts/outbox/1").exists())   // 最旧出局
        assertTrue(File(ws, "artifacts/outbox/2").isDirectory)
        assertTrue(File(ws, "artifacts/outbox/3").isDirectory)
    }
}
