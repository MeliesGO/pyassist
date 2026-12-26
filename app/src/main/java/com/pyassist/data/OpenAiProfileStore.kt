package com.pyassist.data

import android.content.SharedPreferences
import com.pyassist.trigger.voice.VoiceWakeService
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * OpenAI 兼容多平台配置仓库：平台列表（名称/Base URL/模型/Key）序列化为 JSON 存 voice_wake prefs，
 * 激活平台的值自动同步到旧版单端点键（openai_base_url/openai_model/openai_api_key）——
 * 消费方 VoiceCommandDispatcher → Python pyext 全链路仍读旧键，零改动兼容。
 */
object OpenAiProfileStore {
    const val KEY_PROFILES_JSON = "openai_profiles_json"
    const val KEY_ACTIVE_ID = "openai_active_id"

    private val JSON = Json { ignoreUnknownKeys = true }

    /** 一个 OpenAI 兼容平台（如 DeepSeek / 通义 / OpenAI 官方），id 为列表内唯一标识。 */
    @Serializable
    data class Profile(
        val id: String,
        val name: String,
        val baseUrl: String,
        val model: String = "",
        val apiKey: String = ""
    )

    /** 读平台列表；首次从旧版单端点键迁移为单个「默认端点」平台（未配置过则空表）。 */
    fun load(prefs: SharedPreferences): List<Profile> {
        val json = prefs.getString(KEY_PROFILES_JSON, null)
        if (json != null) {
            return try {
                JSON.decodeFromString<List<Profile>>(json)
            } catch (_: Exception) {
                emptyList()
            }
        }
        // 旧版迁移：单端点三键 → 单平台
        val url = prefs.getString(VoiceWakeService.KEY_OPENAI_URL, "") ?: ""
        val key = prefs.getString(VoiceWakeService.KEY_OPENAI_API_KEY, "") ?: ""
        if (url.isBlank() && key.isBlank()) return emptyList()
        return listOf(
            Profile(
                id = newId(),
                name = "默认端点",
                baseUrl = url,
                model = prefs.getString(VoiceWakeService.KEY_OPENAI_MODEL, "") ?: "",
                apiKey = key
            )
        )
    }

    /** 当前激活平台（active_id 命中项，否则取第一个；无平台返回 null）。 */
    fun activeProfile(prefs: SharedPreferences): Profile? {
        val profiles = load(prefs)
        val activeId = prefs.getString(KEY_ACTIVE_ID, null)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    }

    /**
     * 保存平台列表并激活指定平台（activeId 不在列表中时自动落到第一个）。
     * Kotlin→Kotlin：激活值同步写旧键，供 VoiceCommandDispatcher 每次分发时读取传给 Python。
     */
    fun save(prefs: SharedPreferences, profiles: List<Profile>, activeId: String?) {
        val active = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
        prefs.edit()
            .putString(KEY_PROFILES_JSON, JSON.encodeToString(profiles))
            .putString(KEY_ACTIVE_ID, active?.id)
            .putString(VoiceWakeService.KEY_OPENAI_URL, active?.baseUrl?.trim() ?: "")
            .putString(VoiceWakeService.KEY_OPENAI_MODEL, active?.model?.trim() ?: "")
            .putString(VoiceWakeService.KEY_OPENAI_API_KEY, active?.apiKey?.trim() ?: "")
            .apply()
    }

    /** 生成新平台 id（时间戳 36 进制，列表内唯一足够）。 */
    fun newId(): String = "oa_" + java.lang.Long.toString(System.currentTimeMillis(), 36)
}
