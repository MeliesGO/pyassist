package com.pyassist.trigger.event

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * EVENT 触发器的 configJson（Part 1.6 契约为 {"event":"power_connected"}）。
 * 事件取值契约见 [ALL]：电源/屏幕/耳机五种 + network_change + shake（摇一摇）
 * + Step 27 新增四个带过滤字段的事件：wifi_connected（ssid）/ bt_device_connected（device，断开同）
 * / sms_received（keyword）/ app_foreground（pkg）。
 * + 新增事件：battery_level（电量阈值）/ usb_connected（USB 连接）/ volume_changed（音量变化）
 *   / airplane_mode（飞行模式）/ hotspot（热点状态）/ low_memory（内存不足）/ download_complete（下载完成）
 * + nfc_tag（NFC 标签，过滤字段 tag_id 精确 / ndef_contains 包含，NfcTrampolineActivity 跳板投递）
 * + geofence（地理围栏：lat/lng 圆心 + radius_m 半径 + transition 进入/离开 + dwell_sec 停留确认，
 *   分发不在 Receiver——GeoFenceMonitor 被动定位 + WorkManager 兜底取位逐围栏评估状态机迁移）
 *
 * 过滤字段全部可选、空串=不过滤；匹配逻辑在 EventTriggerDispatcher.configMatches。
 * debounceSec = 触发器级最小触发间隔（D2）：经 TriggerDebounce 跨进程限频，被拦不落评估日志。
 */
