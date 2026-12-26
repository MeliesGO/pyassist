package com.pyassist.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 空间配额（kotlinx-serialization：JVM 单测可用，项目统一序列化方案）。 */
@Serializable
data class SpaceQuota(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    /** reject=超限拒写（错误回流调用方）；evict_lru=按 hits 少/updated_at 旧淘汰最旧条目。 */
    val policy: String = POLICY_EVICT_LRU
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
        const val POLICY_REJECT = "reject"
        const val POLICY_EVICT_LRU = "evict_lru"

        /** 反序列化 + 归一化（非法/缺省值回落默认；null/坏 JSON → 全默认）。 */
        fun fromJson(s: String?): SpaceQuota {
            val q = s?.let { runCatching { Json.decodeFromString<SpaceQuota>(it) }.getOrNull() } ?: SpaceQuota()
            return q.copy(
                maxEntries = if (q.maxEntries > 0) q.maxEntries else DEFAULT_MAX_ENTRIES,
                policy = if (q.policy == POLICY_REJECT) POLICY_REJECT else POLICY_EVICT_LRU
            )
        }
    }

    fun toJson(): String = Json.encodeToString(this)
}

/**
 * 写入准入判定。
 * @param current 当前空间条目数（调用方计数）
 * @param quota 空间配额
 * @return Accept=放行；Reject=拒写；Evict=需先淘汰 [Evict.evictCount] 条再放行
 */
sealed class QuotaDecision {
    data object Accept : QuotaDecision()
    data object Reject : QuotaDecision()
    data class Evict(val evictCount: Int) : QuotaDecision()
}

object VectorDbQuota {
    /** space 合法性：防 zvec filter 表达式注入（filter 用字符串拼接，space 必须白名单字符）。 */
    private val SPACE_PATTERN = Regex("^[A-Za-z0-9_.:\\-\\u4e00-\\u9fff]{1,64}$")

    /** 单字符白名单（webappSpace 消毒用，与 SPACE_PATTERN 同字符集）。 */
    private val SPACE_CHAR = Regex("[A-Za-z0-9_.:\\-\\u4e00-\\u9fff]")

    fun isValidSpace(space: String): Boolean = SPACE_PATTERN.matches(space)

    /**
     * WebApp 私有空间名：appId 是目录名（可含空格/括号等 space 白名单外字符），
     * 非法字符折叠为 _，总长截到 64。确定性映射——同 appId 永远落到同一空间；
     * 仅白名单字符位置不同的两个 appId 会撞空间（自用场景可接受，换来空间名可读）。
     */
    fun webappSpace(appId: String): String {
        val safe = appId.trim().map { ch -> if (SPACE_CHAR.matches(ch.toString())) ch else '_' }
            .joinToString("").ifBlank { "_" }
        return "webapp:$safe".take(64)
    }

    fun decide(current: Long, quota: SpaceQuota, incoming: Int = 1): QuotaDecision {
        val overflow = current + incoming - quota.maxEntries
        if (overflow <= 0) return QuotaDecision.Accept
        return when (quota.policy) {
            SpaceQuota.POLICY_REJECT -> QuotaDecision.Reject
            else -> QuotaDecision.Evict(overflow.toInt())
        }
    }

    /** 淘汰排序键：hits 升序 → updated_at 升序（最久未命中且最旧的先出局）。返回排序后的 pk 列表。 */
    fun evictCandidates(entries: List<Triple<String, Long, Long>>, count: Int): List<String> =
        entries.sortedWith(compareBy({ it.second }, { it.third }))
            .take(count)
            .map { it.first }
}
