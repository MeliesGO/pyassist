package com.pyassist.trigger.condition

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 触发器条件（多条件触发器）：以 JSON 数组存 TriggerEntity.conditionsJson，全部满足（AND）才放行 fire。
 * 各类型参数契约：
 * - time_range    {"type":"time_range","from":"22:00","to":"07:00"}（from>to 时跨零点）
 * - charging      {"type":"charging","value":true|false}
 * - network       {"type":"network","value":"wifi"|"cellular"|"disconnected"}
 * - battery_level {"type":"battery_level","op":">="|"<=","value":80}
 * - screen        {"type":"screen","value":"on"|"off"}
 * - bt_mac        {"type":"bt_mac","mac":"40:72:18:D1:E8:63"}（仅事件触发有意义：extras["mac"] 相等才过）
 * - bt_connected  {"type":"bt_connected","value":true|false,"mac":"可选"}（状态条件：
 *   蓝牙音频设备当前是否已连接；mac 省略=任意蓝牙音频设备，用于"耳机连着才播报"类场景）
 * - llm           {"type":"llm","prompt":"判定问题，如：这是重要的工作通知吗"}（P2 AI 条件：
 *   触发上下文喂给 LLM 判定，答「是」才放行；评估失败/歧义一律不放行——fail-closed，见 ConditionChecker）
 * - workday       {"type":"workday","value":true|false}（B3：当天是否法定工作日——假日/调休表
 *   assets/holiday_cn.json 内置 2025/2026，filesDir/holiday_cn.json 可覆盖更新；表不可用按周一~五兜底）
 *
 * value 用 JsonElement 承载（布尔/字符串/整数三种参数形态共用一个字段）；llm 型用 prompt 字段。
 */
@Serializable
data class TriggerCondition(
    val type: String,
    val from: String? = null,
    val to: String? = null,
    val op: String? = null,
    val mac: String? = null,
    val prompt: String? = null,
    val value: JsonElement? = null
) {

    /** 中文摘要（触发器列表 chips / 条件编辑弹窗行用）。 */
    fun summary(): String = when (type) {
        TYPE_TIME_RANGE -> "${from.orEmpty()}-${to.orEmpty()}"
        TYPE_CHARGING -> if (value?.jsonPrimitive?.booleanOrNull == true) "充电中" else "未充电"
        TYPE_NETWORK -> when (value?.jsonPrimitive?.contentOrNull) {
            NETWORK_WIFI -> "Wi-Fi"
            NETWORK_CELLULAR -> "蜂窝网络"
            else -> "断网"
        }
        TYPE_BATTERY_LEVEL -> "电量${if (op == "<=") "≤" else "≥"}${value?.jsonPrimitive?.intOrNull ?: "?"}"
        TYPE_SCREEN -> if (value?.jsonPrimitive?.contentOrNull == "on") "屏幕亮" else "屏幕灭"
        TYPE_BT_MAC -> "MAC:..${mac?.takeLast(5) ?: "?"}"
        TYPE_BT_CONNECTED -> {
            val base = if (value?.jsonPrimitive?.booleanOrNull == true) "耳机已连接" else "耳机未连接"
            if (mac.isNullOrBlank()) base else "$base:..${mac.takeLast(5)}"
        }
        TYPE_LLM -> "「${prompt?.take(20).orEmpty()}」答是才执行"
        TYPE_WORKDAY -> if (value?.jsonPrimitive?.booleanOrNull == false) "休息日" else "工作日"
        else -> type
    }

    companion object {
        const val TYPE_TIME_RANGE = "time_range"
        const val TYPE_CHARGING = "charging"
        const val TYPE_NETWORK = "network"
        const val TYPE_BATTERY_LEVEL = "battery_level"
        const val TYPE_SCREEN = "screen"
        const val TYPE_BT_MAC = "bt_mac"
        const val TYPE_BT_CONNECTED = "bt_connected"
        const val TYPE_LLM = "llm"
        const val TYPE_WORKDAY = "workday"

        const val NETWORK_WIFI = "wifi"
        const val NETWORK_CELLULAR = "cellular"
        const val NETWORK_DISCONNECTED = "disconnected"

        /** 类型 → 中文标签（条件编辑弹窗下拉用，顺序即下拉顺序）。 */
        val ALL: List<Pair<String, String>> = listOf(
            TYPE_TIME_RANGE to "时间段",
            TYPE_CHARGING to "充电状态",
            TYPE_NETWORK to "网络类型",
            TYPE_BATTERY_LEVEL to "电量",
            TYPE_SCREEN to "屏幕状态",
            TYPE_BT_MAC to "蓝牙设备 MAC",
            TYPE_BT_CONNECTED to "蓝牙耳机连接状态",
            TYPE_LLM to "AI 判断（LLM）",
            TYPE_WORKDAY to "工作日/节假日"
        )

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false // null 参数字段不落库，保持 conditionsJson 干净
        }

        /** 条件列表 → 落库 JSON 数组字符串。 */
        fun listToJson(conditions: List<TriggerCondition>): String =
            json.encodeToString(ListSerializer(serializer()), conditions)

        /** 解析 conditionsJson；空串/非法 JSON 返回空列表（= 无条件放行）。 */
        fun parseList(conditionsJson: String): List<TriggerCondition> {
            if (conditionsJson.isBlank()) return emptyList()
            return try {
                json.decodeFromString(ListSerializer(serializer()), conditionsJson)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
