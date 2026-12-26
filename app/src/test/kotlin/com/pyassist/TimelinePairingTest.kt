package com.pyassist

import android.app.usage.UsageEvents
import com.pyassist.timeline.TimelineCollector
import org.junit.Assert.assertEquals
import org.junit.Test

/** TimelineCollector.pairSessions 配对纯函数用例（T）：开闭配对/同包重开/短会话丢弃/跨轮询未闭段。 */
class TimelinePairingTest {

    private fun fg(pkg: String, ts: Long) = Triple(UsageEvents.Event.MOVE_TO_FOREGROUND, pkg, ts)
    private fun bg(pkg: String, ts: Long) = Triple(UsageEvents.Event.MOVE_TO_BACKGROUND, pkg, ts)
    private fun off(ts: Long) = Triple(UsageEvents.Event.SCREEN_NON_INTERACTIVE, "android", ts)

    @Test
    fun basicPairing() {
        val (sessions, openPkg, _) = TimelineCollector.pairSessions(
            listOf(fg("a", 1000), bg("a", 61000), fg("b", 62000), bg("b", 70000)),
            null, 0
        )
        assertEquals(2, sessions.size)
        assertEquals(TimelineCollector.Session("a", 1000, 61000), sessions[0])
        assertEquals(TimelineCollector.Session("b", 62000, 70000), sessions[1])
        assertEquals(null, openPkg)
    }

    @Test
    fun samePkgForegroundTwice_closesPreviousSegment() {
        // 同包连续两次前台（ROM 抖动）：先闭前段再开新段
        val (sessions, openPkg, since) = TimelineCollector.pairSessions(
            listOf(fg("a", 1000), fg("a", 11000), bg("a", 20000)),
            null, 0
        )
        assertEquals(2, sessions.size)
        assertEquals(TimelineCollector.Session("a", 1000, 11000), sessions[0])
        assertEquals(TimelineCollector.Session("a", 11000, 20000), sessions[1])
        assertEquals(null, openPkg)
        assertEquals(0L, since)
    }

    @Test
    fun shortSessionsDropped_screenOffCloses() {
        val (sessions, _, _) = TimelineCollector.pairSessions(
            listOf(fg("a", 1000), bg("a", 3000),  // 2s 丢弃
                       fg("b", 4000), off(10000)),  // 息屏闭段 6s 保留
            null, 0
        )
        assertEquals(1, sessions.size)
        assertEquals(TimelineCollector.Session("b", 4000, 10000), sessions[0])
    }

    @Test
    fun unclosedSegmentCarriesToNextPoll() {
        // 上轮遗留前台段 a（since=1000），本轮 b 前台：a 先被闭上
        val (sessions, openPkg, since) = TimelineCollector.pairSessions(
            listOf(fg("b", 60000), bg("b", 70000)),
            "a", 1000
        )
        assertEquals(TimelineCollector.Session("a", 1000, 60000), sessions[0])
        assertEquals(TimelineCollector.Session("b", 60000, 70000), sessions[1])
        assertEquals(null, openPkg)
        // 本轮结束仍在 c 前台 → 带到下轮
        val (s2, open2, since2) = TimelineCollector.pairSessions(listOf(fg("c", 80000)), null, 0)
        assertEquals(0, s2.size)
        assertEquals("c", open2)
        assertEquals(80000L, since2)
    }
}
