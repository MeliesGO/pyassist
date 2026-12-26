package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Watch 观察项（运行时原语，docs/Watch运行时原语方案.md）：持续观察 resource URI 指向的世界状态，
 * 条件满足时按语义（becomes/remains/changes）触发动作。与 triggers 表互斥并存——Watch 是一等对象，
 * 动作执行复用 TriggerManager 铁轨（run_logs.triggerType=WATCH）。
 * 边沿/成立起点/当日配额等运行态列持久化在行上（重启不丢，参照电量跨越沿 prefs 先例）。
 */
@Entity(tableName = "watches")
data class WatchEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val resource: String,              // 观察目标 URI：device://battery | dspace://<space>（v1）
    val pollMinutes: Int = 15,         // 轮询周期（下限 15 = WorkManager 粒度）
    val configJson: String,            // WatchConfig（语义/条件/动作/策略，契约见方案文档 §3.2）
    val enabled: Boolean = true,
    val lastCheckAt: Long = 0,
    val lastSnapshotJson: String = "", // 上次观察快照（changes 语义对比 + 详情展示）
    val edgeState: Boolean = false,    // 上次谓词结果（becomes 边沿记忆）
    val firstTrueAt: Long = 0,         // 本次连续成立起点（remains 用，0=未成立）
    val firedEpisode: Boolean = false, // 本成立周期是否已触发过（remains 用）
    val lastFiredAt: Long = 0,
    val fireCountDate: String = "",    // 当日配额记账（本地日期 yyyy-MM-dd）
    val fireCount: Int = 0,
    val evidence: String = "",         // 最近一次判定/动作结果（人类可读）
    val createdAt: Long = 0
)
