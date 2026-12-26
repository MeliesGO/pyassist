package com.pyassist.ui.panel

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.pyassist.R

/**
 * 面板矢量图标集（面板2.0 图标化）：面板/卡片 icon 字段的解析中枢。
 * icon 字段优先按图标键名（如 "bulb"）解析，其次按旧 emoji 别名兼容映射；
 * 都未命中时由 [PanelGlyph] 回落为原文渲染（老面板定义不炸）。
 * RemoteViews 小组件等无 Compose 场景直接用 [resolve] 拿 drawable 资源。
 */
object PanelIcons {

    /** 一个可选图标：键名（写入 panel.json 的值）+ drawable 资源 + 中文提示名。 */
    data class Def(val key: String, val res: Int, val label: String)

    /** 图标清单（编辑器选择器的展示顺序，按用途分组排列）。 */
    val all: List<Def> = listOf(
        Def("bulb", R.drawable.ic_pan_bulb, "灯"),
        Def("power", R.drawable.ic_pan_power, "开关"),
        Def("sun", R.drawable.ic_pan_sun, "亮度/晴"),
        Def("moon", R.drawable.ic_pan_moon, "夜/睡眠"),
        Def("palette", R.drawable.ic_pan_palette, "色彩/色温"),
        Def("sliders", R.drawable.ic_pan_sliders, "滑条"),
        Def("tune", R.drawable.ic_pan_tune, "档位"),
        Def("bolt", R.drawable.ic_pan_bolt, "动作"),
        Def("home", R.drawable.ic_pan_home, "家/场景"),
        Def("speaker", R.drawable.ic_pan_speaker, "音箱"),
        Def("music", R.drawable.ic_pan_music, "音乐"),
        Def("tv", R.drawable.ic_pan_tv, "电视"),
        Def("camera", R.drawable.ic_pan_camera, "摄像头"),
        Def("fan", R.drawable.ic_pan_fan, "风扇"),
        Def("snow", R.drawable.ic_pan_snow, "制冷"),
        Def("flame", R.drawable.ic_pan_flame, "制热"),
        Def("thermo", R.drawable.ic_pan_thermo, "温度"),
        Def("drop", R.drawable.ic_pan_drop, "水/湿度"),
        Def("leaf", R.drawable.ic_pan_leaf, "植物"),
        Def("plug", R.drawable.ic_pan_plug, "插座"),
        Def("lock", R.drawable.ic_pan_lock, "门锁"),
        Def("blinds", R.drawable.ic_pan_blinds, "窗帘"),
        Def("car", R.drawable.ic_pan_car, "车"),
        Def("paw", R.drawable.ic_pan_paw, "宠物"),
        Def("weather", R.drawable.ic_pan_weather, "天气"),
        Def("rain", R.drawable.ic_pan_rain, "雨"),
        Def("bell", R.drawable.ic_pan_bell, "提醒"),
        Def("clock", R.drawable.ic_pan_clock, "定时"),
        Def("chart", R.drawable.ic_pan_chart, "状态/统计"),
        Def("sparkle", R.drawable.ic_pan_sparkle, "亮点"),
        Def("robot", R.drawable.ic_pan_robot, "机器人"),
        Def("antenna", R.drawable.ic_pan_antenna, "信号/广播"),
        Def("phone", R.drawable.ic_pan_phone, "手机/面板"),
        Def("play", R.drawable.ic_pan_play, "播放/执行"),
        Def("refresh", R.drawable.ic_pan_refresh, "刷新"),
        Def("star", R.drawable.ic_pan_star, "收藏"),
        Def("heart", R.drawable.ic_pan_heart, "喜欢"),
        Def("wrench", R.drawable.ic_pan_wrench, "工具"),
        Def("grid", R.drawable.ic_pan_grid, "通用"),
        // 家电
        Def("ac", R.drawable.ic_pan_ac, "空调"),
        Def("heater", R.drawable.ic_pan_heater, "电暖器"),
        Def("washer", R.drawable.ic_pan_washer, "洗衣机"),
        Def("fridge", R.drawable.ic_pan_fridge, "冰箱"),
        Def("oven", R.drawable.ic_pan_oven, "烤箱"),
        Def("coffee", R.drawable.ic_pan_coffee, "咖啡机"),
        Def("vacuum", R.drawable.ic_pan_vacuum, "扫地机"),
        Def("purifier", R.drawable.ic_pan_purifier, "空气净化器"),
        Def("humidifier", R.drawable.ic_pan_humidifier, "加湿器"),
        Def("kettle", R.drawable.ic_pan_kettle, "电热水壶"),
        // 安防
        Def("door", R.drawable.ic_pan_door, "门"),
        Def("motion", R.drawable.ic_pan_motion, "人体感应"),
        Def("smoke", R.drawable.ic_pan_smoke, "烟雾报警"),
        Def("shield", R.drawable.ic_pan_shield, "安防"),
        Def("key", R.drawable.ic_pan_key, "钥匙"),
        Def("siren", R.drawable.ic_pan_siren, "警报器"),
        // 照明
        Def("lamp", R.drawable.ic_pan_lamp, "台灯"),
        Def("ceiling", R.drawable.ic_pan_ceiling, "吸顶灯"),
        // 能源
        Def("battery", R.drawable.ic_pan_battery, "电量"),
        Def("solar", R.drawable.ic_pan_solar, "太阳能"),
        Def("ev", R.drawable.ic_pan_ev, "充电"),
        // 媒体
        Def("pause", R.drawable.ic_pan_pause, "暂停"),
        Def("prev", R.drawable.ic_pan_prev, "上一首"),
        Def("next", R.drawable.ic_pan_next, "下一首"),
        Def("volume", R.drawable.ic_pan_volume, "音量"),
        Def("mic", R.drawable.ic_pan_mic, "麦克风"),
        Def("cast", R.drawable.ic_pan_cast, "投屏"),
        Def("headphones", R.drawable.ic_pan_headphones, "耳机"),
        Def("gamepad", R.drawable.ic_pan_gamepad, "游戏手柄"),
        // 场景
        Def("sleep", R.drawable.ic_pan_sleep, "睡眠"),
        Def("movie", R.drawable.ic_pan_movie, "观影"),
        Def("dinner", R.drawable.ic_pan_dinner, "用餐"),
        Def("workout", R.drawable.ic_pan_workout, "健身"),
        Def("clean", R.drawable.ic_pan_clean, "清扫"),
        // 通用
        Def("calendar", R.drawable.ic_pan_calendar, "日程"),
        Def("timer", R.drawable.ic_pan_timer, "计时"),
        Def("history", R.drawable.ic_pan_history, "历史"),
        Def("settings", R.drawable.ic_pan_settings, "设置"),
        Def("warning", R.drawable.ic_pan_warning, "警告"),
        Def("check", R.drawable.ic_pan_check, "完成"),
        Def("link", R.drawable.ic_pan_link, "链接"),
        Def("globe", R.drawable.ic_pan_globe, "网络"),
        Def("message", R.drawable.ic_pan_message, "消息"),
        Def("image", R.drawable.ic_pan_image, "图片"),
        Def("location", R.drawable.ic_pan_location, "位置"),
        Def("wifi", R.drawable.ic_pan_wifi, "无线网络"),
        Def("server", R.drawable.ic_pan_server, "服务器"),
        Def("bed", R.drawable.ic_pan_bed, "卧室"),
        Def("bath", R.drawable.ic_pan_bath, "浴室"),
        Def("garage", R.drawable.ic_pan_garage, "车库"),
    )

