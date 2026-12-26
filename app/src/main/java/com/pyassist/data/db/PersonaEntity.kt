package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 人格卡（Character AI 式）：id 1-3 为内置预置卡（builtin=true，可改不可删），其余为用户自建卡。
 * avatar 为单个 emoji/glyph 字符；personality 注入 agent system prompt；greeting 作新会话首条
 * assistant 消息；ttsVoice 为 TTS 音色描述（voicedesign prompt，空串=跟随 TTS 默认音色）。
 */
@Entity(tableName = "personas")
data class PersonaEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val avatar: String = "",
    val tagline: String = "",
    val personality: String = "",
    val greeting: String = "",
    val ttsVoice: String = "",
    val builtin: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
