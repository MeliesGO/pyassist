package com.pyassist.data

import java.net.URI

/**
 * Webhook 动作核心（P2，docs/插件化运行时施工方案.md §2.6①）：URL 校验 + JSON body 模板变量展开。
 * 纯 JVM 可测；HTTP 发射归 TriggerManager/SceneExecutor（Kotlin HttpURLConnection 或脚本侧 pyext.http）。
 * 模板变量：`{{ts}}` epoch 毫秒、`{{iso}}` ISO-8601、`{{trigger}}` 触发源、`{{name}}` 显示名、
 * `{{extras.<key>}}` 触发 extras（缺省空串）。未识别变量原样保留（避免静默吞掉用户写的字面量）。
 */
object WebhookCore {

    /** 动作类型 wire（SceneAction/触发器 target 共用）。 */
    const val TYPE = "webhook"

    /**
     * URL 合法性：http(s) 开头 + 有主机；返回错误文案，null=通过。
     * 只做形态校验，不拦内网地址——n8n 配方就是 127.0.0.1。
     */
    fun validateUrl(url: String): String? = when {
        url.isBlank() -> "URL 不能为空"
        !url.startsWith("http://") && !url.startsWith("https://") -> "URL 须以 http(s):// 开头"
        runCatching { URI(url).toURL().host.isNullOrBlank() }.getOrDefault(true) -> "URL 形态非法（缺主机）：$url"
        else -> null
    }

    /**
     * 展开 body 模板（纯函数）。
     * @param vars 变量名→值（ts/iso/trigger/name 由调用方给；extras.xxx 从 [extras] 取）
     */
    fun expandTemplate(template: String, vars: Map<String, String>, extras: Map<String, String> = emptyMap()): String {
        if (template.isEmpty()) return template
        val sb = StringBuilder(template.length + 32)
        var i = 0
        while (i < template.length) {
            val start = template.indexOf("{{", i)
            if (start < 0) {
                sb.append(template, i, template.length)
                break
            }
            sb.append(template, i, start)
            val end = template.indexOf("}}", start + 2)
            if (end < 0) {
                // 未闭合：原样吐出剩余
                sb.append(template, start, template.length)
                break
            }
            val key = template.substring(start + 2, end).trim()
            val value = resolve(key, vars, extras)
            if (value != null) sb.append(value)
            else {
                // 未识别 → 原样保留 {{key}}
                sb.append("{{").append(key).append("}}")
            }
            i = end + 2
        }
        return sb.toString()
    }

    private fun resolve(key: String, vars: Map<String, String>, extras: Map<String, String>): String? {
        if (key in vars) return vars[key]
        if (key.startsWith("extras.")) return extras[key.removePrefix("extras.")] ?: ""
        return null
    }

    /**
     * 组装发射变量（纯函数，调用方给时间戳与触发上下文）。
     * @param nowMs epoch 毫秒
     */
    fun buildVars(nowMs: Long, trigger: String = "", name: String = ""): Map<String, String> {
        val iso = java.time.Instant.ofEpochMilli(nowMs).toString()
        return mapOf(
            "ts" to nowMs.toString(),
            "iso" to iso,
            "trigger" to trigger,
            "name" to name
        )
    }

    /** 解析动作 JSON（SceneAction 元素 / 触发器 configJson 的 webhook 字段）：url + body。 */
    data class Spec(val url: String, val body: String = "")

    fun parseSpec(url: String, body: String): String? {
        validateUrl(url)?.let { return it }
        return null
    }
}
