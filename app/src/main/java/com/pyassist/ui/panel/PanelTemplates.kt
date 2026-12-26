package com.pyassist.ui.panel

import android.content.Context
import com.pyassist.data.StateStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 面板 4.0 R2 模板库：内置组合卡预设（原语树模板），点选即用再微调——降低构建门槛的主力。
 * 设计原则：全部用「免脚本即可工作」的原语（展示类 + 纯状态输入类），交互动作留空由用户
 * 在编辑器绑定脚本（绑上前该动作不执行、卡面校验提示引导）；stateKey 用语义化默认键名，
 * 同面板多张同模板卡请改 stateKey 避免互相覆盖。
 */
data class PanelTemplate(
    val id: String,
    val name: String,
    val icon: String,
    val span: Int = 1,
    /** R2 尾巴：配套脚本（文件名 → 代码）。应用模板时若面板目录不存在该文件则自动落盘——交互模板拿来即用。 */
    val scripts: List<Pair<String, String>> = emptyList(),
    val build: () -> CompositeCard2
)

object PanelTemplates {

    val all: List<PanelTemplate> = listOf(
        PanelTemplate("sys_gauge", "系统仪表", "chart", span = 1) {
            CompositeCard2(
                id = "tpl_sys_gauge", label = "系统状态", icon = "chart", span = 1,
                tree = listOf(
                    GaugeNode(key = "battery", max = 100f, unit = "%"),
                    ProgressNode(key = "storage", max = 100f, unit = "%"),
                    TextNode(value = "电量 \$battery% · 存储 \$storage%", size = "label", color = "secondary")
                )
            )
        },
        PanelTemplate("temp_humi", "温湿度卡", "thermo", span = 1) {
            CompositeCard2(
                id = "tpl_temp_humi", label = "温湿度", icon = "thermo", span = 1,
                tree = listOf(
                    RowNode(gap = 8, children = listOf(
                        ColumnNode(gap = 2, children = listOf(
                            TextNode(value = "\$temp °C", size = "title", bold = true),
                            TextNode(value = "温度", size = "label", color = "secondary")
                        )),
                        ColumnNode(gap = 2, children = listOf(
                            TextNode(value = "\$humi %", size = "title", bold = true, color = "tertiary"),
                            TextNode(value = "湿度", size = "label", color = "secondary")
                        ))
                    )),
                    SparklineNode(key = "temp_hist", height = 40),
                    TextNode(value = "历史由脚本写入：panel.set(\"temp_hist\", \"21,22,23\")", size = "label", color = "secondary", maxLines = 3)
                )
            )
        },
        PanelTemplate("trend", "趋势卡", "chart", span = 2) {
            CompositeCard2(
                id = "tpl_trend", label = "趋势", icon = "chart", span = 2,
                tree = listOf(
                    RowNode(gap = 8, children = listOf(
                        TextNode(value = "\$hist_title", size = "title", bold = true),
                        BadgeNode(text = "最新 \$hist_last", color = "primary")
                    )),
                    SparklineNode(key = "hist", height = 64),
                    TextNode(value = "脚本把逗号分隔数字写进 hist 键即可", size = "label", color = "secondary")
                )
            )
        },
        PanelTemplate("counter", "计数器", "tune", span = 1) {
            CompositeCard2(
                id = "tpl_counter", label = "计数器", icon = "tune", span = 1,
                tree = listOf(
                    StepperNode(label = "数量", key = "count", min = 0f, max = 999f, step = 1f),
                    TextNode(value = "当前：\$count", size = "body", color = "secondary")
                )
            )
        },
        PanelTemplate("switch_pair", "双开关排", "power", span = 1) {
            CompositeCard2(
                id = "tpl_switch_pair", label = "开关", icon = "power", span = 1,
                tree = listOf(
                    ToggleNode(label = "开关 A", stateKey = "sw_a"),
                    ToggleNode(label = "开关 B", stateKey = "sw_b"),
                    TextNode(value = "绑定脚本：编辑此卡 → 原语树 JSON 给 toggle 加 script/binding", size = "label", color = "secondary", maxLines = 3)
                )
            )
        },
        PanelTemplate("mode_pick", "模式选择", "tune", span = 1) {
            CompositeCard2(
                id = "tpl_mode", label = "模式", icon = "tune", span = 1,
                tree = listOf(
                    SegmentedNode(label = "工作模式", stateKey = "work_mode", options = listOf("专注", "会议", "休息")),
                    TextNode(value = "当前：\$work_mode", size = "body", color = "secondary")
                )
            )
        },
        PanelTemplate("note", "速记卡", "wrench", span = 1) {
            CompositeCard2(
                id = "tpl_note", label = "速记", icon = "edit", span = 1,
                tree = listOf(
                    TextFieldNode(label = "记点什么", binding = "note", stateKey = "note", hint = "输完按回车"),
                    BoxNode(color = "surface", pad = 8, children = listOf(
                        TextNode(value = "\$note", size = "body", color = "secondary")
                    ))
                )
            )
        },
        PanelTemplate("device_tile", "设备磁贴", "home", span = 1) {
            CompositeCard2(
                id = "tpl_device", label = "设备", icon = "home", span = 1,
                tree = listOf(
                    RowNode(gap = 10, children = listOf(
                        IconNode(name = "home", size = 30, color = "primary"),
                        ColumnNode(gap = 2, children = listOf(
                            TextNode(value = "\$device_name", size = "title", bold = true),
                            BadgeNode(text = "状态：\$device_state", color = "secondary")
                        ))
                    )),
                    ProgressNode(key = "device_level", max = 100f, unit = "%"),
                    TextNode(value = "绑定脚本后：toggle/button 即可控制设备", size = "label", color = "secondary", maxLines = 2)
                )
            )
        }
    )

