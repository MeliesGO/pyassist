package com.pyassist.data

import android.content.Context
import org.json.JSONArray

/**
 * 个人时光机配置仓库：总开关 / 包名黑名单 / 留存天数，存项目惯用的「pyassist_prefs」
 * SharedPreferences——采集端 PyAccessibilityService（:py 进程）读，UI（主进程）写。
 * 判定逻辑全部委托 companion 纯函数（JVM 单测直测，见 TimeMachineStoreTest），
 * 形态参照 trigger/notify/NotifyMuteStore.kt。
 */
class TimeMachineStore private constructor(ctx: Context) {

    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 总开关（默认关：用户显式开启才采集）。 */
    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 黑名单包名列表（缺省/坏 JSON 回落预置 [DEFAULT_BLACKLIST]，防自采集回环）。 */
    fun blacklist(): List<String> = parseBlacklist(prefs.getString(KEY_BLACKLIST, null))

    /** 命中判定（委托纯函数 [matchesBlacklist]，包名精确匹配）。 */
    fun isBlacklisted(pkg: String): Boolean = matchesBlacklist(blacklist(), pkg)

    /** 加黑名单（去空白、去重）。 */
    fun addBlacklist(pkg: String) {
        val p = pkg.trim()
        if (p.isEmpty()) return
        val list = blacklist()
        if (p !in list) saveBlacklist(list + p)
    }

    fun removeBlacklist(pkg: String) = saveBlacklist(blacklist().filterNot { it == pkg })

    /** 留存天数（默认 14，读写均经 [sanitizeRetentionDays] 钳位）。 */
    fun retentionDays(): Int = sanitizeRetentionDays(prefs.getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS))

    fun setRetentionDays(days: Int) {
        prefs.edit().putInt(KEY_RETENTION_DAYS, sanitizeRetentionDays(days)).apply()
    }

    private fun saveBlacklist(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString(KEY_BLACKLIST, arr.toString()).apply()
    }

    companion object {
        private const val PREFS = "pyassist_prefs"
        private const val KEY_ENABLED = "tm_enabled"
        private const val KEY_BLACKLIST = "tm_blacklist"
        private const val KEY_RETENTION_DAYS = "tm_retention_days"

        const val DEFAULT_ENABLED = false
        const val DEFAULT_RETENTION_DAYS = 14
        const val MIN_RETENTION_DAYS = 1
        const val MAX_RETENTION_DAYS = 365

        /** 预置黑名单：不采自己（防自采集回环）。 */
        val DEFAULT_BLACKLIST = listOf("com.pyassist")

        fun get(ctx: Context) = TimeMachineStore(ctx.applicationContext)

        /**
         * 黑名单 JSON 解析（JVM 单测直测）：缺省（null）/坏 JSON 回落预置；
         * 合法数组原样（空数组 = 用户显式清空），非字符串/空白元素过滤。
         */
        fun parseBlacklist(json: String?): List<String> {
            if (json == null) return DEFAULT_BLACKLIST
            return runCatching {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }
                }
            }.getOrDefault(DEFAULT_BLACKLIST)
        }

        /** 黑名单命中判定（JVM 单测直测）：包名精确匹配。 */
        fun matchesBlacklist(blacklist: List<String>, pkg: String): Boolean = pkg in blacklist

        /** 留存天数合法化（JVM 单测直测）：钳位 1-365。 */
        fun sanitizeRetentionDays(days: Int): Int = days.coerceIn(MIN_RETENTION_DAYS, MAX_RETENTION_DAYS)
    }
}
