package com.pyassist.scene

import org.json.JSONArray
import org.json.JSONObject

/**
 * 场景动作（scenes.actionsJson 数组元素的解析模型）。type 五选一：
 * - script：运行脚本库脚本（scriptId + params JSON 对象字符串，可空）
 * - panel_card：触发面板卡（panel 目录名或显示名 + card 的 id 或 label；toggle 自动取反）
 * - notify：发系统通知（title/text）
 * - event：向事件总线注事件（topic + data，可空）
 * - webhook：POST 任意 URL（url + body JSON 模板，变量见 WebhookCore）
 */
data class SceneAction(
    val type: String,
    val scriptId: Long = 0,
    val params: String = "",   // script：JSON 对象字符串，空=无参数
    val panel: String = "",    // panel_card：面板目录名或显示名
    val card: String = "",     // panel_card：卡片 id 或 label
    val title: String = "",    // notify
    val text: String = "",     // notify
    val topic: String = "",    // event
    val data: String = "",     // event，空=无数据
    val url: String = "",      // webhook
    val body: String = ""      // webhook：JSON body 模板
) {
    /** 该动作配置是否可执行（编辑页保存校验用）。 */
    fun isValid(): Boolean = when (type) {
        TYPE_SCRIPT -> scriptId > 0
        TYPE_PANEL_CARD -> panel.isNotBlank() && card.isNotBlank()
        TYPE_NOTIFY -> title.isNotBlank() || text.isNotBlank()
        TYPE_EVENT -> topic.isNotBlank()
        TYPE_WEBHOOK -> com.pyassist.data.WebhookCore.validateUrl(url) == null
        else -> false
    }

    /** 序列化为 actionsJson 数组元素（只写本类型相关字段，紧凑）。 */
    fun toJson(): JSONObject {
        val o = JSONObject().put("type", type)
        when (type) {
            TYPE_SCRIPT -> {
                o.put("scriptId", scriptId)
                if (params.isNotBlank()) o.put("params", params)
            }
            TYPE_PANEL_CARD -> o.put("panel", panel).put("card", card)
            TYPE_NOTIFY -> o.put("title", title).put("text", text)
            TYPE_EVENT -> {
                o.put("topic", topic)
                if (data.isNotBlank()) o.put("data", data)
            }
            TYPE_WEBHOOK -> {
                o.put("url", url)
                if (body.isNotBlank()) o.put("body", body)
            }
        }
        return o
    }

    companion object {
        const val TYPE_SCRIPT = "script"
        const val TYPE_PANEL_CARD = "panel_card"
        const val TYPE_NOTIFY = "notify"
        const val TYPE_EVENT = "event"
        const val TYPE_WEBHOOK = "webhook"

        /** 全部合法类型（编辑页类型选择器数据源）。 */
        val ALL_TYPES = listOf(TYPE_SCRIPT, TYPE_PANEL_CARD, TYPE_NOTIFY, TYPE_EVENT, TYPE_WEBHOOK)

        /** 类型 → 中文标签（UI 展示用）。 */
        fun labelOf(type: String): String = when (type) {
            TYPE_SCRIPT -> "脚本"
            TYPE_PANEL_CARD -> "面板卡"
            TYPE_NOTIFY -> "通知"
            TYPE_EVENT -> "事件"
            TYPE_WEBHOOK -> "Webhook"
            else -> type
        }

        /** 解析 actionsJson 为动作列表：坏 JSON/未知类型/缺关键字段的条目丢弃，不炸整个场景。 */
        fun parseList(actionsJson: String): List<SceneAction> {
            val arr = try {
                JSONArray(actionsJson)
            } catch (_: Exception) {
                return emptyList()
            }
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val a = SceneAction(
                    type = o.optString("type"),
                    scriptId = o.optLong("scriptId"),
                    params = o.optString("params"),
                    panel = o.optString("panel"),
                    card = o.optString("card"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    topic = o.optString("topic"),
                    data = o.optString("data"),
                    url = o.optString("url"),
                    body = o.optString("body")
                )
                if (a.type in ALL_TYPES && a.isValid()) a else null
            }
        }

        /** 动作列表 → actionsJson（落库格式）。 */
        fun toJsonArray(actions: List<SceneAction>): String =
            JSONArray().apply { actions.forEach { put(it.toJson()) } }.toString()
    }
}
