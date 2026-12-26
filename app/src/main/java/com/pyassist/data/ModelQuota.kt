package com.pyassist.data

/**
 * 模型区配额纪律（军港）：手机 filesDir 模型区上限 6GB，超出按 LRU（最久未访问）淘汰。
 * 全舰队规划约 8GB（含 Ubuntu rootfs 侧 LLM），6GB 是手机本体的硬闸。
 * 纯函数层，LRU 选择策略的 JVM 单测直测这里。
 */
object ModelQuota {

    /** 模型区配额：6GB（字节）。 */
    const val QUOTA_BYTES: Long = 6L * 1024 * 1024 * 1024

    /** lastUsedAt 存 VoiceWakeService prefs，键前缀（键 = 前缀 + 模型 id 或 voice 族 id）。 */
    const val PREFS_LAST_USED_PREFIX = "model_last_used_"

    /** 已安装模型一行账目：bytes=实际占用，lastUsedAt=最近使用/安装时间戳（0=从未记录）。 */
    data class Accounted(val id: String, val bytes: Long, val lastUsedAt: Long)

    /** 「已装总量 + 新模型」是否超配额（恰好相等不算超）。 */
    fun willExceed(installedTotalBytes: Long, incomingBytes: Long, quotaBytes: Long = QUOTA_BYTES): Boolean =
        installedTotalBytes + incomingBytes > quotaBytes

    /**
     * 超配额时的删除候选（LRU）：按 lastUsedAt 升序（最久未访问在前）逐个累加进候选，
     * 直到「已装 − 候选合计 + 新模型 ≤ 配额」停手；本身就放得下返回空列表。
     * 调用方（设置页）拿候选列表弹确认框让用户逐个删，不自动删。
     */
    fun evictionCandidates(
        installed: List<Accounted>,
        incomingBytes: Long,
        quotaBytes: Long = QUOTA_BYTES
    ): List<Accounted> {
        var after = installed.sumOf { it.bytes } + incomingBytes
        if (after <= quotaBytes) return emptyList()
        val chosen = mutableListOf<Accounted>()
        for (m in installed.sortedBy { it.lastUsedAt }) {
            if (after <= quotaBytes) break
            chosen += m
            after -= m.bytes
        }
        return chosen
    }
}
