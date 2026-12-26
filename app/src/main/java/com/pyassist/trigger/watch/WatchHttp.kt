package com.pyassist.trigger.watch

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * http:// 观察器（server watch，docs/Watch运行时原语方案.md §4）：GET 目标端点 → 快照
 * {http_status, body_sha, body_head, +JSON 顶层标量展平（price/status/level…直接进谓词面）}。
 * 纯 java.net 实现（无 android.*，flatten JVM 可测；fetch 无单测——真机连网面）。
 * changes 语义 + body_sha = 内容变化监视；becomes + 数值谓词 = 阈值监视（价格/余量）。
 */
object WatchHttp {

    private const val BODY_LIMIT = 64 * 1024      // 响应体读取上限（快照面只需要头部与结构）
    private const val HEAD_LEN = 200              // body_head 截断长度（evidence/快照展示）

    /** GET 一次端点 → 快照；网络失败/非 http(s) 目标 → null（观察失败）。 */
    fun fetch(target: String): Map<String, String>? {
        if (!target.startsWith("http://") && !target.startsWith("https://")) return null
        return try {
            val conn = URL(target).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.instanceFollowRedirects = true
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes().take(BODY_LIMIT).toByteArray().toString(Charsets.UTF_8) }
                    .orEmpty()
                buildMap {
                    put("http_status", code.toString())
                    put("body_sha", sha256(body))
                    put("body_head", body.take(HEAD_LEN))
                    if (code in 200..299) putAll(flatten(body))
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** JSON 顶层标量展平（嵌套结构跳过）；非 JSON → 空 Map（body_head/body_sha 兜底判定面）。 */
    fun flatten(body: String): Map<String, String> {
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return emptyMap()
        return try {
            val obj = when (trimmed.first()) {
                '[' -> JSONObject().put("root", org.json.JSONArray(trimmed))
                else -> JSONObject(trimmed)
            }
            buildMap {
                for (k in obj.keys()) {
                    val v = obj.opt(k) ?: continue
                    if (v is JSONObject || v is org.json.JSONArray) continue
                    put(k, v.toString())
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
}
