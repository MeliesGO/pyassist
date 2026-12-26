package com.pyassist.ui.settings

import androidx.compose.runtime.Composable

/**
 * 语音合成（TTS）管理页 →（设置体系重构 P2 二合一）就地转发「语音助手」页：
 * TTS 引擎/音色/风格/静音不播报已并入该页「语音合成」组，模型下载统一收编模型库（军港）。
 * 路由不变（PyNavHost 不动），旧入口打开即完整的「声音」页。
 */
@Composable
fun TtsEngineSettingsScreen(onBack: () -> Unit) {
    VoiceWakeSettingsScreen(onBack = onBack)
}
