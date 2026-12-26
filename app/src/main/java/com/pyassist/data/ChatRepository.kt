package com.pyassist.data

import com.pyassist.data.db.ChatMessageEntity
import com.pyassist.data.db.ChatMessageDao
import com.pyassist.data.db.ChatSessionDao
import com.pyassist.data.db.ChatSessionEntity
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/** 聊天会话仓库（AI 页多会话）：会话 CRUD + 消息按会话隔离存储。 */
@Singleton
class ChatRepository @Inject constructor(
    private val sessionDao: ChatSessionDao,
    private val messageDao: ChatMessageDao
) {
    fun observeSessions(): Flow<List<ChatSessionEntity>> = sessionDao.observeAll()

    fun observeMessages(sessionId: Long): Flow<List<ChatMessageEntity>> =
        messageDao.observeForSession(sessionId)

    suspend fun latestSession(): ChatSessionEntity? = sessionDao.getLatest()

    suspend fun createSession(title: String): Long {
        val now = System.currentTimeMillis()
        return sessionDao.insert(ChatSessionEntity(title = title, createdAt = now, updatedAt = now))
    }

    suspend fun renameSession(id: Long, title: String) {
        sessionDao.getById(id)?.let {
            sessionDao.update(it.copy(title = title.trim(), updatedAt = System.currentTimeMillis()))
        }
    }

    /** 会话有新消息时刷新 updatedAt（列表排序用）。 */
    suspend fun touchSession(id: Long) {
        sessionDao.getById(id)?.let {
            sessionDao.update(it.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun deleteSession(id: Long) {
        messageDao.deleteForSession(id)
        sessionDao.deleteById(id)
    }

    suspend fun insertMessage(entity: ChatMessageEntity): Long {
        val id = messageDao.insert(entity)
        // 冗余维护会话预览列（列表副标题）：仅文本类消息刷新，排序仍归 touchSession 单点管
        val preview = entity.text.trim().replace(Regex("\\s+"), " ")
        if (entity.sessionId > 0 && preview.isNotEmpty()) {
            sessionDao.getById(entity.sessionId)?.let { s ->
                sessionDao.update(s.copy(lastPreview = preview.take(30)))
            }
        }
        return id
    }

    suspend fun updateMessage(entity: ChatMessageEntity) = messageDao.update(entity)

    suspend fun deleteMessage(id: Long) = messageDao.deleteById(id)

    /** 会话首条用户消息生成标题（前 20 字，省略号收尾）。 */
    fun titleFromFirstMessage(text: String): String {
        val t = text.trim()
        return if (t.length <= 20) t else t.take(20) + "…"
    }
}
