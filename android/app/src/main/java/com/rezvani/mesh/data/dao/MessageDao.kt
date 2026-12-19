package com.rezvani.mesh.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.DirectReceiptEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Insert
    suspend fun insert(message: MessageEntity)

    @Insert
    suspend fun insertAll(messages: List<MessageEntity>)

    @Update
    suspend fun update(message: MessageEntity)

    @Query("UPDATE messages SET status = :status WHERE id = :messageId AND (isOutgoing = 0 OR (remoteReceivedAtMs IS NULL AND status NOT IN (2, 3, 5, 6)))")
    suspend fun updateStatus(messageId: String, status: Int)

    @Query("SELECT * FROM messages WHERE senderId = :senderId AND protocolMessageId = :protocolMessageId LIMIT 1")
    suspend fun findBySenderAndProtocolMessageId(senderId: String, protocolMessageId: String): MessageEntity?

    @Query("""
        UPDATE messages
        SET status = :remoteReceivedStatus,
            remoteReceivedAtMs = :receivedAtMs,
            remoteAckSenderId = :ackSenderId
        WHERE isOutgoing = 1
          AND protocolMessageId = :protocolMessageId
          AND recipientNodeId = :ackSenderId
          AND senderId = :localNodeId
          AND deliveryManaged = 1
          AND remoteReceivedAtMs IS NULL AND status NOT IN (2, 3)
    """)
    suspend fun markRemoteReceived(
        protocolMessageId: String,
        ackSenderId: String,
        localNodeId: String,
        receivedAtMs: Long,
        remoteReceivedStatus: Int
    ): Int

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): MessageEntity?

    @Query("SELECT * FROM direct_receipts WHERE senderId = :senderId AND protocolMessageId = :protocolId LIMIT 1")
    suspend fun findReceipt(senderId: String, protocolId: String): DirectReceiptEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE protocolMessageId IS NOT NULL) OR EXISTS(SELECT 1 FROM direct_receipts)")
    suspend fun hasReliableHistory(): Boolean

    @Query("SELECT * FROM direct_receipts ORDER BY senderId, protocolMessageId LIMIT :limit")
    suspend fun backupReceipts(limit: Int): List<DirectReceiptEntity>

    @Query("SELECT * FROM messages WHERE type IN (0, 8, 9, 10, 11) AND protocolMessageId IS NOT NULL AND (isOutgoing = 0 OR senderId = :owner) ORDER BY timestamp, id LIMIT :limit")
    suspend fun backupDirectHistory(owner: String, limit: Int): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM direct_receipts")
    suspend fun receiptCount(): Int

    @Query("SELECT COUNT(*) FROM direct_receipts WHERE senderId = :senderId")
    suspend fun receiptCountForSender(senderId: String): Int

    @Query("""
        SELECT EXISTS(SELECT 1 FROM messages WHERE isOutgoing = 1 AND deliveryManaged = 1
        AND senderId = :localNodeId AND recipientNodeId = :ackSenderId
        AND protocolMessageId = :protocolMessageId AND remoteReceivedAtMs IS NOT NULL
        AND remoteAckSenderId = :ackSenderId)
    """)
    suspend fun hasRemoteReceipt(protocolMessageId: String, ackSenderId: String, localNodeId: String): Boolean

    @Insert
    suspend fun insertReceipt(receipt: DirectReceiptEntity)

    @Update
    suspend fun updateReceipt(receipt: DirectReceiptEntity)

    @Query("""
        SELECT COUNT(*) FROM messages WHERE deliveryManaged = 1 AND isOutgoing = 1
        AND senderId = :owner AND status IN (0, 1)
    """)
    suspend fun pendingCount(owner: String): Int

    @Query("""
        SELECT * FROM messages WHERE deliveryManaged = 1 AND isOutgoing = 1
        AND senderId = :owner AND type IN (0, 8, 9, 10, 11) AND status IN (0, 1)
        AND remoteReceivedAtMs IS NULL AND nextAttemptAtMs <= :now
        AND (type != 11 OR EXISTS(
            SELECT 1 FROM messages AS manifest WHERE manifest.type = 10
            AND manifest.senderId = messages.senderId
            AND manifest.recipientNodeId = messages.recipientNodeId
            AND manifest.protocolMessageId = substr(messages.content, 1, 32)
            AND manifest.remoteReceivedAtMs IS NOT NULL
        ))
        ORDER BY nextAttemptAtMs ASC, timestamp ASC, id ASC LIMIT :limit
    """)
    suspend fun dueDirect(owner: String, now: Long, limit: Int): List<MessageEntity>

    @Query("""
        UPDATE messages SET deliveryAttempts = :nextAttempt, nextAttemptAtMs = :nextDue
        WHERE id = :id AND senderId = :owner AND deliveryManaged = 1 AND isOutgoing = 1
        AND status IN (0, 1) AND remoteReceivedAtMs IS NULL
        AND deliveryAttempts = :previousAttempt AND nextAttemptAtMs <= :now
    """)
    suspend fun claimDirect(id: String, owner: String, previousAttempt: Int, nextAttempt: Int, now: Long, nextDue: Long): Int

    @Query("""
        UPDATE messages SET nextAttemptAtMs = :nextDue
        WHERE id = :id AND senderId = :owner AND deliveryManaged = 1 AND isOutgoing = 1
        AND status IN (0, 1) AND remoteReceivedAtMs IS NULL
        AND deliveryAttempts = :previousAttempt AND nextAttemptAtMs <= :now
    """)
    suspend fun deferDirect(id: String, owner: String, previousAttempt: Int, now: Long, nextDue: Long): Int

    @Query("""
        UPDATE messages SET status = :status WHERE id = :id AND senderId = :owner
        AND deliveryManaged = 1 AND isOutgoing = 1 AND status IN (0, 1)
        AND deliveryAttempts = :attempt AND remoteReceivedAtMs IS NULL
    """)
    suspend fun finishDirectAttempt(id: String, owner: String, attempt: Int, status: Int): Int

    @Query("""
        UPDATE messages SET senderId = :owner, deliveryManaged = 1, deliveryAttempts = 0,
        nextAttemptAtMs = 0, retryStartedAtMs = :now, status = 0 WHERE id = :id AND isOutgoing = 1 AND type IN (0, 8, 9, 10, 11)
        AND status IN (4, 6) AND remoteReceivedAtMs IS NULL AND protocolMessageId IS NOT NULL
        AND recipientNodeId IS NOT NULL AND (senderId = :owner OR senderId = '')
    """)
    suspend fun retryDirect(id: String, owner: String, now: Long): Int

    @Query("""
        UPDATE messages SET nextAttemptAtMs = :maximumDue
        WHERE deliveryManaged = 1 AND senderId = :owner AND isOutgoing = 1
        AND status IN (0, 1) AND nextAttemptAtMs > :maximumDue
    """)
    suspend fun clampDirectDue(owner: String, maximumDue: Long)

    @Query("""
        UPDATE messages SET status = 6
        WHERE deliveryManaged = 1 AND isOutgoing = 1 AND senderId = :owner
        AND status IN (0, 1) AND remoteReceivedAtMs IS NULL
        AND ((nextAttemptAtMs <= :now AND deliveryAttempts >= :maxAttempts) OR retryStartedAtMs <= :cutoff)
    """)
    suspend fun expireDirect(owner: String, now: Long, cutoff: Long, maxAttempts: Int): Int

    @Query("""
        UPDATE messages SET retryStartedAtMs = :now
        WHERE deliveryManaged = 1 AND isOutgoing = 1 AND senderId = :owner
        AND status IN (0, 1) AND (retryStartedAtMs <= 0 OR retryStartedAtMs > :now)
    """)
    suspend fun normalizeRetryStart(owner: String, now: Long)

    @Query("""
        UPDATE messages SET status = 5 WHERE id = :id AND senderId = :owner
        AND deliveryManaged = 1 AND isOutgoing = 1 AND status IN (0, 1)
        AND remoteReceivedAtMs IS NULL
    """)
    suspend fun cancelDirect(id: String, owner: String): Int

    @Query("""
        SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id AND senderId = :owner
        AND deliveryManaged = 1 AND isOutgoing = 1 AND status IN (0, 1)
        AND deliveryAttempts = :attempt AND remoteReceivedAtMs IS NULL)
    """)
    suspend fun isDirectClaimActive(id: String, owner: String, attempt: Int): Boolean

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp DESC")
    fun getMessagesForConversation(conversationId: String): Flow<List<MessageEntity>>

    @Query("""
        SELECT * FROM messages 
        WHERE conversationId = :conversationId AND type != 11 
        ORDER BY timestamp DESC 
        LIMIT :limit OFFSET :offset
    """)
    suspend fun getMessagesPaginated(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageEntity>

    @Query("""
        SELECT DISTINCT conversationId FROM messages 
        ORDER BY (
            SELECT MAX(timestamp) FROM messages AS m2 
            WHERE m2.conversationId = messages.conversationId
        ) DESC
    """)
    fun getConversationIds(): Flow<List<String>>

    @Query("""
        SELECT * FROM messages 
        WHERE conversationId = :conversationId 
        AND timestamp = (
            SELECT MAX(timestamp) FROM messages 
            WHERE conversationId = :conversationId
        )
    """)
    suspend fun getLastMessageForConversation(conversationId: String): MessageEntity?

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId AND isOutgoing = 0 AND type != 11 AND status != 3")
    suspend fun getUnreadCount(conversationId: String): Int

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId AND isOutgoing = 0 AND type != 11 AND status != 3")
    fun getUnreadCountFlow(conversationId: String): Flow<Int>

    @Query("UPDATE messages SET status = 3 WHERE conversationId = :conversationId AND isOutgoing = 0 AND type != 11")
    suspend fun markAllAsRead(conversationId: String)

    @Query("DELETE FROM messages WHERE id = :messageId")
    suspend fun deleteById(messageId: String)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteConversation(conversationId: String)

    @Query("DELETE FROM messages WHERE timestamp < :olderThan AND type NOT IN (10, 11) AND NOT (deliveryManaged = 1 AND isOutgoing = 1 AND status IN (0, 1))")
    suspend fun deleteMessagesOlderThan(olderThan: Long): Int

    @Query("SELECT * FROM messages WHERE type = 10 AND timestamp < :cutoff")
    suspend fun oldTransferRoots(cutoff: Long): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE senderId = :sender AND type = 11 AND substr(content, 1, 32) = :transferId")
    suspend fun transferChunks(sender: String, transferId: String): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE type = 11 AND isOutgoing = 0 AND substr(content, 34) = 'pending'")
    suspend fun reservedReceipts(): Int

    @Query("SELECT COUNT(*) FROM messages WHERE senderId = :sender AND type = 11 AND isOutgoing = 0 AND substr(content, 34) = 'pending'")
    suspend fun reservedReceiptsForSender(sender: String): Int

    @Query("SELECT COUNT(*) FROM messages WHERE type IN (8, 9, 10, 11)")
    suspend fun mediaCount(): Int

    @Query("SELECT COUNT(*) FROM messages WHERE type IN (8, 9, 10, 11) AND conversationId = :peer")
    suspend fun mediaCountForPeer(peer: String): Int

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun getTotalMessageCount(): Int

    @Query("""
        SELECT SUM(LENGTH(content)) FROM messages 
        WHERE type IN (0, 1, 8, 9, 10, 11)
    """)
    suspend fun getTotalTextStorageUsed(): Long
}
