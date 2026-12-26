package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** pip 包记录（source 区分构建期预装与运行时安装）。 */
@Entity(tableName = "packages")
data class PackageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val version: String = "",
    val source: String,              // "PRESET" | "RUNTIME"
    val installedAt: Long
)
