package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 工作流定义：图结构真相源 = `<ws>/workflows/<名称>.workflow.json` 文件（filePath 非空时）；
 *  graphJson 列为保存时镜像（文件失踪/旧行兜底），执行/编辑一律以文件为准（WorkflowRepository.readGraph）。 */
@Entity(tableName = "workflows")
data class WorkflowEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String = "",
    val graphJson: String,           // 图 JSON 镜像（文件化前的旧行=唯一来源；新行=保存时同步的副本）
    val enabled: Boolean = false,    // 是否启用（绑定触发器时为 true）
    val triggerJson: String = "",    // 触发器配置（空=手动触发）
    val filePath: String = "",       // 工作区正文文件绝对路径（空=旧行未迁入）
    val createdAt: Long,
    val updatedAt: Long
)
