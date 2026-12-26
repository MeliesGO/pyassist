package com.pyassist

import com.pyassist.trigger.schedule.WatchlistScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WatchlistScheduler 纯逻辑（判定行解析/到期判定）用例。 */
class WatchlistCoreTest {

    @Test
    fun `判定行解析 三态标准形`() {
        val hit = WatchlistScheduler.parseWatchLine("WATCH:HIT|已降到 499 元")!!
        assertEquals(WatchlistScheduler.Verdict.HIT, hit.verdict)
        assertEquals("已降到 499 元", hit.summary)
        val nc = WatchlistScheduler.parseWatchLine("WATCH:NOCHANGE|价格仍为 559 元")!!
        assertEquals(WatchlistScheduler.Verdict.NOCHANGE, nc.verdict)
        assertEquals("价格仍为 559 元", nc.summary)
        val pd = WatchlistScheduler.parseWatchLine("WATCH:PENDING|页面需要登录")!!
        assertEquals(WatchlistScheduler.Verdict.PENDING, pd.verdict)
        assertEquals("页面需要登录", pd.summary)
    }

    @Test
    fun `判定行解析 宽松变体与畸形兜底`() {
        // 大小写/前后空白/全角冒号/无竖线变体
        assertEquals(WatchlistScheduler.Verdict.HIT,
            WatchlistScheduler.parseWatchLine("  watch:hit | 有货了 ")!!.verdict)
        assertEquals("有货了", WatchlistScheduler.parseWatchLine("WATCH:HIT 有货了")!!.summary)
        assertEquals(WatchlistScheduler.Verdict.PENDING,
            WatchlistScheduler.parseWatchLine("WATCH：PENDING")!!.verdict)
        assertEquals("", WatchlistScheduler.parseWatchLine("WATCH:PENDING")!!.summary)
        // 畸形/非判定行 → null
        assertNull(WatchlistScheduler.parseWatchLine("WATCH:"))
        assertNull(WatchlistScheduler.parseWatchLine("WATCH:UNKNOWN|什么"))
        assertNull(WatchlistScheduler.parseWatchLine("分析过程里没有判定"))
        assertNull(WatchlistScheduler.parseWatchLine(""))
    }

    @Test
    fun `提取判定 取最后一条可解析行`() {
        val text = "先分析一堆\nWATCH:PENDING|早先以为打不开\n后来发现能开\nWATCH:HIT|考位已放出"
        val p = WatchlistScheduler.extractVerdict(text)!!
        assertEquals(WatchlistScheduler.Verdict.HIT, p.verdict)
        assertEquals("考位已放出", p.summary)
        assertNull(WatchlistScheduler.extractVerdict("通篇没有判定行\n只有分析"))
    }

    @Test
    fun `到期判定 边界含等号`() {
        val now = 10_000_000_000L
        assertTrue(WatchlistScheduler.isDue(true, 0L, 60, now))                       // 从未巡查
        assertTrue(WatchlistScheduler.isDue(true, now - 60 * 60_000L, 60, now))       // 恰到期
        assertFalse(WatchlistScheduler.isDue(true, now - 30 * 60_000L, 60, now))      // 未到期
        assertFalse(WatchlistScheduler.isDue(false, 0L, 60, now))                     // 停用
    }
}
