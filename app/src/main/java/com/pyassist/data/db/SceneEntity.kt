package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 场景（命名动作组合）：顺序执行、单动作失败不中断。
 * actionsJson 元素契约（解析模型见 scene/SceneModels.kt 的 SceneAction）：
 * script={type,scriptId,params?} / panel_card={type,panel,card} / notify={type,title,text} / event={type,topic,data?}。
 */
@Entity(tableName = "scenes")
data class SceneEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val icon: String = "",           // emoji 图标，空串=无
    val actionsJson: String = "[]",  // 动作数组 JSON 字符串
    val createdAt: Long,
    val updatedAt: Long
)