    private val byKey: Map<String, Def> = all.associateBy { it.key }

    /** 旧 emoji / 常见写法 → 图标键名（迁移期兼容层，老面板无需改定义）。 */
    private val aliases: Map<String, String> = mapOf(
        "💡" to "bulb", "🔘" to "power", "🌞" to "sun", "☀️" to "sun", "☀" to "sun",
        "🌙" to "moon", "🎨" to "palette", "🎚" to "sliders", "🎚️" to "sliders",
        "🎛" to "tune", "🎛️" to "tune", "⚡" to "bolt", "⚡️" to "bolt",
        "🏠" to "home", "🏡" to "home", "🔊" to "speaker", "🔈" to "speaker", "📢" to "speaker",
        "🎵" to "music", "🎶" to "music", "📺" to "tv", "📷" to "camera", "📸" to "camera",
        "🌀" to "fan", "🪭" to "fan", "❄️" to "snow", "❄" to "snow", "🔥" to "flame",
        "🌡" to "thermo", "🌡️" to "thermo", "💧" to "drop", "💦" to "drop",
        "🌿" to "leaf", "🪴" to "leaf", "🔌" to "plug", "🔒" to "lock", "🔐" to "lock",
        "🪟" to "blinds", "🚗" to "car", "🚙" to "car", "🐾" to "paw",
        "🌤" to "weather", "🌤️" to "weather", "⛅" to "weather", "🌥" to "weather", "🌥️" to "weather",
        "🌧" to "rain", "🌧️" to "rain", "🌦" to "rain", "🌦️" to "rain",
        "🔔" to "bell", "⏰" to "clock", "⏱" to "clock", "⏱️" to "clock",
        "📊" to "chart", "📈" to "chart", "✨" to "sparkle", "🤖" to "robot",
        "📡" to "antenna", "📶" to "antenna", "📱" to "phone",
        "▶" to "play", "▶️" to "play", "🔄" to "refresh", "↻" to "refresh", "↺" to "refresh",
        "⭐" to "star", "🌟" to "star", "❤" to "heart", "❤️" to "heart",
        "🛠" to "wrench", "🛠️" to "wrench", "🔧" to "wrench",
        "☕" to "coffee", "🧊" to "fridge", "🧺" to "washer", "♨" to "heater", "♨️" to "heater",
        "🫖" to "kettle", "🚪" to "door", "🔑" to "key", "🛡" to "shield", "🛡️" to "shield",
        "🚨" to "siren", "🏃" to "motion", "🔋" to "battery",
        "⏸" to "pause", "⏸️" to "pause", "⏮" to "prev", "⏮️" to "prev",
        "⏭" to "next", "⏭️" to "next", "🔉" to "volume", "🎤" to "mic",
        "🎧" to "headphones", "🎮" to "gamepad", "😴" to "sleep", "🎬" to "movie",
        "🍽" to "dinner", "🍽️" to "dinner", "💪" to "workout", "🧹" to "clean",
        "📅" to "calendar", "⏲" to "timer", "⏲️" to "timer",
        "⚙" to "settings", "⚙️" to "settings", "⚠" to "warning", "⚠️" to "warning",
        "✅" to "check", "🔗" to "link", "🌐" to "globe", "💬" to "message",
        "🖼" to "image", "🖼️" to "image", "📍" to "location",
        "🛏" to "bed", "🛏️" to "bed", "🛁" to "bath",
    )

