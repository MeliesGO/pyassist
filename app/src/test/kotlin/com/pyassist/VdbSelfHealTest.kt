package com.pyassist

import com.pyassist.api.VectorDbApi
import com.pyassist.engine.zvec.ZvecMigrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * zvec→SQLite 收编契约：损坏判定（只对确定性损坏放弃/隔离，lock 竞争留待重试）+
 * 旧库目录筛选（备份目录不得被当成待收编库，防 .corrupt.bak 被反复收编/套娃）。
 */
class VdbSelfHealTest {

    // ─── 损坏判定 ───

    @Test
    fun `recovery delete store failed 判为损坏`() {
        val t = RuntimeException("zvec open failed: open: 8 - recovery delete store failed, path: /x/del.0")
        assertTrue(VectorDbApi.isCorruptOpenError(t))
    }

    @Test
    fun `manifest 与 checksum 损坏判为损坏`() {
        assertTrue(VectorDbApi.isCorruptOpenError(RuntimeException("zvec open failed: open: manifest corrupted")))
        assertTrue(VectorDbApi.isCorruptOpenError(RuntimeException("zvec open failed: open: checksum mismatch on load")))
    }

    @Test
    fun `lock 竞争不判为损坏（多进程正常态，留待下次重试）`() {
        val t = RuntimeException("zvec open failed: lock held by another process")
        assertFalse(VectorDbApi.isCorruptOpenError(t))
    }

    @Test
    fun `无消息异常与无关异常不判为损坏`() {
        assertFalse(VectorDbApi.isCorruptOpenError(RuntimeException()))
        assertFalse(VectorDbApi.isCorruptOpenError(RuntimeException("network unreachable")))
    }

    // ─── 旧库目录筛选 ───

    @Test
    fun `旧库目录按固定顺序：主库 老语义库 分维库`() {
        val names = listOf("vdb.db", "zvec_vdb_sem_d1024", "files", "zvec_vdb", "zvec_vdb_sem", "zvec_vdb_sem_d512")
        assertEquals(
            listOf("zvec_vdb", "zvec_vdb_sem", "zvec_vdb_sem_d1024", "zvec_vdb_sem_d512"),
            ZvecMigrator.listLegacyDirs(names)
        )
    }

    @Test
    fun `备份目录不是待收编库`() {
        val names = listOf(
            "zvec_vdb.corrupt.bak", "zvec_vdb.corrupt.bak.1", "zvec_vdb_sem.prevrebuild",
            "zvec_vdb_sem_d1024.prevrebuild.1", "zvec_vdb_sem_dX", "zvec_vdb.quarantine_marker"
        )
        assertEquals(emptyList<String>(), ZvecMigrator.listLegacyDirs(names))
    }

    @Test
    fun `无旧库返回空`() {
        assertEquals(emptyList<String>(), ZvecMigrator.listLegacyDirs(listOf("vdb.db", "databases")))
        assertEquals(emptyList<String>(), ZvecMigrator.listLegacyDirs(emptyList()))
    }

    @Test
    fun `建库维度取自目录名 缺省 256`() {
        assertEquals(1024, ZvecMigrator.dimOfDirName("zvec_vdb_sem_d1024"))
        assertEquals(512, ZvecMigrator.dimOfDirName("zvec_vdb_sem_d512"))
        assertEquals(256, ZvecMigrator.dimOfDirName("zvec_vdb"))
        assertEquals(256, ZvecMigrator.dimOfDirName("zvec_vdb_sem"))
    }

    // ─── 残留清理候选（收编全部终态后才扫，防灭待收编数据） ───

    @Test
    fun `全部旧库终态 扫全部 zvec_vdb 原目录与隔离备份 排除 live 内核`() {
        val names = listOf(
            "vdb.db", "vdb.db-wal", "zvec_migrate.lock", "zvec_migrated.json",
            "zvec_vdb", "zvec_vdb_sem_d512",
            "zvec_vdb.corrupt.bak", "zvec_vdb.corrupt.bak.1",
            "zvec_vdb_sem_d512.corrupt.bak", "zvec_vdb_sem_d512.corrupt.bak.corrupt.bak",
            "zvec_vdb_sem.prevrebuild", "databases"
        )
        val done = setOf("zvec_vdb", "zvec_vdb_sem_d512")
        val candidates = ZvecMigrator.reclaimCandidates(names, done)
        // 原目录 + 全部备份入候选；vdb.db / lock / json / databases 恒排除
        assertEquals(
            listOf(
                "zvec_vdb", "zvec_vdb_sem_d512",
                "zvec_vdb.corrupt.bak", "zvec_vdb.corrupt.bak.1",
                "zvec_vdb_sem_d512.corrupt.bak", "zvec_vdb_sem_d512.corrupt.bak.corrupt.bak",
                "zvec_vdb_sem.prevrebuild"
            ),
            candidates
        )
        assertFalse(candidates.contains("vdb.db"))
        assertFalse(candidates.contains("zvec_migrate.lock"))
    }

    @Test
    fun `任一旧库未终态 整体不动（防灭待收编数据）`() {
        val names = listOf("zvec_vdb", "zvec_vdb_sem_d512", "zvec_vdb.corrupt.bak")
        // 只有 zvec_vdb 收编完，sem_d512 还在待收编（lock/临时失败未记 done）
        assertEquals(emptyList<String>(), ZvecMigrator.reclaimCandidates(names, setOf("zvec_vdb")))
        assertEquals(emptyList<String>(), ZvecMigrator.reclaimCandidates(names, emptySet()))
    }

    @Test
    fun `corrupt 终态也算已处理（键在即放行）`() {
        val names = listOf("zvec_vdb_sem_d512", "zvec_vdb_sem_d512.corrupt.bak")
        // done 值无论是 ok 还是 corrupt，键存在即终态 → 可清
        assertEquals(names, ZvecMigrator.reclaimCandidates(names, setOf("zvec_vdb_sem_d512")))
    }

    @Test
    fun `无旧库原目录（已清完或只剩孤儿备份）保守不动`() {
        // 只剩备份、无原目录 → 无收编凭证，不自动扫（幂等：清完后再调返回空）
        val onlyBackups = listOf("vdb.db", "zvec_vdb.corrupt.bak", "zvec_vdb_sem_d512.corrupt.bak")
        assertEquals(emptyList<String>(), ZvecMigrator.reclaimCandidates(onlyBackups, setOf("zvec_vdb")))
        assertEquals(emptyList<String>(), ZvecMigrator.reclaimCandidates(listOf("vdb.db", "databases"), emptySet()))
        assertEquals(emptyList<String>(), ZvecMigrator.reclaimCandidates(emptyList(), emptySet()))
    }
}
