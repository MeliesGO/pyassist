package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 建议收件箱（A+B Phase 3）：每日反思 agent 经桥提交的结构化建议，采纳后 task 作为聊天指令执行。 */
@Entity(tableName = "proposals")
data class ProposalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 一句话标题（收件箱列表展示）。 */
    val title: String,
    /** 依据与建议动作说明。 */
    val detail: String = "",
    /** 采纳后交给 AI 执行的自然语言指令（聊天页 send，走既有确认体系）。 */
    val task: String,
    val createdAt: Long = 0,
    /** 0=待处理 1=已采纳 2=已忽略。 */
    val status: Int = 0
)
