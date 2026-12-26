package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 节点注册表：存储节点元数据（脚本正文存 `<ws>/nodes/<名称>.py`，旧行兼容 filesDir/nodes/{id}.py）。 */
@Entity(tableName = "nodes")
data class NodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,                // 显示名，如 "天气查询"
    val category: String,            // 分类，如 "网络"、"AI/视觉"、"系统"
    val description: String = "",
    val nodeType: String,            // "action" | "trigger" | "control" | "data" | "subflow"
    val scriptPath: String,          // 节点 Python 脚本绝对路径
    val manifestJson: String,        // 完整节点元数据 JSON（ports + config + metadata）
    val isBuiltIn: Boolean = false,  // 内置节点 vs 用户创建
    val uuid: String = "",           // 全局身份（与脚本同规则 `# @uuid` 身份行；空=旧行待迁入补写）
    val createdAt: Long,
    val updatedAt: Long
)
