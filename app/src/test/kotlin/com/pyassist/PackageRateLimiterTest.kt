package com.pyassist

import com.pyassist.trigger.notify.PackageRateLimiter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 每包通知重扇出限流器（省电止血）纯函数用例：上限/滑动窗口/包间独立。 */
class PackageRateLimiterTest {

    @Test
    fun allowsUpToCapThenThrottles() {
        val rl = PackageRateLimiter(3, 1000)
        assertTrue(rl.allow("a", 0))
        assertTrue(rl.allow("a", 100))
        assertTrue(rl.allow("a", 200))
        assertFalse(rl.allow("a", 300))   // 窗口内已满 3
        assertFalse(rl.allow("a", 999))   // 仍满（最早 0 未过期）
    }

    @Test
    fun windowSlides() {
        val rl = PackageRateLimiter(2, 1000)
        assertTrue(rl.allow("a", 0))
        assertTrue(rl.allow("a", 500))
        assertFalse(rl.allow("a", 600))   // 0/500 都在窗口内 → 满
        assertTrue(rl.allow("a", 1001))   // 0 过期滑出，剩 500 → 放行
    }

    @Test
    fun perPackageIndependent() {
        val rl = PackageRateLimiter(1, 1000)
        assertTrue(rl.allow("a", 0))
        assertFalse(rl.allow("a", 10))
        assertTrue(rl.allow("b", 10))     // 不同包独立预算，不被 a 的风暴牵连
    }
}