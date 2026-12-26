package com.pyassist

import com.pyassist.data.TimeMachineStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TimeMachineStore 纯函数用例（个人时光机）：默认关 / 黑名单判定（含缺省预置）/
 * 留存天数读写共用的合法化逻辑。SharedPreferences 读写本体依赖 Android 运行时
 * （无 Robolectric），判定逻辑全部落在 companion 纯函数上直测（形态照 NotifyMuteStoreTest）。
 */
class TimeMachineStoreTest {

    @Test
    fun defaultDisabled() {
        // 总开关默认关：用户显式开启才采集
        assertFalse(TimeMachineStore.DEFAULT_ENABLED)
    }

    @Test
    fun defaultBlacklistContainsSelf() {
        // 缺省预置含 com.pyassist（防自采集回环），不误伤其他包
        assertTrue(TimeMachineStore.matchesBlacklist(TimeMachineStore.DEFAULT_BLACKLIST, "com.pyassist"))
        assertFalse(TimeMachineStore.matchesBlacklist(TimeMachineStore.DEFAULT_BLACKLIST, "com.other"))
    }

    @Test
    fun parseBlacklistFallbackAndPassthrough() {
        // 缺省（null）/坏 JSON → 回落预置；合法数组原样（空数组 = 用户显式清空）
        assertEquals(TimeMachineStore.DEFAULT_BLACKLIST, TimeMachineStore.parseBlacklist(null))
        assertEquals(TimeMachineStore.DEFAULT_BLACKLIST, TimeMachineStore.parseBlacklist("not json"))
        assertEquals(listOf("com.a", "com.b"), TimeMachineStore.parseBlacklist("""["com.a","com.b"]"""))
        assertEquals(emptyList<String>(), TimeMachineStore.parseBlacklist("[]"))
        // 空白/非字符串元素过滤
        assertEquals(listOf("com.a"), TimeMachineStore.parseBlacklist("""["com.a","  "]"""))
    }

    @Test
    fun matchesBlacklistExactPackage() {
        // 精确匹配：com.a 命中不连带 com.ab；空名单不命中任何包
        val list = listOf("com.a", "com.b")
        assertTrue(TimeMachineStore.matchesBlacklist(list, "com.a"))
        assertTrue(TimeMachineStore.matchesBlacklist(list, "com.b"))
        assertFalse(TimeMachineStore.matchesBlacklist(list, "com.ab"))
        assertFalse(TimeMachineStore.matchesBlacklist(emptyList(), "com.a"))
    }

    @Test
    fun retentionDaysDefaultAndSanitize() {
        // 默认 14；读写路径共用 sanitizeRetentionDays 钳位 1-365
        assertEquals(14, TimeMachineStore.DEFAULT_RETENTION_DAYS)
        assertEquals(14, TimeMachineStore.sanitizeRetentionDays(14))
        assertEquals(30, TimeMachineStore.sanitizeRetentionDays(30))
        assertEquals(TimeMachineStore.MIN_RETENTION_DAYS, TimeMachineStore.sanitizeRetentionDays(0))
        assertEquals(TimeMachineStore.MIN_RETENTION_DAYS, TimeMachineStore.sanitizeRetentionDays(-5))
        assertEquals(TimeMachineStore.MAX_RETENTION_DAYS, TimeMachineStore.sanitizeRetentionDays(9999))
    }
}
