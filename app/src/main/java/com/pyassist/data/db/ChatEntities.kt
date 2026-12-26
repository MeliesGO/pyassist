package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 聊天会话（AI 页多会话）：title 由首条用户消息自动生成（前 20 字）。
 *  personaId>0 = 本会话锁定该人格卡；0 = 跟随全局当前人格（PersonaStore.current）。
 *  unread = 未读主动消息数（ChatApi.post 到达 +1，用户打开/在读该会话即清零——AI 中枢列表角标）。 */
@Entity(tableName = "chat_sessions")
data class ChatSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val personaId: Long = 0,
    /** 会话最后一条消息预览（前 30 字；insertMessage 时冗余维护，列表副标题用）。 */
    val lastPreview: String = "",
    val unread: Int = 0
)

/** 聊天消息（按 sessionId 隔离；字段与 AiChatViewModel 的 ChatMessage 对齐）。 */
@Entity(tableName = "chat_messages", indices = [Index("sessionId", "ts")])
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val role: String,           // "user" | "assistant"
    val text: String = "",
    val stepsJson: String = "", // ChatStep 列表 JSON
    val result: String? = null,
    val error: Boolean = false,
    val scriptId: Long = 0,
    val feedback: Int = 0,
    val kind: String = "normal", // "normal" | "try_run"
    val ts: Long = 0,
    // 多模态输入（2026-10-04）：用户消息附件 [{path,isImage,name}] JSON 数组（图片=工作区 shared/inbox 落盘路径）
    val attachmentsJson: String = ""
)
