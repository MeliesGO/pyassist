package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 任务队列行（B3 可靠执行 substrate）：延迟执行/失败退避重试/运行窗口/幂等键/任务链。
 * status：PENDING/RUNNING/DONE/FAILED/CANCELLED（终态语义判定走 engine/JobPolicy，引擎只做 IO）。
 * runAt 为首次可执行时间（epoch ms）；windowStartMin/windowEndMin 为当天分钟数（-1=不限，
 * 支持跨夜窗口如 1320-420）；chainJson 为成功后自动入队的下一棒
 * {"kind","targetKey","displayName","extrasJson","delaySec"}。
 */
@Entity(tableName = "jobs", indices = [Index(value = ["idempotencyKey"], unique = true)])
data class JobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,                    // "script" | "task"
    val targetKey: String = "",          // script: scriptId.toString()；task: 自定义路径(如 internal:xxx)
    val displayName: String = "",
    val extrasJson: String = "",
    val status: String = "PENDING",      // PENDING/RUNNING/DONE/FAILED/CANCELLED
    val runAt: Long,                     // 首次可执行时间（epoch ms，延迟执行）
    val windowStartMin: Int = -1,        // 运行窗口（当天分钟数，-1=不限；支持跨夜如 1320-420）
    val windowEndMin: Int = -1,
    val retryMax: Int = 0,
    val retryCount: Int = 0,
    val backoffSec: Long = 60,           // 退避基数：实际等待 = min(backoffSec * 2^retryCount, 1800)
    val idempotencyKey: String? = null,  // 幂等键：同键且存活(PENDING/RUNNING)的任务不重复入队
    val chainJson: String = "",          // 成功后自动入队的下一棒
    val runLogId: Long = 0,              // 本次执行的 run_logs 行
    val lastError: String = "",
    val createdAt: Long,
    val updatedAt: Long
)
