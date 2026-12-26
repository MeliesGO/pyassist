package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 触发器配置（configJson 为 JSON 字符串，schema 见施工文档 Part 1.6；conditionsJson 为多条件 JSON 数组，空串=无条件）。 */
@Entity(tableName = "triggers")
data class TriggerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val scriptId: Long,              // 当 targetType="SCRIPT" 时为脚本 ID，targetType="WORKFLOW" 时为工作流 ID
    val type: String,                // "MANUAL_SHORTCUT"|"MANUAL_WIDGET"|"MANUAL_TILE"|"MANUAL_SHARE"|"SCHEDULE"|"EVENT"|"NOTIFICATION"
    val configJson: String,
    val enabled: Boolean = true,
    val conditionsJson: String = "", // 多条件（AND 语义），schema 见 trigger/condition/TriggerCondition.kt
    val lastFiredAt: Long = 0,       // 上次触发 epoch 毫秒，0=从未触发
    val createdAt: Long = 0,         // 创建时间 epoch 毫秒，0=未知（管家巡检 never_fired 判定依赖）
    val nextRunAt: Long = 0,         // 下次触发 epoch 毫秒（仅 SCHEDULE 有意义），0=未排程/已关闭
    val targetType: String = "SCRIPT", // "SCRIPT" | "WORKFLOW" | "WEBAPP"，默认 SCRIPT 保持向后兼容
    val targetPath: String = ""      // targetType="WEBAPP" 时为容器脚本相对路径（webapps/<appId>/<relPath>，v17 起）
)
