package com.pyassist

import com.pyassist.api.ChatNotifyPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/** AI 主动消息通知分档契约：ALERT 响铃 / QUIET 静默，三闸只降档不吞掉。 */
class ChatNotifyPolicyTest {

    @Test
    fun `非静默×非免打扰×非前台 = 响铃悬浮`() {
        assertEquals(ChatNotifyPolicy.Level.ALERT, ChatNotifyPolicy.level(false, false, false))
    }

    @Test
    fun `silent 降为静默入栏`() {
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(true, false, false))
    }

    @Test
    fun `免打扰时段降为静默入栏`() {
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(false, true, false))
    }

    @Test
    fun `前台降为静默入栏`() {
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(false, false, true))
    }

    @Test
    fun `三闸全中 仍是静默入栏而非无通知`() {
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(true, true, true))
    }

    @Test
    fun `静默优先于免打扰与前台的组合矩阵`() {
        // 任意 silent=true → QUIET
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(true, true, false))
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(true, false, true))
        // silent=false 时免打扰/前台任一命中 → QUIET
        assertEquals(ChatNotifyPolicy.Level.QUIET, ChatNotifyPolicy.level(false, true, true))
    }
}
