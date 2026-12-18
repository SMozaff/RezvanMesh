package com.rezvani.mesh.data.repositories

import android.content.Context
import androidx.room.withTransaction
import com.rezvani.mesh.data.AppDatabase
import com.rezvani.mesh.data.dao.MessageDao
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.DirectReceiptEntity
import com.rezvani.mesh.data.entities.MessageStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Repository for persisted messages. Gate 1 keeps the local primary key and
 * the wire protocol ID separate: local IDs are UI/database implementation
 * details while protocol IDs are immutable, 16-byte end-to-end identities.
 */
class MessageRepository(context: Context, passphrase: ByteArray) {

    private val database = AppDatabase.getInstance(context, passphrase)
    private val messageDao: MessageDao = database.messageDao()

    companion object {
        const val MAX_DIRECT_TEXT_BYTES = 16 * 1024
        const val MAX_PENDING_DIRECT = 1024
        const val MAX_MEDIA_ROWS = 2048
        const val MAX_MEDIA_PER_PEER = 128
        const val MAX_RECEIPTS = 100_000
        const val MAX_RECEIPTS_PER_SENDER = 10_000
        fun isNodeId(value: String): Boolean = value.matches(Regex("^[0-9a-f]{16}$")) && value != "0000000000000000"
    }

    fun getConversationIds(): Flow<List<String>> = messageDao.getConversationIds()

    fun getMessages(conversationId: String): Flow<List<MessageEntity>> =
        messageDao.getMessagesForConversation(conversationId)

    fun getLastMessage(conversationId: String): Flow<MessageEntity?> =
        messageDao.getMessagesForConversation(conversationId).map { messages ->
            messages.maxByOrNull { it.timestamp }
        }

    fun getUnreadCount(conversationId: String): Flow<Int> =
        messageDao.getUnreadCountFlow(conversationId)

    /** Legacy/general text insert. Direct Gate 1 sends use [insertDirectTextMessage]. */
    suspend fun insertTextMessage(
        conversationId: String,
        text: String,
        isOutgoing: Boolean
    ): String {
        val messageId = UUID.randomUUID().toString()
        messageDao.insert(
            MessageEntity(
                id = messageId,
                conversationId = conversationId,
                senderId = "",
                timestamp = System.currentTimeMillis(),
                type = 0,
                content = text,
                isOutgoing = isOutgoing,
                status = if (isOutgoing) MessageStatus.QUEUED else MessageStatus.REMOTE_RECEIVED
            )
        )
        return messageId
    }

    /**
     * Creates and commits an outgoing Gate 1 direct message before native
     * submission. Retrying this row must reuse [MessageEntity.protocolMessageId].
     */
    suspend fun insertDirectTextMessage(
        conversationId: String,
        recipientNodeId: String,
        text: String,
        localNodeId: String
    ): MessageEntity = insertDirectMessage(conversationId, recipientNodeId, text, localNodeId, DirectMedia.TEXT)

    suspend fun insertDirectMediaMessage(
        recipientNodeId: String,
        localNodeId: String,
        kind: Int,
        bytes: ByteArray
    ): MessageEntity = insertDirectMessage(
        recipientNodeId, recipientNodeId, DirectMedia.encode(kind, bytes), localNodeId, kind
    )

    private suspend fun insertDirectMessage(
        conversationId: String,
        recipientNodeId: String,
        content: String,
        localNodeId: String,
        kind: Int
    ): MessageEntity = database.withTransaction {
        require(isNodeId(localNodeId) && isNodeId(recipientNodeId) && localNodeId != recipientNodeId) {
            "A valid local identity and remote contact are required"
        }
        require(DirectMedia.toWire(kind, content) != null && (kind != DirectMedia.TEXT || content.isNotBlank())) {
            "Invalid direct message payload"
        }
        if (DirectMedia.isMedia(kind)) {
            check(mediaCapacityAvailable(recipientNodeId)) { "Media storage capacity reached; delete old media first" }
        }
        check(messageDao.pendingCount(localNodeId) < MAX_PENDING_DIRECT) {
            "Outbound message queue is full"
        }
        val message = MessageEntity(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            senderId = localNodeId,
            timestamp = System.currentTimeMillis(),
            type = kind,
            content = content,
            isOutgoing = true,
            status = MessageStatus.QUEUED,
            protocolMessageId = ProtocolMessageId.generateHex(),
            recipientNodeId = recipientNodeId,
            deliveryManaged = true,
            retryStartedAtMs = System.currentTimeMillis()
        )
        messageDao.insert(message)
        message
    }

