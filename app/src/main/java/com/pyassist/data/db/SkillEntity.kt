package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Skill（技能）实体：用户自定义的 agent 任务模板。
 *
 * 定位：可复用的「任务配方」——名称 + 描述 + 触发词 + 指令模板（{{参数}} 占位）+ 工具白名单。
 * 不是可执行代码（天然安全）：它只是一段结构化的 prompt 指导 + 工具权限约束，
 * 由 agent 在执行时注入 LLM 上下文并按 allowedTools 过滤可用工具。
 *
 * @property triggerPhrase 触发词（空=仅手动选用；非空时用户指令包含它即优先套用本 skill）
 * @property promptTemplate 指令模板，`{{参数名}}` 占位符由用户输入/LLM 提取填充
 * @property allowedToolsJson 工具白名单 JSON 数组（空串=不限制；非空时 agent 只允许用这些工具）
 * @property version 版本号（每次保存 +1，供版本追溯）
 */
@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String = "",
    val triggerPhrase: String = "",
    val promptTemplate: String = "",
    val allowedToolsJson: String = "",
    val enabled: Boolean = true,
    val version: Int = 1,
    /** 上一版完整快照 JSON（保存时自动备份；空=无历史，可回滚一步）。 */
    val backupJson: String = "",
    /** 定时触发的 cron 表达式（空=不挂触发；非空=到点自动跑 agent 任务）。 */
    val scheduleCron: String = "",
    /** 附带脚本集（C2 组合包）：JSON 数组 [{name,code,description}]，导入时自动建脚本。 */
    val bundledScriptsJson: String = "",
    /** 累计触发次数（S4b 自主账本：触发词命中/定时 fire/agent 语义命中三处埋点）。 */
    val useCount: Int = 0,
    /** 最近触发时间 epoch 毫秒（0=从未触发；账本页 90 天零触发标灰建议清理）。 */
    val lastUsedAt: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
