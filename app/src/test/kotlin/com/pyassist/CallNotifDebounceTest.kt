package com.pyassist

import com.pyassist.trigger.notify.CallNotifDebounce
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 通话类通知防抖：窗口判定、包间隔离、非通话通道不受影响、老键清理。 */
class CallNotifDebounceTest {

    private var now = 1_000_000L
    private fun newDebounce(windowMs: Long = 60_000L) = CallNotifDebounce(windowMs) { now }

    @Test
    fun `通话通道窗口内只放行首次`() {
        val d = newDebounce()
        val ch = "86e3a4f39652ee28#voip_ringtone_channel_1786709746302"
        assertTrue(d.shouldFire("com.tencent.mm", ch))       // 首次放行
        assertFalse(d.shouldFire("com.tencent.mm", ch))      // 响铃更新拦截
        now += 30_000
        assertFalse(d.shouldFire("com.tencent.mm", ch))      // 窗口内仍拦截
        now += 31_000                                        // 距首次 61s
        assertTrue(d.shouldFire("com.tencent.mm", ch))       // 超窗放行（下一通电话）
    }

    @Test
    fun `不同包互不影响`() {
        val d = newDebounce()
        val ch = "voip_call_channel"
        assertTrue(d.shouldFire("com.tencent.mm", ch))
        assertTrue(d.shouldFire("com.tencent.mobileqq", ch)) // QQ 独立计数
        assertFalse(d.shouldFire("com.tencent.mobileqq", ch))
    }

    @Test
    fun `普通消息通道不受影响`() {
        val d = newDebounce()
        assertTrue(d.shouldFire("com.tencent.mm", "message_channel_new_id"))
        assertTrue(d.shouldFire("com.tencent.mm", "message_channel_new_id"))
        assertTrue(d.shouldFire("com.tencent.mm", null))     // 无 channel（老设备）恒放行
    }

    @Test
    fun `channel 判定大小写与关键字`() {
        assertTrue(CallNotifDebounce.isCallLikeChannel("VOIP_ringtone"))
        assertTrue(CallNotifDebounce.isCallLikeChannel("incoming_call"))
        assertFalse(CallNotifDebounce.isCallLikeChannel("message_channel"))
        assertFalse(CallNotifDebounce.isCallLikeChannel(null))
    }

    @Test
    fun `老键超窗四倍被清理`() {
        val d = newDebounce()
        val ch = "voip_x"
        assertTrue(d.shouldFire("com.a", ch))
        now += 60_000L * 5   // 4 倍窗口外
        assertTrue(d.shouldFire("com.b", ch))  // 触发清理路径不炸且正常放行
        assertTrue(d.shouldFire("com.a", ch))  // 老键已清，按首次处理
    }
}
