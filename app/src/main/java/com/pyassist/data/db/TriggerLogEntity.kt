package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 触发器评估日志（D1 排障可见性）：自动触发链路每次评估一行——fire 成功记来源，未触发记原因。 */
@Entity(tableName = "trigger_logs", indices = [Index(value = ["triggerId"])])
data class TriggerLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 触发器行 id（triggers.id）；事件到达但无触发器匹配时不落行（无归属）。 */
    val triggerId: Long = 0,
    /** 评估时间 epoch 毫秒。 */
    val ts: Long = 0,
    /** true=已发起 fire（执行结果看 run_logs）；false=未触发，reason 说明原因。 */
    val fired: Boolean = false,
    /** 人类可读说明：触发来源事件 / 未满足的条件摘要 / 限频与防自触发跳过等。 */
    val reason: String = "",
    /** 判定链明细（分类日志 P2）：未满足条件的逐项评估 / 冷却剩余秒数 / 限频间隔等。 */
    val detail: String = ""
)
