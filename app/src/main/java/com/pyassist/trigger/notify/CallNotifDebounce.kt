package com.pyassist.trigger.notify

/**
 * 通话类通知防抖（纯逻辑，可单测）：语音/视频通话邀请在响铃期间会被反复更新重投
 * （微信 voip channel 每次响铃/状态变化都触发 onNotificationPosted），同一通话窗口内只放行首次触发。
 *
 * 识别规则：通知 channelId 含 "voip" 或 "call"（大小写不敏感）——微信（…#voip_ringtone_channel_…）、
 * QQ 等通话邀请走专属 channel，不依赖文案解析；普通消息通知不受影响。
 * 状态仅存内存（服务进程级）：进程重启后同一通仍在响铃的电话会再放行一次，可接受。
 */
class CallNotifDebounce(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** key = "pkg|channelId" → 上次放行时刻。 */
    private val lastFired = HashMap<String, Long>()

    /** 通话类通知在窗口期内只放行首次；非通话类（channelId 不含 voip/call 或为空）恒放行。 */
    @Synchronized
    fun shouldFire(pkg: String, channelId: String?): Boolean {
        if (!isCallLikeChannel(channelId)) return true
        val key = "$pkg|${channelId.orEmpty()}"
        val t = now()
        // 防泄漏：超过 4 倍窗口未见的老键清掉（通话 channel 键天然稀少，这只是兜底）
        lastFired.entries.removeIf { t - it.value > windowMs * 4 }
        val last = lastFired[key]
        if (last != null && t - last < windowMs) return false
        lastFired[key] = t
        return true
    }

    companion object {
        /** 防抖窗口：一通电话的响铃周期（微信约 45s）内只触发一次。 */
        const val DEFAULT_WINDOW_MS = 60_000L

        /** 通话类 channel 判定：channelId 含 voip/call（小写后子串匹配）。 */
        fun isCallLikeChannel(channelId: String?): Boolean {
            val c = channelId?.lowercase() ?: return false
            return "voip" in c || "call" in c
        }
    }
}