    fun byId(id: String): PanelTemplate? = all.firstOrNull { it.id == id }
    fun library(): List<PanelTemplate> = all + interactive

    // ── 交互模板（带自包含配套脚本：读 intent_extra 参数 → panel 状态/数据层，装上即能跑） ──

    private val THERMO_SCRIPT = "thermo_panel.py" to """# 空调控制模板脚本：虚拟空调——把 power/temp/mode 参数落成面板状态并记日志
from pyassist import panel, intent_extra

ex = intent_extra() or {}
if "power" in ex:
    panel.set("power", ex["power"])
    panel.log("电源 → " + ex["power"])
if "temp" in ex:
    panel.set("temp", ex["temp"])
    panel.log("温度 → " + ex["temp"] + "°C")
if "mode" in ex:
    panel.set("mode", ex["mode"])
    panel.log("模式 → " + ex["mode"])
"""

    private val NOTE_SCRIPT = "note_panel.py" to """# 速记流水模板脚本：把 note 参数追加进面板数据层，最新一条回写卡面
from pyassist import panel, intent_extra

ex = intent_extra() or {}
note = ex.get("note")
if note:
    panel.data_append("history", note)
    notes = panel.data_get("history") or []
    panel.set("note_last", notes[-1])
    panel.set("note_count", str(len(notes)))
    panel.log("已记录（共 %d 条）" % len(notes))
"""

    private val VOTE_SCRIPT = "vote_panel.py" to """# 点赞计数模板脚本：vote 参数 up/down → 数据层计数，回写卡面
from pyassist import panel, intent_extra

ex = intent_extra() or {}
vote = ex.get("vote")
if vote in ("up", "down"):
    counts = panel.data_get("votes") or {}
    up = int(counts.get("up", 0)) + (1 if vote == "up" else 0)
    down = int(counts.get("down", 0)) + (1 if vote == "down" else 0)
    panel.data_set("votes", {"up": up, "down": down})
    panel.set("up", str(up))
    panel.set("down", str(down))
"""

    val interactive: List<PanelTemplate> = listOf(
        PanelTemplate("ac_ctrl", "空调控制卡", "snow", span = 1, scripts = listOf(THERMO_SCRIPT)) {
            CompositeCard2(
                id = "tpl_ac", label = "空调", icon = "snow", span = 1, accent = "primary",
                tree = listOf(
                    ToggleNode(label = "电源", binding = "power", script = THERMO_SCRIPT.first, stateKey = "power"),
                    SliderNode(label = "温度", binding = "temp", script = THERMO_SCRIPT.first,
                        min = 16f, max = 30f, step = 1f, unit = "°C", stateKey = "temp"),
                    SegmentedNode(label = "模式", binding = "mode", script = THERMO_SCRIPT.first,
                        options = listOf("制冷", "制热", "送风"), stateKey = "mode"),
                    TextNode(value = "\$mode · \$temp°C", size = "label", color = "secondary")
                )
            )
        },
        PanelTemplate("note_flow", "速记流水卡", "wrench", span = 1, scripts = listOf(NOTE_SCRIPT)) {
            CompositeCard2(
                id = "tpl_note_flow", label = "速记流水", icon = "wrench", span = 1,
                tree = listOf(
                    TextFieldNode(label = "记一条", binding = "note", script = NOTE_SCRIPT.first,
                        stateKey = "note", hint = "输完按回车"),
                    TextNode(value = "最新：\$note_last（共 \$note_count 条）", size = "label", color = "secondary"),
                    ProgressNode(key = "note_count", max = 50f, unit = " 条")
                )
            )
        },
        PanelTemplate("vote", "点赞计数卡", "star", span = 1, scripts = listOf(VOTE_SCRIPT)) {
            CompositeCard2(
                id = "tpl_vote", label = "投票", icon = "star", span = 1,
                tree = listOf(
                    ActionRowNode(actions = listOf(
                        MiniAction(icon = "heart", label = "👍 赞", script = VOTE_SCRIPT.first, fixed = mapOf("vote" to "up")),
                        MiniAction(icon = "bolt", label = "👎 踩", script = VOTE_SCRIPT.first, fixed = mapOf("vote" to "down"))
                    )),
                    TextNode(value = "👍 \$up · 👎 \$down", size = "title", bold = true)
                )
            )
        }
    )
}

