package com.pyassist.engine

import com.pyassist.data.db.JobEntity

/**
 * 任务队列纯函数策略层（B3）：退避计算/运行窗口判定/到期判定/终态决策。
 * 全部无副作用（JVM 单测直测，见 app/src/test JobPolicyTest）；JobQueue 引擎只做 IO，终态语义一律经这里。
 *
 * 状态契约：
 * - jobs 表自身状态：PENDING/RUNNING/DONE/FAILED/CANCELLED（[ST_PENDING] 等常量）。
 * - 终态入参 status 为 run_logs 的终态：SUCCESS/FAILED/KILLED/TIMEOUT（与 LogRepository 同字符串，
 *   这里用字面量引用，保持本类零 Android 依赖）。
 */
object JobPolicy {

    // jobs 表状态
    const val ST_PENDING = "PENDING"
    const val ST_RUNNING = "RUNNING"
    const val ST_DONE = "DONE"
    const val ST_FAILED = "FAILED"
    const val ST_CANCELLED = "CANCELLED"

    /** 退避封顶（秒）：实际等待 = min(backoffSec * 2^retryCount, [BACKOFF_CAP_SEC])。 */
    const val BACKOFF_CAP_SEC = 1800L

    /** 可重试的 run_logs 终态（其余终态/超限一律 FAILED）。 */
    private val RETRYABLE = setOf("FAILED", "KILLED", "TIMEOUT")

    /** 终态决策：Retry=按退避重新排队；EnqueueChain=成功且有下一棒，入队后本任务仍落 DONE。 */
    sealed class Decision {
        /** 成功且无任务链：落 DONE。 */
        object Done : Decision()

        /** 不可重试/重试超限：落 FAILED（lastError 由引擎填终态与原因）。 */
        object Failed : Decision()

        /** 可重试失败：retryCount+1 重新排队，delaySec 秒后再次可执行。 */
        data class Retry(val delaySec: Long) : Decision()

        /** 成功且 chainJson 非空：解析入队下一棒（链错误不阻塞，记 lastError 仍 DONE）。 */
        data class EnqueueChain(val chainJson: String) : Decision()
    }

    /** 指数退避：min(base * 2^retryCount, 1800)；base<0 按 0 计。循环翻倍避免移位溢出。 */
    fun backoffDelaySec(base: Long, retryCount: Int): Long {
        var delay = base.coerceAtLeast(0L)
        var i = 0
        while (i < retryCount && delay < BACKOFF_CAP_SEC) {
            delay *= 2
            i++
        }
        return minOf(delay, BACKOFF_CAP_SEC)
    }

    /**
     * 运行窗口判定（nowMin/startMin/endMin 均为当天分钟数 0-1439）：
     * startMin 或 endMin 为 -1 = 不限；startMin<=endMin 普通窗口（闭区间）；
     * startMin>endMin 跨夜窗口（如 1320-420 = 22:00-次日 07:00，now>=start 或 now<=end 皆在窗内）。
     */
    fun isInWindow(nowMin: Int, startMin: Int, endMin: Int): Boolean {
        if (startMin < 0 || endMin < 0) return true
        return if (startMin <= endMin) nowMin in startMin..endMin
        else nowMin >= startMin || nowMin <= endMin
    }

    /** 到期判定：PENDING + runAt<=nowMs + 在运行窗口内。 */
    fun isDue(e: JobEntity, nowMs: Long, nowMin: Int): Boolean =
        e.status == ST_PENDING && e.runAt <= nowMs &&
            isInWindow(nowMin, e.windowStartMin, e.windowEndMin)

    /**
     * 终态决策（run_logs 终态 → 任务行去向）：
     * SUCCESS → chainJson 非空 [Decision.EnqueueChain] 否则 [Decision.Done]；
     * FAILED/KILLED/TIMEOUT 且 retryCount<retryMax → [Decision.Retry]（退避按当前 retryCount 计）；
     * 其余（含重试超限/未知终态）→ [Decision.Failed]。
     */
    fun onTerminal(status: String, e: JobEntity): Decision = when {
        status == "SUCCESS" ->
            if (e.chainJson.isNotBlank()) Decision.EnqueueChain(e.chainJson) else Decision.Done
        status in RETRYABLE && e.retryCount < e.retryMax ->
            Decision.Retry(backoffDelaySec(e.backoffSec, e.retryCount))
        else -> Decision.Failed
    }
}
