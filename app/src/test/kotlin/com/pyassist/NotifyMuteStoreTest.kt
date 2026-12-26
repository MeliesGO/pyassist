package com.pyassist

import com.pyassist.trigger.notify.NotifyMuteStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** NotifyMuteStore.matchesRules 纯函数用例（F 降噪）：关键词命中/整包静音/停用规则三类契约。 */
class NotifyMuteStoreTest {

    private fun rule(pkg: String, keyword: String, enabled: Boolean = true) =
        NotifyMuteStore.Rule(1L, pkg, keyword, enabled, 0L)

    @Test
    fun keywordMatchesTitleOrText() {
        val rules = listOf(rule("com.android.mms", "正在运行"))
        assertTrue(NotifyMuteStore.matchesRules(rules, "com.android.mms", "“短信”正在运行", ""))
        assertTrue(NotifyMuteStore.matchesRules(rules, "com.android.mms", "杂项", "服务正在运行中"))
        assertFalse(NotifyMuteStore.matchesRules(rules, "com.android.mms", "验证码", "123456"))
    }

    @Test
    fun emptyKeywordMutesWholePackage() {
        val rules = listOf(rule("com.xs.fm", ""))
        assertTrue(NotifyMuteStore.matchesRules(rules, "com.xs.fm", "任何标题", ""))
        assertFalse(NotifyMuteStore.matchesRules(rules, "com.other", "任何标题", ""))
    }

    @Test
    fun disabledRuleDoesNotMatch() {
        val rules = listOf(rule("com.a", "x", enabled = false))
        assertFalse(NotifyMuteStore.matchesRules(rules, "com.a", "x", ""))
    }
}
