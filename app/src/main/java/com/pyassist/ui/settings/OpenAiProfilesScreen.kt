package com.pyassist.ui.settings

import androidx.compose.runtime.Composable

/**
 * OpenAI 兼容平台管理页 →（设置体系重构 P2 三合一）就地转发「大脑（LLM）」页：
 * 平台列表（名称/URL/模型/Key 内联编辑、点按即激活、增删）已平铺进该页顶部「当前平台」大卡，
 * 路由不变（PyNavHost 不动），旧入口打开即完整大脑页。
 */
@Composable
fun OpenAiProfilesScreen(onBack: () -> Unit) {
    LlmEngineSettingsScreen(onBack = onBack, onOpenOpenAiProfiles = {})
}