// ─── R3 卡片包 v1：用户自存模板（可复用组合卡的导入/导出/管理） ───
// 存储：state.db state_kv[panel_user_templates]（旧 filesDir/panel_user_templates.json 仅首次迁移只读读取）；
// 导出/导入：剪贴板 JSON（带 kind 防误粘贴），跨设备迁移需重绑脚本（@uuid 不跨设备）。

object PanelUserTemplates {

    const val EXPORT_KIND = "pyassist_panel_template"

    data class UserTemplate(val name: String, val icon: String, val card: CompositeCard2)

    fun file(context: android.content.Context): File =
        File(context.filesDir, "panel_user_templates.json")

    private fun parseTemplates(text: String?): List<UserTemplate> = try {
        val arr = Json.parseToJsonElement(text ?: "[]").jsonArray
        arr.map { el ->
            val o = el.jsonObject
            UserTemplate(
                name = o["name"]?.toString()?.trim('"') ?: "未命名",
                icon = o["icon"]?.toString()?.trim('"') ?: "star",
                card = PanelStore.json.decodeFromJsonElement(
                    CompositeCard2.serializer(),
                    o["card"] ?: buildJsonObject { }
                )
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun encodeTemplates(list: List<UserTemplate>): String =
        buildJsonArray {
            list.forEach { t ->
                add(buildJsonObject {
                    put("name", JsonPrimitive(t.name))
                    put("icon", JsonPrimitive(t.icon))
                    put("card", PanelStore.json.encodeToJsonElement(CompositeCard2.serializer(), t.card))
                })
            }
        }.toString()

    private fun store(context: Context): StateStore = StateStore.get(context)

    fun load(context: Context): List<UserTemplate> = parseTemplates(
        runCatching {
            store(context).getJson(StateStore.domainPanelUserTemplates(), file(context), "[]")
        }.getOrNull()
    )

    fun save(context: Context, list: List<UserTemplate>) {
        try {
            store(context).putJson(StateStore.domainPanelUserTemplates(), encodeTemplates(list))
        } catch (_: Exception) {
        }
    }

    /** 新增/覆盖同名模板。 */
    fun add(context: Context, name: String, icon: String, card: CompositeCard2) {
        runCatching {
            store(context).mutateJson(
                StateStore.domainPanelUserTemplates(), file(context), "[]"
            ) { cur ->
                encodeTemplates(parseTemplates(cur).filter { it.name != name } + UserTemplate(name, icon, card))
            }
        }
    }

    fun remove(context: Context, name: String) {
        runCatching {
            store(context).mutateJson(
                StateStore.domainPanelUserTemplates(), file(context), "[]"
            ) { cur ->
                encodeTemplates(parseTemplates(cur).filter { it.name != name })
            }
        }
    }

    /** 导出 JSON（剪贴板载体）：带 kind 字段防误粘贴。 */
    fun exportJson(t: UserTemplate): String = buildJsonObject {
        put("kind", JsonPrimitive(EXPORT_KIND))
        put("name", JsonPrimitive(t.name))
        put("icon", JsonPrimitive(t.icon))
        put("card", PanelStore.json.encodeToJsonElement(CompositeCard2.serializer(), t.card))
    }.toString()

    /** 从剪贴板 JSON 导入；非法/非模板 JSON 返回 null。 */
    fun importJson(text: String): UserTemplate? {
        return try {
            val o = Json.parseToJsonElement(text).jsonObject
            if (o["kind"]?.toString()?.trim('"') != EXPORT_KIND) null
            else UserTemplate(
                name = o["name"]?.toString()?.trim('"')?.take(24) ?: "导入模板",
                icon = o["icon"]?.toString()?.trim('"')?.take(8) ?: "star",
                card = PanelStore.json.decodeFromJsonElement(
                    CompositeCard2.serializer(), o["card"] ?: buildJsonObject { }
                )
            )
        } catch (_: Exception) {
            null
        }
    }
}