@Serializable
data class EventConfig(
    val event: String = "",
    /** wifi_connected：目标 SSID（空=任何 WiFi 连接都触发）。 */
    val ssid: String = "",
    /** bt_device_connected/disconnected：设备名子串或完整 MAC（空=任何设备）。 */
    val device: String = "",
    /** sms_received：正文或发送方包含该关键词才触发（空=任何短信）。 */
    val keyword: String = "",
    /** app_foreground：前台切换到的目标 App 包名（空=不过滤，不建议，事件极频繁）。 */
    @SerialName("package") val pkg: String = "",
    /** nfc_tag：标签 ID（hex 大写）精确匹配（空=任何 NFC 标签）。 */
    @SerialName("tag_id") val tagId: String = "",
    /** nfc_tag：NDEF 文本包含该子串才触发（空=不过滤）。 */
    @SerialName("ndef_contains") val ndefContains: String = "",
    /** battery_level：电量阈值（0-100）。 */
    val threshold: Int = 0,
    /** battery_level：比较方向 "above"（达到阈值）或 "below"（低于阈值）。 */
    val direction: String = "above",
    /** geofence：围栏圆心纬度。 */
    val lat: Double = 0.0,
    /** geofence：围栏圆心经度。 */
    val lng: Double = 0.0,
    /** geofence：半径（米），>0 才参与监控评估。 */
    @SerialName("radius_m") val radiusM: Int = 0,
    /** geofence：关注迁移 "enter"（进入）/ "exit"（离开）/ "both"（都要）。 */
    val transition: String = "both",
    /** geofence：停留确认秒数——新位置持续这么久才认定迁移（0=立即，边界抖动抑制之一）。 */
    @SerialName("dwell_sec") val dwellSec: Int = 0,
    /** D2 触发器级防抖：两次 fire 的最小间隔（秒），0=不限。限频语义（记录放行时刻），跨进程。 */
    val debounceSec: Int = 0
) {
    /** 序列化为落库的 configJson 字符串。 */
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        const val POWER_CONNECTED = "power_connected"
        const val POWER_DISCONNECTED = "power_disconnected"
        const val SCREEN_ON = "screen_on"
        const val SCREEN_OFF = "screen_off"
        const val HEADSET_PLUG = "headset_plug"
        const val NETWORK_CHANGE = "network_change"
        const val BT_DEVICE_CONNECTED = "bt_device_connected"
        const val BT_DEVICE_DISCONNECTED = "bt_device_disconnected"
        const val SHAKE = "shake"

        // Step 27
        const val WIFI_CONNECTED = "wifi_connected"
        const val SMS_RECEIVED = "sms_received"
        const val APP_FOREGROUND = "app_foreground"

        // 新增事件
        const val BATTERY_LEVEL = "battery_level"
        const val USB_CONNECTED = "usb_connected"
        const val USB_DISCONNECTED = "usb_disconnected"
        const val AIRPLANE_MODE = "airplane_mode"
        const val HOTSPOT_CHANGED = "hotspot_changed"
        const val LOW_MEMORY = "low_memory"
        const val DOWNLOAD_COMPLETE = "download_complete"

        // A 组低垂果实（静态 Receiver / 已有服务顺路扩展）
        const val BOOT_COMPLETED = "boot_completed"
        const val USER_PRESENT = "user_present"
        const val PACKAGE_ADDED = "package_added"
        const val PACKAGE_UPDATED = "package_updated"
        const val PACKAGE_REMOVED = "package_removed"
        const val RINGER_NORMAL = "ringer_normal"
        const val RINGER_SILENT = "ringer_silent"
        const val RINGER_VIBRATE = "ringer_vibrate"
        const val DND_ON = "dnd_on"
        const val DND_OFF = "dnd_off"

        // NFC 标签（NfcTrampolineActivity 跳板投递，过滤字段 tag_id / ndef_contains）
        const val NFC_TAG = "nfc_tag"

        // 地理围栏（GeoFenceMonitor 被动定位+周期兜底评估迁移，字段 lat/lng/radius_m/transition/dwell_sec）
        const val GEOFENCE = "geofence"

        /** 事件值 → 中文标签（单一来源）。 */
        private val LABELS = mapOf(
            POWER_CONNECTED to "充电连接",
            POWER_DISCONNECTED to "充电断开",
            BATTERY_LEVEL to "电量达到阈值",
            SCREEN_ON to "屏幕点亮",
            SCREEN_OFF to "屏幕熄灭",
            HEADSET_PLUG to "耳机插入（有线）",
            BT_DEVICE_CONNECTED to "蓝牙设备连接",
            BT_DEVICE_DISCONNECTED to "蓝牙设备断开",
            WIFI_CONNECTED to "WiFi 连接到网络",
            USB_CONNECTED to "USB 连接",
            USB_DISCONNECTED to "USB 断开",
            SMS_RECEIVED to "收到短信",
            APP_FOREGROUND to "应用切换到前台",
            NETWORK_CHANGE to "网络变化",
            AIRPLANE_MODE to "飞行模式切换",
            HOTSPOT_CHANGED to "热点状态变化",
            LOW_MEMORY to "内存不足",
            DOWNLOAD_COMPLETE to "下载完成",
            SHAKE to "摇一摇",
            BOOT_COMPLETED to "开机完成",
            USER_PRESENT to "解锁屏幕",
            PACKAGE_ADDED to "应用安装",
            PACKAGE_UPDATED to "应用更新",
            PACKAGE_REMOVED to "应用卸载",
            RINGER_NORMAL to "切换到响铃",
            RINGER_SILENT to "切换到静音",
            RINGER_VIBRATE to "切换到振动",
            DND_ON to "勿扰开启",
            DND_OFF to "勿扰关闭",
            NFC_TAG to "NFC 标签",
            GEOFENCE to "地理围栏"
        )

        /**
         * 事件分组（分类选择器与总览展示用）：分类名 → 事件值（有序）。
         * 新增事件 = 在此登记 + LABELS 加标签 + 对应 Receiver 分发，三处缺一不可。
         */
        val CATEGORIES: List<Pair<String, List<String>>> = listOf(
            "电源 / 电池" to listOf(POWER_CONNECTED, POWER_DISCONNECTED, BATTERY_LEVEL, USB_CONNECTED, USB_DISCONNECTED),
            "屏幕 / 交互" to listOf(SCREEN_ON, SCREEN_OFF, USER_PRESENT, SHAKE, HEADSET_PLUG),
            "网络" to listOf(WIFI_CONNECTED, NETWORK_CHANGE, HOTSPOT_CHANGED, AIRPLANE_MODE),
            "蓝牙设备" to listOf(BT_DEVICE_CONNECTED, BT_DEVICE_DISCONNECTED),
            "应用" to listOf(APP_FOREGROUND, PACKAGE_ADDED, PACKAGE_UPDATED, PACKAGE_REMOVED),
            "通信" to listOf(SMS_RECEIVED, NFC_TAG),
            "系统状态" to listOf(BOOT_COMPLETED, RINGER_NORMAL, RINGER_SILENT, RINGER_VIBRATE, DND_ON, DND_OFF, LOW_MEMORY, DOWNLOAD_COMPLETE),
            "位置" to listOf(GEOFENCE)
        )

        /** 全部事件（扁平，顺序 = CATEGORIES 展开顺序；摘要/校验用）。 */
        val ALL: List<Pair<String, String>> =
            CATEGORIES.flatMap { (_, events) -> events.map { it to (LABELS[it] ?: it) } }

        /** 事件值 → 中文标签；未知值原样返回。 */
        fun labelOf(event: String): String = LABELS[event] ?: event

        private val json = Json { ignoreUnknownKeys = true }

        /** 解析 configJson；空串/非法 JSON 返回 null。 */
        fun parse(configJson: String): EventConfig? = try {
            json.decodeFromString(serializer(), configJson)
        } catch (_: Exception) {
            null
        }
    }
}
