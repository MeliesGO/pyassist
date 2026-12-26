package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 工作流运行日志：记录每次执行的状态和各节点输出。 */
@Entity(tableName = "workflow_runs")
data class WorkflowRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val workflowId: Long,
    val triggerType: String,
    val startedAt: Long,
    val finishedAt: Long = 0,
    val status: String,              // "RUNNING" | "SUCCESS" | "FAILED" | "KILLED"
    val nodeOutputs: String = "",    // 各节点输出 JSON {"n1": {...}, "n2": {...}}
    val error: String = ""           // 失败时的错误信息
)
