package com.shouqiwang.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 聊天消息实体。
 * 用于存储从状态栏通知监听中抓取的微信消息。
 */
@Entity(
    tableName = "messages",
    indices = [Index(value = ["content"], name = "idx_content")]
)
data class Message(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** 通知标题（通常是对方昵称/群名） */
    val title: String?,

    /** 消息正文 */
    val content: String,

    /** 通知文本全文（含标题，便于全文检索） */
    val fullText: String,

    /** 来源包名（com.tencent.mm） */
    val packageName: String,

    /** 收到时间戳（毫秒） */
    val timestamp: Long,

    /** 是否为红包相关消息 */
    val isRedPacket: Boolean = false
)
