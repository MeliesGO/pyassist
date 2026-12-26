package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** PyBus State 的持久化条目（仅 persist=True 的键落表；valueJson 为 JSON 字符串，expireAt 为 epoch 毫秒，0=不过期）。 */
@Entity(tableName = "pybus_state")
data class PyBusStateEntity(
    @PrimaryKey val key: String,
    val valueJson: String,
    val expireAt: Long = 0
)
