package com.pyassist.trigger.notify

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 通知静音规则仓库（F：通知降噪）：规则 = 包名 + 关键词（命中标题或正文即静音；空关键词=整包静音）。
 * SharedPreferences JSON 数组持久化；命中规则的通知照样记 dspace（muted=1 留痕可回溯），
 * 但立即从通知栏撤下且不再触发任何脚本（见 NotifyListenerService）。
 */
class NotifyMuteStore private constructor(ctx: Context) {

    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 静音规则（id=创建毫秒，天然唯一）。 */
    data class Rule(val id: Long, val pkg: String, val keyword: String, val enabled: Boolean, val createdAt: Long)

    fun list(): List<Rule> = runCatching {
        val arr = JSONArray(prefs.getString(KEY_RULES, "[]") ?: "[]")
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Rule(
                o.getLong("id"), o.getString("pkg"), o.optString("keyword"),
                o.optBoolean("enabled", true), o.optLong("createdAt")
            )
        }
    }.getOrDefault(emptyList())

    private fun save(rules: List<Rule>) {
        val arr = JSONArray()
        rules.forEach { r ->
            arr.put(
                JSONObject().put("id", r.id).put("pkg", r.pkg)
                    .put("keyword", r.keyword).put("enabled", r.enabled).put("createdAt", r.createdAt)
            )
        }
        prefs.edit().putString(KEY_RULES, arr.toString()).apply()
    }

    /** 新增规则（同包同关键词去重）。返回实际生效的规则。 */
    fun add(pkg: String, keyword: String): Rule {
        val rule = Rule(System.currentTimeMillis(), pkg.trim(), keyword.trim(), true, System.currentTimeMillis())
        val rules = list()
        if (rules.none { it.pkg == rule.pkg && it.keyword == rule.keyword }) {
            save(rules + rule)
        }
        return rule
    }

    fun setEnabled(id: Long, enabled: Boolean) =
        save(list().map { if (it.id == id) it.copy(enabled = enabled) else it })

    fun remove(id: Long) = save(list().filterNot { it.id == id })

    /** 命中判定（纯函数委托 [matchesRules]，启用规则：包名相等 且 关键词包含于标题或正文）。 */
    fun matches(pkg: String, title: String, text: String): Boolean = matchesRules(list(), pkg, title, text)

    companion object {
        private const val PREFS = "notify_mute"
        private const val KEY_RULES = "rules"

        fun get(ctx: Context) = NotifyMuteStore(ctx.applicationContext)

        /** 规则命中判定（JVM 单测直测）：空关键词 = 整包静音。 */
        fun matchesRules(rules: List<Rule>, pkg: String, title: String, text: String): Boolean =
            rules.any {
                it.enabled && it.pkg == pkg &&
                    (it.keyword.isEmpty() || title.contains(it.keyword) || text.contains(it.keyword))
            }
    }
}
