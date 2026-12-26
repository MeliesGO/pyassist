package com.pyassist.api

/**
 * AI 主动消息通知分档（纯函数，无 Android 依赖）。
 * 契约：消息永远留系统通知痕迹——ALERT 响铃悬浮，QUIET 入栏不响；
 * silent/免打扰/前台只降档，禁止整段吞掉通知。
 */
object ChatNotifyPolicy {

    enum class Level { ALERT, QUIET }

    /**
     * 分档：非静默 × 非免打扰 × 非前台 → 响铃悬浮；其余一律静默入栏。
     * silent=日报/挖掘摘要类（眼色闸主动降档）；quietHours=22-07；foreground=用户正盯着 App。
     */
    fun level(silent: Boolean, quietHours: Boolean, foreground: Boolean): Level =
        if (!silent && !quietHours && !foreground) Level.ALERT else Level.QUIET
}