    /** 解析 icon 字段为 drawable 资源；键名/别名都未命中返回 null（调用方回落处理）。 */
    fun resolve(icon: String): Int? {
        val key = icon.trim()
        if (key.isEmpty()) return null
        byKey[key]?.let { return it.res }
        aliases[key]?.let { k -> byKey[k]?.let { return it.res } }
        // emoji 可能带变体选择符/组合符，去掉后再试一次
        val stripped = key.replace("️", "").replace("‍", "")
        if (stripped != key) aliases[stripped]?.let { k -> byKey[k]?.let { return it.res } }
        return null
    }

    /** 未命中时的兜底资源（小组件等无法回落文字渲染的场景用）。 */
    val fallbackRes: Int = R.drawable.ic_pan_grid
}

/**
 * 面板图标统一渲染：能解析为内置矢量图标则用矢量（可被 tint 染色，状态色规范生效），
 * 否则按原文（emoji 等）文字渲染，保证老面板定义不炸。
 */
@Composable
fun PanelGlyph(
    icon: String,
    size: Dp,
    tint: Color = LocalContentColor.current,
    fallbackFontSize: TextUnit = 20.sp,
    modifier: Modifier = Modifier
) {
    val res = PanelIcons.resolve(icon)
    if (res != null) {
        Icon(
            painterResource(res), contentDescription = null,
            tint = tint, modifier = modifier.then(Modifier.size(size))
        )
    } else if (icon.isNotBlank()) {
        Text(icon, fontSize = fallbackFontSize, color = tint, modifier = modifier)
    }
}