    private suspend fun mediaCapacityAvailable(peer: String): Boolean =
        messageDao.mediaCount() < MAX_MEDIA_ROWS && messageDao.mediaCountForPeer(peer) < MAX_MEDIA_PER_PEER

    /** Single service worker claims a bounded batch before making any native call. */
    suspend fun dueDirect(owner: String, now: Long, limit: Int): List<MessageEntity> =
        messageDao.dueDirect(owner, now, limit)

    suspend fun claimDirect(message: MessageEntity, owner: String, now: Long, dueAt: Long): Int? {
        val next = (message.deliveryAttempts + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return if (messageDao.claimDirect(message.id, owner, message.deliveryAttempts, next, now, dueAt) == 1) next else null
    }

    suspend fun finishDirectAttempt(id: String, owner: String, attempt: Int, status: Int) {
        messageDao.finishDirectAttempt(id, owner, attempt, status)
    }

    suspend fun clampDirectDue(owner: String, maximumDue: Long) =
        messageDao.clampDirectDue(owner, maximumDue)

    suspend fun retryDirect(id: String, owner: String): Boolean = database.withTransaction {
        if (!isNodeId(owner) || messageDao.pendingCount(owner) >= MAX_PENDING_DIRECT) return@withTransaction false
        val row = messageDao.findById(id) ?: return@withTransaction false
        if (!isNodeId(row.recipientNodeId.orEmpty()) || row.recipientNodeId == owner ||
            ProtocolMessageId.toBytes(row.protocolMessageId.orEmpty()) == null ||
            DirectMedia.toWire(row.type, row.content) == null || (row.type == DirectMedia.TEXT && row.content.isBlank())) {
            return@withTransaction false
        }
        messageDao.retryDirect(id, owner, System.currentTimeMillis()) == 1
    }

    suspend fun expireDirect(owner: String, now: Long) = database.withTransaction {
        messageDao.normalizeRetryStart(owner, now)
        messageDao.expireDirect(owner, now, now - DeliveryRetryPolicy.MAX_AGE_MS, DeliveryRetryPolicy.MAX_ATTEMPTS)
    }

    suspend fun isDirectClaimActive(id: String, owner: String, attempt: Int): Boolean =
        messageDao.isDirectClaimActive(id, owner, attempt)

    suspend fun cancelDirect(id: String, owner: String): Boolean =
        isNodeId(owner) && messageDao.cancelDirect(id, owner) == 1

    /** A receipt is committed in the same transaction as the first visible row.
     * Its encrypted tombstone survives chat/history deletion, preventing replay
     * from recreating a deleted message. A conflicting identity is never ACKed.
     */
    suspend fun storeReceivedDirectMessage(
        senderId: String,
        protocolMessageId: String,
        timestamp: Long,
        content: String,
        kind: Int = DirectMedia.TEXT
    ): InboundDirectMessageResult = database.withTransaction {
        require(isNodeId(senderId) && ProtocolMessageId.toBytes(protocolMessageId) != null && timestamp > 0)
        val wire = DirectMedia.toWire(kind, content)
            ?: return@withTransaction InboundDirectMessageResult(false, "", false)
        val digest = DirectMedia.receiptHash(kind, wire)
        val receipt = messageDao.findReceipt(senderId, protocolMessageId)
        if (receipt != null) {
            val existing = if (receipt.bodyHash == null) messageDao.findById(receipt.localMessageId) else null
            val matches = receipt.createdAtMs == timestamp &&
                (receipt.bodyHash == digest || (receipt.bodyHash == null && kind == DirectMedia.TEXT &&
                    existing?.type == kind && existing?.content == content))
            if (matches && receipt.bodyHash == null) messageDao.updateReceipt(receipt.copy(bodyHash = digest))
            return@withTransaction InboundDirectMessageResult(false, receipt.localMessageId, matches)
        }
        // Never evict replay tombstones to make room. Fail closed even
        // for legacy visible rows until a replay-safe receipt can be stored.
        if (messageDao.receiptCount() >= MAX_RECEIPTS ||
            messageDao.receiptCountForSender(senderId) >= MAX_RECEIPTS_PER_SENDER) {
            return@withTransaction InboundDirectMessageResult(false, "", false)
        }
        val existing = messageDao.findBySenderAndProtocolMessageId(senderId, protocolMessageId)
        if (existing != null) {
            val matches = !existing.isOutgoing && existing.timestamp == timestamp && existing.type == kind && existing.content == content
            if (matches) messageDao.insertReceipt(DirectReceiptEntity(senderId, protocolMessageId, existing.id, timestamp, digest))
            return@withTransaction InboundDirectMessageResult(false, existing.id, matches)
        }
        if (DirectMedia.isMedia(kind) && !mediaCapacityAvailable(senderId)) {
            return@withTransaction InboundDirectMessageResult(false, "", false)
        }
        val message = MessageEntity(
            id = UUID.randomUUID().toString(),
            conversationId = senderId,
            senderId = senderId,
            timestamp = timestamp,
            type = kind,
            content = content,
            isOutgoing = false,
            status = MessageStatus.REMOTE_RECEIVED,
            protocolMessageId = protocolMessageId
        )
        messageDao.insert(message)
        messageDao.insertReceipt(DirectReceiptEntity(senderId, protocolMessageId, message.id, timestamp, digest))
        InboundDirectMessageResult(true, message.id, true)
    }

    suspend fun hasReliableHistory(): Boolean = messageDao.hasReliableHistory()

    suspend fun receiptLedgerUsage(): Int = messageDao.receiptCount()

    internal suspend fun snapshotHistory(owner: String): HistorySnapshot = database.withTransaction {
        require(isNodeId(owner))
        val receipts = messageDao.backupReceipts(MAX_RECEIPTS + 1)
        val messages = messageDao.backupDirectHistory(owner, HistoryArchive.MAX_MESSAGES + 1)
        check(receipts.size <= MAX_RECEIPTS && messages.size <= HistoryArchive.MAX_MESSAGES) {
            "History exceeds the supported archive capacity"
        }
        HistorySnapshot(owner, receipts, messages)
    }

    /** Additive restore only. Existing rows/tombstones always win; no restored
     * outgoing history can trigger a new send or assert remote receipt. */
    internal suspend fun restoreHistory(snapshot: HistorySnapshot, owner: String): Int = database.withTransaction {
        require(snapshot.owner == owner && isNodeId(owner)) { "Restore requires the original mesh identity" }
        HistoryArchive.validate(snapshot)
        val local = messageDao.backupReceipts(MAX_RECEIPTS + 1)
        check(local.size <= MAX_RECEIPTS) { "Local receipt ledger exceeds capacity" }
        val byKey = local.associateBy { it.senderId to it.protocolMessageId }
        val added = snapshot.receipts.filter { (it.senderId to it.protocolMessageId) !in byKey }
        check(local.size + added.size <= MAX_RECEIPTS) { "Receipt ledger capacity exceeded" }
        val senderCounts = local.groupingBy { it.senderId }.eachCount()
        added.groupingBy { it.senderId }.eachCount().forEach { (sender, count) ->
            check((senderCounts[sender] ?: 0) + count <= MAX_RECEIPTS_PER_SENDER) {
                "Sender receipt capacity exceeded"
            }
        }
        val archivedMessages = snapshot.messages.filterNot { it.isOutgoing }
            .associateBy { it.senderId to it.protocolMessageId }
        var inserted = 0
        for (receipt in snapshot.receipts) {
            val key = receipt.senderId to receipt.protocolMessageId
            val existingReceipt = byKey[key]
            if (existingReceipt != null) {
                check(existingReceipt.createdAtMs == receipt.createdAtMs &&
                    (existingReceipt.bodyHash == receipt.bodyHash || receipt.bodyHash == null)) {
                    "Conflicting receipt history"
                }
                // Respect local deletion: do not recreate a row for an existing tombstone.
                continue
            }
            val archived = archivedMessages[key]
            val visible = messageDao.findBySenderAndProtocolMessageId(receipt.senderId, receipt.protocolMessageId)
            val rowId = if (visible != null) {
                check(!visible.isOutgoing && visible.timestamp == receipt.createdAtMs &&
                    ((receipt.bodyHash != null && receipt.bodyHash == DirectMedia.toWire(visible.type, visible.content)?.let { DirectMedia.receiptHash(visible.type, it) }) ||
                        (receipt.bodyHash == null && visible.type == DirectMedia.TEXT && archived?.content == visible.content))) {
                    "Conflicting visible message"
                }
                visible.id
            } else {
                val id = UUID.randomUUID().toString()
                if (archived != null) {
                    messageDao.insert(archived.copy(id = id, status = MessageStatus.REMOTE_RECEIVED))
                    inserted++
                }
                id
            }
            messageDao.insertReceipt(receipt.copy(localMessageId = rowId))
        }
        for (message in snapshot.messages.filter { it.isOutgoing }) {
            val existing = messageDao.findBySenderAndProtocolMessageId(owner, message.protocolMessageId!!)
            if (existing != null) {
                check(existing.isOutgoing && existing.type == DirectMedia.TEXT && existing.content == message.content &&
                    existing.timestamp == message.timestamp && existing.recipientNodeId == message.recipientNodeId) {
                    "Conflicting outgoing history"
                }
                continue
            }
            messageDao.insert(message.copy(id = UUID.randomUUID().toString(),
                status = MessageStatus.CANCELLED, deliveryManaged = false,
                remoteReceivedAtMs = null, remoteAckSenderId = null, deliveryAttempts = 0,
                nextAttemptAtMs = 0, retryStartedAtMs = 0))
            inserted++
        }
        inserted
    }

    suspend fun insertVoiceMessage(
        conversationId: String,
        filePath: String,
        durationSeconds: Int,
        isOutgoing: Boolean
    ): String {
        val messageId = UUID.randomUUID().toString()
        val content = "$filePath|$durationSeconds"
        messageDao.insert(
            MessageEntity(
                id = messageId,
                conversationId = conversationId,
                senderId = "",
                timestamp = System.currentTimeMillis(),
                type = 1,
                content = content,
                isOutgoing = isOutgoing,
                status = if (isOutgoing) MessageStatus.QUEUED else MessageStatus.REMOTE_RECEIVED
            )
        )
        return messageId
    }

    suspend fun insertFileMessage(
        conversationId: String,
        fileName: String,
        fileSize: Long,
        mimeType: String,
        filePath: String,
        isOutgoing: Boolean
    ): String {
        val messageId = UUID.randomUUID().toString()
        val content = "$fileName|$fileSize|$mimeType|$filePath"
        messageDao.insert(
            MessageEntity(
                id = messageId,
                conversationId = conversationId,
                senderId = "",
                timestamp = System.currentTimeMillis(),
                type = 2,
                content = content,
                isOutgoing = isOutgoing,
                status = if (isOutgoing) MessageStatus.QUEUED else MessageStatus.REMOTE_RECEIVED
            )
        )
        return messageId
    }

    /** Inserts a non-Gate-1 received channel, emergency, or legacy message. */
    suspend fun insertReceivedMessage(
        messageId: String,
        conversationId: String,
        senderId: String,
        timestamp: Long,
        type: Int,
        content: String
    ) {
        messageDao.insert(
            MessageEntity(
                id = messageId,
                conversationId = conversationId,
                senderId = senderId,
                timestamp = timestamp,
                type = type,
                content = content,
                isOutgoing = false,
                status = MessageStatus.REMOTE_RECEIVED
            )
        )
    }

    /** Returns true only when an authenticated ACK matches an outgoing message and peer. */
    suspend fun markRemoteReceived(
        protocolMessageId: String,
        ackSenderId: String,
        localNodeId: String,
        receivedAtMs: Long = System.currentTimeMillis()
    ): Boolean = database.withTransaction {
        messageDao.markRemoteReceived(
            protocolMessageId = protocolMessageId,
            ackSenderId = ackSenderId,
            localNodeId = localNodeId,
            receivedAtMs = receivedAtMs,
            remoteReceivedStatus = MessageStatus.REMOTE_RECEIVED
        ) > 0 || messageDao.hasRemoteReceipt(protocolMessageId, ackSenderId, localNodeId)
    }

    suspend fun updateStatus(messageId: String, status: Int) {
        messageDao.updateStatus(messageId, status)
    }

    suspend fun markConversationAsRead(conversationId: String) {
        messageDao.markAllAsRead(conversationId)
    }

    suspend fun deleteMessage(messageId: String) {
        messageDao.deleteById(messageId)
    }

    suspend fun deleteConversation(conversationId: String) {
        messageDao.deleteConversation(conversationId)
    }

    suspend fun cleanupOldMessages(olderThan: Long): Int =
        messageDao.deleteMessagesOlderThan(olderThan)

    suspend fun getMessagesPaginated(
        conversationId: String,
        limit: Int = 50,
        offset: Int = 0
    ): List<MessageEntity> = messageDao.getMessagesPaginated(conversationId, limit, offset)
}

data class InboundDirectMessageResult(
    val inserted: Boolean,
    val localMessageId: String,
    val acknowledge: Boolean
)

object ProtocolMessageId {
    private val hexPattern = Regex("^[0-9a-f]{32}$")

    fun generateHex(): String = UUID.randomUUID().toString().replace("-", "")

    fun toBytes(hex: String): ByteArray? {
        if (!hexPattern.matches(hex)) return null
        return ByteArray(16) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    fun fromBytes(bytes: ByteArray): String? {
        if (bytes.size != 16) return null
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
