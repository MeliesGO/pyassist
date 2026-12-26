package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager

/**
 * 系统杂项事件静态接收器（A 组低垂果实）：解锁（USER_PRESENT）/ 应用安装·更新·卸载
 * （PACKAGE_ADDED/REPLACED/REMOVED）/ 铃声模式切换（RINGER_MODE_CHANGED，拆三个事件）。
 * 全部经 EventTriggerDispatcher 统一分发（查库匹配 → 条件门控 → fire → D1 评估日志）。
 * 铃声拆三事件而非加过滤字段：零配置匹配逻辑，UI 分类列表里一目了然（⚠️ 文档外决策）。
 * 保护性系统广播，exported=true 无风险（与 PowerReceiver 同策略）；本 App 自身的包事件忽略。
 */
class SystemEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_USER_PRESENT ->
                EventTriggerDispatcher.dispatch(context, EventConfig.USER_PRESENT)
            Intent.ACTION_PACKAGE_ADDED ->
                dispatchPackage(context, intent, EventConfig.PACKAGE_ADDED)
            Intent.ACTION_PACKAGE_REPLACED ->
                dispatchPackage(context, intent, EventConfig.PACKAGE_UPDATED)
            Intent.ACTION_PACKAGE_REMOVED -> {
                // EXTRA_REPLACING=true 的 REMOVED 是"更新"的前半段，由 REPLACED 通道负责，跳过防双触发
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                dispatchPackage(context, intent, EventConfig.PACKAGE_REMOVED)
            }
            AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                val mode = (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                    ?.ringerMode ?: return
                val event = when (mode) {
                    AudioManager.RINGER_MODE_NORMAL -> EventConfig.RINGER_NORMAL
                    AudioManager.RINGER_MODE_SILENT -> EventConfig.RINGER_SILENT
                    AudioManager.RINGER_MODE_VIBRATE -> EventConfig.RINGER_VIBRATE
                    else -> return
                }
                EventTriggerDispatcher.dispatch(context, event, mapOf("mode" to mode.toString()))
            }
        }
    }

    /** 包名类事件：取 data URI 的 schemeSpecificPart 为包名进 extras（configMatches 的 pkg 字段可用）。 */
    private fun dispatchPackage(context: Context, intent: Intent, event: String) {
        val pkg = intent.data?.schemeSpecificPart ?: return
        if (pkg == "com.pyassist") return // 自己的安装/更新/卸载不触发（防自循环）
        EventTriggerDispatcher.dispatch(context, event, mapOf("package" to pkg))
    }
}
