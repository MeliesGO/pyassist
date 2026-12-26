package com.pyassist.ui.panel

import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * 旧版 panel.yaml 解析（只读，供一次性迁移）：旧控件模型 → PanelSpec2。
 * 迁移映射：button→ActionCard(sendState 保留旧"全部控件值进 extras"行为)、
 * label→CustomCard 通栏文本、output→OutputCard、status→StatusCard、
 * input/toggle(裸)/progress→CustomCard 展示态（P2 编辑器接管后再改形态）、separator→分节。
 */
object PanelLegacyParser {

    fun parse(file: File): PanelSpec2? {
        if (!file.exists()) return null
        return try {
            val yaml = Yaml()
            val data = yaml.load(file.inputStream()) as? Map<*, *> ?: return null
            parseMap(data)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseMap(data: Map<*, *>): PanelSpec2 {
        val name = data["name"]?.toString() ?: "面板"
        val icon = data["icon"]?.toString() ?: "📱"
        val rawControls = data["controls"] as? List<*> ?: emptyList<Any>()

        // 旧面板把所有控件值塞进按钮 extras；存在输入类控件时迁移出的 ActionCard 需 sendState
        val hasInputs = rawControls.any { c ->
            val t = (c as? Map<*, *>)?.get("type")?.toString()
            t == "input" || t == "toggle" || t == "progress"
        }

        val sections = mutableListOf<SectionSpec2>()
        var current = mutableListOf<CardSpec2>()
        fun flush() {
            if (current.isNotEmpty()) sections.add(SectionSpec2("", current.toList()))
            current = mutableListOf()
        }

        for (item in rawControls) {
            val map = item as? Map<*, *> ?: continue
            val type = map["type"]?.toString() ?: continue
            val id = map["id"]?.toString() ?: ""
            when (type) {
                "button" -> current.add(
                    ActionCard2(
                        id = id,
                        label = map["label"]?.toString() ?: "",
                        icon = map["icon"]?.toString() ?: "",
                        script = map["script"]?.toString() ?: "",
                        confirm = map["confirm"]?.toString() ?: "",
                        color = map["color"]?.toString() ?: "primary",
                        sendState = hasInputs
                    )
                )
                "label" -> current.add(
                    CustomCard2(
                        id = id, layout = "wide",
                        label = map["text"]?.toString() ?: ""
                    )
                )
                "output" -> current.add(OutputCard2(id = id.ifBlank { "output" }))
                "status" -> current.add(
                    StatusCard2(id = id, label = id, stateKey = id)
                )
                "input" -> current.add(
                    CustomCard2(
                        id = id, layout = "wide",
                        label = map["label"]?.toString()?.ifBlank { id } ?: id,
                        icon = "⌨️",
                        subtitle = "\$$id"
                    )
                )
                "toggle" -> current.add(
                    CustomCard2(
                        id = id, layout = "wide",
                        label = map["label"]?.toString()?.ifBlank { id } ?: id,
                        icon = "🔘",
                        subtitle = "\$$id"
                    )
                )
                "progress" -> current.add(
                    CustomCard2(
                        id = id, layout = "wide",
                        label = (map["label"]?.toString() ?: "").ifBlank { id },
                        icon = "⏳",
                        progress = ProgressSpec2(key = id, max = (map["max"] as? Int)?.toFloat() ?: 100f)
                    )
                )
                "separator" -> flush()
            }
        }
        flush()
        return PanelSpec2(name = name, icon = icon, columns = 2, sections = sections)
    }
}
