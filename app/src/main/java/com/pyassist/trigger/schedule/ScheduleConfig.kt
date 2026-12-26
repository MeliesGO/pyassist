package com.pyassist.trigger.schedule

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * SCHEDULE 触发器的 configJson（Part 1.6 契约为 {"cron":"0 7 * * *"}）。
 * ⚠️ 文档外决策：省电模式开关落在同一 configJson 的 "lowPower" 字段（默认 false，缺省兼容旧数据），
 * 不新增 Room 字段，保持 Part 1.6 数据模型契约不变。
 */
@Serializable
data class ScheduleConfig(
    val cron: String = "",
    val lowPower: Boolean = false
) {
    /** 序列化为落库的 configJson 字符串。 */
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** 解析 configJson；空串/非法 JSON 返回 null。 */
        fun parse(configJson: String): ScheduleConfig? = try {
            json.decodeFromString(serializer(), configJson)
        } catch (_: Exception) {
            null
        }
    }
}
