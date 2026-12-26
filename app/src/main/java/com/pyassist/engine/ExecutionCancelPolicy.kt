package com.pyassist.engine

import com.pyassist.data.LogRepository

/** 任务级取消契约纯逻辑（Phase 1）：宽限期、取消原因与主进程终态归一。 */
object ExecutionCancelPolicy {
    /** 取消宽限期：等待任务协作退出/异步注入的时限，到期仍未回报才强制停 :py 进程兜底。 */
    const val GRACE_MS = 5_000L

    const val REASON_USER = "user"
    const val REASON_TIMEOUT = "timeout"
    const val REASON_STOP_ALL = "stop_all"

    /** runner 捕获 ScriptCancelled 后的回吐错误文案（Python/ Kotlin 双端契约）。 */
    const val CANCELLED_ERROR = "任务已取消"

    /**
     * 主进程是终态唯一解释者：任务自报 CANCELED 时按发起原因归一——
     * 手动停止优先（竞态窗口内一律不续跑）→ KILLED，超时取消 → TIMEOUT，
     * 其余（未来自主取消）保留 CANCELED；非 CANCELED 终态原样透传。
     */
    fun normalizeTerminalStatus(status: String, manualStop: Boolean, timedOut: Boolean): String =
        if (status != LogRepository.STATUS_CANCELED) status
        else when {
            manualStop -> LogRepository.STATUS_KILLED
            timedOut -> LogRepository.STATUS_TIMEOUT
            else -> LogRepository.STATUS_CANCELED
        }
}
