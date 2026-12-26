package com.pyassist

import com.pyassist.api.VectorDbApi
import com.pyassist.data.VectorStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SQLite 向量库两条回归契约（VectorStore 本体依赖 Android SQLite，JVM 不可直跑，故测抽出的纯函数）：
 * ① 删除必须限定空间——pk=内容 md5，同内容存在于多个空间，不限空间会跨空间误删（实测重建 webapp:A 吃掉 agent 记忆）；
 * ② 配额名额——keepHits 路径的全新条目必须占名额（重构回归：曾一律记 0，WebApp 桥/MCP 写入永远绕过配额）。
 */
class VectorStoreContractTest {

    // ─── forgetStatements：空间/维度限定 ───

    @Test
    fun `带 space 的删除必须含 space 条件并绑定对应参数`() {
        val (sql, args) = VectorStore.forgetStatements(
            listOf("p1", "p2"), space = "webapp:A", dimFilter = VectorStore.HASH_DIM, semanticOnly = false
        ).single()
        assertEquals("DELETE FROM entries WHERE pk IN (?,?) AND space=? AND dim=?", sql)
        assertArrayEquals(arrayOf("p1", "p2", "webapp:A", "256"), args)
    }

    @Test
    fun `不带 space 则不限空间（旧签名语义 仅供显式全库调用）`() {
        val (sql, args) = VectorStore.forgetStatements(
            listOf("p1"), space = null, dimFilter = null, semanticOnly = false
        ).single()
        assertEquals("DELETE FROM entries WHERE pk IN (?)", sql)
        assertArrayEquals(arrayOf("p1"), args)
    }

    @Test
    fun `空白 space 视为未限定`() {
        val (sql, _) = VectorStore.forgetStatements(listOf("p1"), "  ", null, false).single()
        assertTrue(!sql.contains("space=?"))
    }

    @Test
    fun `semanticOnly 限定非哈希维 且 dimFilter 优先`() {
        val sem = VectorStore.forgetStatements(listOf("p"), "shared:kb", null, semanticOnly = true).single()
        assertEquals("DELETE FROM entries WHERE pk IN (?) AND space=? AND dim!=?", sem.first)
        assertArrayEquals(arrayOf("p", "shared:kb", "256"), sem.second)

        val both = VectorStore.forgetStatements(listOf("p"), null, dimFilter = 1024, semanticOnly = true).single()
        assertEquals("DELETE FROM entries WHERE pk IN (?) AND dim=?", both.first)
        assertArrayEquals(arrayOf("p", "1024"), both.second)
    }

    // ─── forgetStatements：分块（SQLite 变量上限） ───

    @Test
    fun `空 pks 不产生语句`() {
        assertTrue(VectorStore.forgetStatements(emptyList(), "agent", null, false).isEmpty())
    }

    @Test
    fun `大批量 pks 按块拆分 每条语句绑定数不超上限`() {
        val pks = (1..1234).map { "pk$it" }
        val stmts = VectorStore.forgetStatements(pks, "webapp:A", VectorStore.HASH_DIM, false)
        assertEquals(3, stmts.size) // 500 + 500 + 234
        assertEquals(1234, stmts.sumOf { it.second.size - 2 }) // 扣掉 space/dim 两个附加参数
        // AOSP SQLite 单语句变量上限 999
        assertTrue(stmts.all { it.second.size <= 999 })
        // 每块都带 space/dim 限定，不能只在首块限定
        assertTrue(stmts.all { it.first.contains("AND space=?") && it.first.contains("AND dim=?") })
        assertEquals("webapp:A", stmts.last().second[stmts.last().second.size - 2])
    }

    // ─── 配额名额 ───

    @Test
    fun `keepHits 路径的全新条目占名额`() {
        assertEquals(1, VectorDbApi.incomingFor(keepHits = true, exists = false))
    }

    @Test
    fun `keepHits 路径覆盖已存在条目不占新名额`() {
        assertEquals(0, VectorDbApi.incomingFor(keepHits = true, exists = true))
    }

    @Test
    fun `非 keepHits 路径恒占名额 覆盖更新只会高估计数（更早淘汰 不丢数据）`() {
        assertEquals(1, VectorDbApi.incomingFor(keepHits = false, exists = false))
        assertEquals(1, VectorDbApi.incomingFor(keepHits = false, exists = true))
    }
}
