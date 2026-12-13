package com.shouqiwang.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Insert
    suspend fun insert(message: Message): Long

    @Insert
    suspend fun insertAll(messages: List<Message>)

    /** 模糊搜索正文（LIKE） */
    @Query("SELECT * FROM messages WHERE fullText LIKE '%' || :keyword || '%' ORDER BY timestamp DESC")
    fun search(keyword: String): Flow<List<Message>>

    /** 最近消息 */
    @Query("SELECT * FROM messages ORDER BY timestamp DESC LIMIT :limit")
    fun recent(limit: Int = 100): Flow<List<Message>>

    /** 按关键字统计 */
    @Query("SELECT COUNT(*) FROM messages WHERE fullText LIKE '%' || :keyword || '%'")
    suspend fun countByKeyword(keyword: String): Int

    /** 清空历史 */
    @Query("DELETE FROM messages")
    suspend fun clearAll()
}
