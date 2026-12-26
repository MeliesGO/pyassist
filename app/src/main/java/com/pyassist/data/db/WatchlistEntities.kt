package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 常驻问答关注项（关注列表/悬而未决的问题）：按 freqMinutes 周期由 WatchlistScheduler 无头 agent 巡查目标页面，命中走主动消息推送。 */
@Entity(tableName = "watchlist")
data class WatchlistEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val question: String,          // 用户的问题（如「这双鞋降到 500 以下了吗」）
    val url: String,               // 巡查目标页面
    val freqMinutes: Int = 60,     // 巡查频率
    val enabled: Boolean = true,
    val lastCheckAt: Long = 0,
    val status: String = "watching",   // watching | hit
    val evidence: String = "",     // 最近一次判定摘要（一句话现状或命中证据）
    val hitAt: Long = 0,
    val createdAt: Long = 0
)
