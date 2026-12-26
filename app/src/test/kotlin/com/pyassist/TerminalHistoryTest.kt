package com.pyassist

import com.pyassist.data.TerminalHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TerminalHistory（终端命令历史）用例：空白丢弃、连续重复去重、封顶截头、非连续重复保留。 */
class TerminalHistoryTest {

    @Test
    fun `历史 空白丢弃 连续重复去重 非连续重复保留`() {
        val h = TerminalHistory(cap = 10)
        h.push("")
        h.push("   ")
        assertTrue(h.list().isEmpty())
        h.push("ls")
        h.push("ls")
        h.push("ls ")   // trim 后仍与上一条相同
        assertEquals(listOf("ls"), h.list())
        h.push("pwd")
        h.push("ls")    // 非连续重复：保留
        assertEquals(listOf("ls", "pwd", "ls"), h.list())
    }

    @Test
    fun `历史 封顶截头 新的在尾`() {
        val h = TerminalHistory(cap = 3)
        h.push("a")
        h.push("b")
        h.push("c")
        h.push("d")     // 溢出 → 最老的 a 被截
        assertEquals(listOf("b", "c", "d"), h.list())
        h.push("d")     // 与尾部相同：不入列，不挤占
        assertEquals(listOf("b", "c", "d"), h.list())
        h.push("e")
        assertEquals(listOf("c", "d", "e"), h.list())
    }
}
