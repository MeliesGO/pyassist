package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 设备注册表：保存其他设备（备用手机/PC/CoreS3 等）的信息与联动方式，供 UI 管理和 pyext.remote 调用。 */
@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val channel: String,            // "HTTP" | "BLE"
    val address: String,            // HTTP 存 host[:port]（缺省端口 8765）；BLE 存 MAC
    val token: String = "",         // HTTP 鉴权 token，BLE 留空
    val configJson: String = "",    // 预留扩展（如 BLE 的 service/char UUID），空串=默认
    val note: String = "",          // 备注
    val createdAt: Long,
    val updatedAt: Long,
    val lastSeenAt: Long = 0        // 最近连通时间 epoch 毫秒，0=未测
)
