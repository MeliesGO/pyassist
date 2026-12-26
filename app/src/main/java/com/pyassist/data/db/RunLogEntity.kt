package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 一次脚本运行的日志（output 为 stdout+stderr 合并，截断到 100KB）。 */
@Entity(tableName = "run_logs")
data class RunLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val scriptId: Long,
    val triggerType: String,
    val startedAt: Long,
    val finishedAt: Long = 0,
    val status: String,              // "RUNNING"|"SUCCESS"|"FAILED"|"KILLED"|"TIMEOUT"
    val output: String = "",
    /** 分类（LogTaxonomy：script/agent/system/external/webapp），v20 起写入时推导。 */
    val category: String = "script",
    /** 错误类型（syntax/network/llm/permission/timeout/killed/unknown），非失败终态为空串。 */
    val errorKind: String = "",
    /** 续跑链 id（长任务 checkpoint 续跑协议；空串=非续跑链，链上各段同值）。 */
    val chainId: String = "",
    /** 续跑段序号（0=首段/非续跑；>0 = 超时自动续跑的第 N 段，列表页据此打「续跑」标）。 */
    val resumeSeg: Int = 0
)
