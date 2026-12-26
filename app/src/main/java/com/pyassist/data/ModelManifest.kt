package com.pyassist.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 小模型舰队清单（军港）解析层：assets/models.json → [ModelEntry] 列表。
 * 纯 JVM 逻辑（无 Android 依赖），清单 schema 校验与单测直测都在这。
 *
 * 清单语义：每型号一条（id 稳定），wired=已有消费接线（设置页可下载/删除），
 * delegate 非空时下载/状态/删除委派给对应管理器（voice:* → VoiceModelManager，
 * llamacpp → LlamaCppManager），空 = ModelManager 自管下载（filesDir/models/<族>/<id>/）。
 */
object ModelManifest {

    /** 模型文件一条：path=落盘相对路径，url_primary 优先镜像，url_fallback 兜底，sha256 可省略。 */
    @Serializable
    data class ModelFile(
        val path: String,
        @SerialName("url_primary") val urlPrimary: String,
        @SerialName("url_fallback") val urlFallback: String = "",
        val sha256: String = ""
    )

    /** 模型一条。sizeBytes=规划体积（0=未定，仅登记）；files 为空=暂不可下载（未接线占位）。 */
    @Serializable
    data class ModelEntry(
        val id: String,
        val family: String,
        val display: String,
        val sizeBytes: Long = 0,
        val wired: Boolean = false,
        val delegate: String = "",
        val desc: String = "",
        val files: List<ModelFile> = emptyList()
    )

    @Serializable
    private data class Manifest(val version: Int = 1, val models: List<ModelEntry> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    /** 合法模型族（与调研报告舰队规划一致）。 */
    private val FAMILIES = setOf("tts", "asr", "llm", "vlm")

    /**
     * 解析清单（纯函数）：JSON 语法错/重复 id/未知族名一律抛 IllegalArgumentException，
     * 让 assets 打包错误在启动即暴露，而不是到设置页才静默空白。
     */
    fun parse(text: String): List<ModelEntry> {
        val manifest = runCatching { json.decodeFromString<Manifest>(text) }
            .getOrElse { throw IllegalArgumentException("models.json 解析失败: ${it.message}") }
        val ids = manifest.models.map { it.id }
        require(ids.distinct().size == ids.size) { "models.json 存在重复模型 id" }
        manifest.models.forEach { entry ->
            require(entry.family in FAMILIES) { "models.json 未知模型族: ${entry.family}（${entry.id}）" }
            require(entry.id.isNotBlank() && entry.display.isNotBlank()) { "models.json 条目缺 id/display: $entry" }
        }
        return manifest.models
    }
}
