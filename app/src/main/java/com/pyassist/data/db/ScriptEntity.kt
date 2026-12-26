package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 脚本元数据（正文真相源=工作区文件 customPath，本表只存索引；旧格式行 customPath 空时读 filesDir/scripts/{id}.py|js）。契约见施工文档 Part 1.6。 */
@Entity(tableName = "scripts")
data class ScriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,                // 显示名，允许重名
    val description: String = "",
    val createdAt: Long,
    val updatedAt: Long,
    val runCount: Int = 0,
    val folder: String = "",         // 文件夹分组名，空串=未分类
    val uuid: String = "",           // 全局身份：创建时生成，永不复用/不变；跨设备寻址与备份还原的稳定锚点
    val exposeName: String = "",     // 对外暴露别名（空串=不暴露）；非空即可被 /call/<exposeName> 调用，全库唯一
    val starred: Boolean = false,    // 收藏标记（Step 46）：收藏夹列表小组件的数据源
    val language: String = "python", // 脚本语言：python | javascript（文件扩展名 py/js 与之对应，v16 起）
    val webappId: String = "",       // 归属 WebApp 容器 appId（v21 起，空=普通脚本）：登记行的正文留在容器内
    val customPath: String = ""      // 正文绝对路径（v21 起，空=旧格式 scripts/{id}.py|js）：工作区脚本指向 <ws>/scripts/<名称>.py|js，webapp 登记行指向容器文件
)
