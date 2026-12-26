package com.pyassist.trigger.notify

/**
 * 每包通知滑动窗口限流器（省电止血）：同一包名在 [windowMs] 内放行上限 [maxPerWindow] 次，
 * 超出返回 false——调用方据此节流「叫醒 :py」的重扇出（记忆/主动开口/Watch/触发器匹配），
 * 但 dspace 原始镜像照常留痕。防群聊刷屏/ROM 更新风暴把 :py 进程反复唤起烧电。
 * 纯逻辑、进程内单实例使用（通知监听跑主进程），JVM 直测。
 */
class PackageRateLimiter(
    private val maxPerWindow: Int,
    private val windowMs: Long
) {
    private val hits = HashMap<String, ArrayDeque<Long>>()

    /** 记一次到达并判定是否放行：窗口内已满 → false（不记）；否则记入并 true。线程安全。 */
    @Synchronized
    fun allow(pkg: String, now: Long): Boolean {
        val q = hits.getOrPut(pkg) { ArrayDeque() }
        while (q.isNotEmpty() && now - q.first() > windowMs) q.removeFirst()
        if (q.size >= maxPerWindow) return false
        q.addLast(now)
        return true
    }
}