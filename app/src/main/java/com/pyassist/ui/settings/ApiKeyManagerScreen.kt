package com.pyassist.ui.settings

import androidx.compose.runtime.Composable
import com.pyassist.trigger.voice.VoiceWakeService

/** 单个 API Key 的展示元数据（存储键为 VoiceWakeService 的 prefs 常量，消费方不变）；hub 页读注册表统计数量，故为 internal。 */
internal data class ApiKeySpec(
    val prefKey: String,
    val title: String,
    val usage: String,
    val hint: String,
    val emptyHint: String
)

/** 独立 Key 注册表（OpenAI 兼容 Key 跟随平台、随平台管理，见「大脑（LLM）」页平台列表）：新增独立密钥在此追加一项。 */
internal val API_KEY_SPECS = listOf(
    ApiKeySpec(
        prefKey = VoiceWakeService.KEY_API_KEY,
        title = "MiMo API Key",
        usage = "意图解析（MiMo 云端）、AI 代码生成、语音合成（云端）三处共用",
        hint = "MiMo 开放平台的 API Key",
        emptyHint = "未配置时使用内置 Key"
    )
)

/**
 * API Key 管理页 →（设置体系重构 P2 三合一）就地转发「大脑（LLM）」页：
 * 独立 Key（MiMo）与平台 Key 已全部并入该页（「API Key」组 + 平台列表内联编辑），
 * 路由不变（PyNavHost 不动），旧入口打开即完整大脑页。
 */
@Composable
fun ApiKeyManagerScreen(onBack: () -> Unit, onOpenOpenAiProfiles: () -> Unit) {
    LlmEngineSettingsScreen(onBack = onBack, onOpenOpenAiProfiles = onOpenOpenAiProfiles)
}
