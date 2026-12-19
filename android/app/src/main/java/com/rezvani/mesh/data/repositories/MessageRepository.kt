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
            messages.filter { it.type != MultipartTransfer.CHUNK }.maxByOrNull { it.timestamp }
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
    ): MessageEntity {
        require(kind == DirectMedia.VOICE || kind == DirectMedia.ATTACHMENT)
        return insertDirectMessage(recipientNodeId, recipientNodeId, DirectMedia.encode(kind, bytes), localNodeId, kind)
    }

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

    private suspend fun mediaCapacityAvailable(peer: String, additional: Int = 1): Boolean =
        messageDao.mediaCount() + additional <= MAX_MEDIA_ROWS &&
            messageDao.mediaCountForPeer(peer) + additional <= MAX_MEDIA_PER_PEER

    /** All outgoing rows commit together before the service can see any part. */
    suspend fun insertMultipart(recipient: String, owner: String, mediaKind: Int, bytes: ByteArray): MessageEntity =
        database.withTransaction {
            require(isNodeId(owner) && isNodeId(recipient) && owner != recipient)
            val transferId = ProtocolMessageId.generateHex()
            val manifestPayload = MultipartTransfer.manifest(transferId, mediaKind, bytes)
            val manifest = MultipartTransfer.parseManifest(manifestPayload)!!
            val slots = manifest.count + 1
            check(mediaCapacityAvailable(recipient, slots)) { "Media storage capacity reached; delete old media first" }
            check(messageDao.pendingCount(owner) + slots <= MAX_PENDING_DIRECT) { "Outbound queue is full" }
            val now = System.currentTimeMillis()
            fun row(kind: Int, id: String, payload: ByteArray) = MessageEntity(
                id = UUID.randomUUID().toString(), conversationId = recipient, senderId = owner,
                timestamp = now, type = kind, content = DirectMedia.encode(kind, payload),
                isOutgoing = true, status = MessageStatus.QUEUED, protocolMessageId = id,
                recipientNodeId = recipient, deliveryManaged = true, retryStartedAtMs = now
            )
            val root = row(MultipartTransfer.MANIFEST, transferId, manifestPayload)
            val rows = (0 until manifest.count).map { index ->
                val start = index * MultipartTransfer.CHUNK_BYTES
                row(MultipartTransfer.CHUNK, MultipartTransfer.chunkId(transferId, index),
                    MultipartTransfer.chunk(manifest, index, bytes.copyOfRange(start, start + manifest.expectedBytes(index))))
            }
            messageDao.insertAll(listOf(root) + rows)
            root
        }

    private suspend fun receiptCapacityAvailable(sender: String, additional: Int): Boolean =
        messageDao.receiptCount() + messageDao.reservedReceipts() + additional <= MAX_RECEIPTS &&
            messageDao.receiptCountForSender(sender) + messageDao.reservedReceiptsForSender(sender) + additional <= MAX_RECEIPTS_PER_SENDER

    private suspend fun admitManifest(sender: String, id: String, timestamp: Long, content: String, digest: String): InboundDirectMessageResult {
        val reject = InboundDirectMessageResult(false, "", false)
        val manifest = MultipartTransfer.manifestFromStored(content) ?: return reject
        if (id != manifest.id || !mediaCapacityAvailable(sender, manifest.count + 1) ||
            !receiptCapacityAvailable(sender, manifest.count + 1)) return reject
        if (messageDao.findBySenderAndProtocolMessageId(sender, id) != null) return reject
        val chunks = (0 until manifest.count).map { index ->
            val chunkId = MultipartTransfer.chunkId(id, index)
            if (messageDao.findBySenderAndProtocolMessageId(sender, chunkId) != null ||
                messageDao.findReceipt(sender, chunkId) != null) return reject
            MessageEntity(
                id = UUID.randomUUID().toString(), conversationId = sender, senderId = sender,
                timestamp = timestamp, type = MultipartTransfer.CHUNK, content = "$id:pending",
                isOutgoing = false, status = MessageStatus.QUEUED, protocolMessageId = chunkId
            )
        }
        val root = MessageEntity(
            id = UUID.randomUUID().toString(), conversationId = sender, senderId = sender,
            timestamp = timestamp, type = MultipartTransfer.MANIFEST, content = content,
            isOutgoing = false, status = MessageStatus.REMOTE_RECEIVED, protocolMessageId = id
        )
        messageDao.insertAll(listOf(root) + chunks)
        messageDao.insertReceipt(DirectReceiptEntity(sender, id, root.id, timestamp, digest))
        return InboundDirectMessageResult(true, root.id, true)
    }

    private suspend fun admitChunk(sender: String, id: String, timestamp: Long, content: String, digest: String): InboundDirectMessageResult {
        val reject = InboundDirectMessageResult(false, "", false)
        val chunk = MultipartTransfer.chunkFromStored(content) ?: return reject
        val root = messageDao.findBySenderAndProtocolMessageId(sender, chunk.id) ?: return reject
        if (root.isOutgoing || root.type != MultipartTransfer.MANIFEST || root.timestamp != timestamp) return reject
        val manifest = MultipartTransfer.manifestFromStored(root.content) ?: return reject
        if (chunk.index !in 0 until manifest.count || id != MultipartTransfer.chunkId(chunk.id, chunk.index) ||
            chunk.bytes.size != manifest.expectedBytes(chunk.index)) return reject
        val slot = messageDao.findBySenderAndProtocolMessageId(sender, id) ?: return reject
        if (slot.isOutgoing || slot.type != MultipartTransfer.CHUNK || slot.timestamp != timestamp ||
            slot.content != "${chunk.id}:pending") return reject
        val rows = messageDao.transferChunks(sender, chunk.id)
        if (rows.size != manifest.count || rows.any { it.isOutgoing }) return reject
        val parts = rows.mapNotNull { if (it.id == slot.id) chunk else MultipartTransfer.chunkFromStored(it.content) }
        // Only the last missing chunk can complete the object. Never issue its
        // receipt if the full manifest digest or chunk ordering disagrees.
        if (parts.size == manifest.count && MultipartTransfer.verify(manifest, parts) == null) return reject
        if (!receiptCapacityAvailable(sender, 0) || messageDao.receiptCount() >= MAX_RECEIPTS ||
            messageDao.receiptCountForSender(sender) >= MAX_RECEIPTS_PER_SENDER) return reject
        messageDao.update(slot.copy(content = content, status = MessageStatus.REMOTE_RECEIVED))
        messageDao.insertReceipt(DirectReceiptEntity(sender, id, slot.id, timestamp, digest))
        return InboundDirectMessageResult(true, slot.id, true)
    }

    /** Explicit export from the encrypted committed rows, never from a remote path. */
    suspend fun completedMultipart(root: MessageEntity): ByteArray = database.withTransaction {
        val current = messageDao.findById(root.id) ?: error("Transfer no longer exists")
        val manifest = MultipartTransfer.manifestFromStored(current.content) ?: error("Invalid manifest")
        require(current.type == MultipartTransfer.MANIFEST && current.protocolMessageId == manifest.id)
        val rows = messageDao.transferChunks(current.senderId, manifest.id)
        val parts = rows.mapNotNull { MultipartTransfer.chunkFromStored(it.content) }
        MultipartTransfer.verify(manifest, parts) ?: error("Transfer is incomplete or invalid")
    }

    suspend fun cancelMultipart(root: MessageEntity, owner: String) = database.withTransaction {
        val current = messageDao.findById(root.id) ?: return@withTransaction
        if (!current.isOutgoing || current.senderId != owner || current.type != MultipartTransfer.MANIFEST) return@withTransaction
        val id = current.protocolMessageId ?: return@withTransaction
        (listOf(current) + messageDao.transferChunks(owner, id)).forEach { messageDao.cancelDirect(it.id, owner) }
    }

    suspend fun retryMultipart(root: MessageEntity, owner: String): Boolean = database.withTransaction {
        val current = messageDao.findById(root.id) ?: return@withTransaction false
        if (!current.isOutgoing || current.senderId != owner || current.type != MultipartTransfer.MANIFEST) return@withTransaction false
        val id = current.protocolMessageId ?: return@withTransaction false
        val rows = (listOf(current) + messageDao.transferChunks(owner, id)).filter {
            it.status in listOf(MessageStatus.FAILED, MessageStatus.EXPIRED) && it.remoteReceivedAtMs == null
        }
        if (rows.isEmpty() || messageDao.pendingCount(owner) + rows.size > MAX_PENDING_DIRECT) return@withTransaction false
        rows.forEach { check(messageDao.retryDirect(it.id, owner, System.currentTimeMillis()) == 1) }
        true
    }

    /** Single service worker claims a bounded batch before making any native call. */
    suspend fun dueDirect(owner: String, now: Long, limit: Int): List<MessageEntity> =
        messageDao.dueDirect(owner, now, limit)

    suspend fun pendingDirectCount(owner: String): Int = messageDao.pendingCount(owner)

    suspend fun deferDirect(message: MessageEntity, owner: String, now: Long, nextDue: Long): Boolean =
        messageDao.deferDirect(message.id, owner, message.deliveryAttempts, now, nextDue) == 1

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
        if (kind == MultipartTransfer.MANIFEST) return@withTransaction admitManifest(senderId, protocolMessageId, timestamp, content, digest)
        if (kind == MultipartTransfer.CHUNK) return@withTransaction admitChunk(senderId, protocolMessageId, timestamp, content, digest)
        // Reserve receipt capacity for all admitted manifest placeholders.
        if (!receiptCapacityAvailable(senderId, 1)) {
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
        // Incomplete incoming groups have durable receipts but no complete
        // file. Archive tombstones, not partially decoded data or placeholders.
        val complete = HistoryArchive.multipartGroups(messages).values
            .filter(HistoryArchive::validCompleteGroup).flatten()
        HistorySnapshot(owner, receipts, messages.filterNot { MultipartTransfer.isPart(it.type) } + complete)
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
        check(local.size + added.size + messageDao.reservedReceipts() <= MAX_RECEIPTS) { "Receipt ledger capacity exceeded" }
        val senderCounts = local.groupingBy { it.senderId }.eachCount()
        added.groupingBy { it.senderId }.eachCount().forEach { (sender, count) ->
            check((senderCounts[sender] ?: 0) + count + messageDao.reservedReceiptsForSender(sender) <= MAX_RECEIPTS_PER_SENDER) {
                "Sender receipt capacity exceeded"
            }
        }
        // A multipart object is restored as a unit or not restored at all.
        // Deleted objects are never resurrected through individual tombstones;
        // a partial active overlap rejects the transaction rather than poisoning
        // the durable outbox or reserving mismatched chunks.
        val skipped = mutableSetOf<Pair<String, String?>>()
        for (group in HistoryArchive.multipartGroups(snapshot.messages).values) {
            val visible = group.map { row ->
                messageDao.findBySenderAndProtocolMessageId(row.senderId, row.protocolMessageId!!)
            }
            if (visible.any { it != null }) {
                check(visible.all { it != null }) { "Partial local transfer overlap" }
                group.zip(visible).forEach { (archived, current) ->
                    check(current != null && sameArchiveRow(archived, current)) { "Conflicting multipart history" }
                }
                check(HistoryArchive.validCompleteGroup(visible.filterNotNull())) { "Local transfer is incomplete" }
                // A receipt missing from a complete local group is handled below.
            } else if (group.any { byKey.containsKey(it.senderId to it.protocolMessageId!!) }) {
                group.forEach { skipped.add(it.senderId to it.protocolMessageId) }
            }
        }
        val newMedia = snapshot.messages.filter { row ->
            DirectMedia.isMedia(row.type) && (row.senderId to row.protocolMessageId) !in skipped &&
                (row.isOutgoing || !byKey.containsKey(row.senderId to row.protocolMessageId!!)) &&
                messageDao.findBySenderAndProtocolMessageId(row.senderId, row.protocolMessageId!!) == null
        }
        check(messageDao.mediaCount() + newMedia.size <= MAX_MEDIA_ROWS) { "Media storage capacity exceeded" }
        newMedia.groupingBy { it.conversationId }.eachCount().forEach { (peer, count) ->
            check(messageDao.mediaCountForPeer(peer) + count <= MAX_MEDIA_PER_PEER) { "Peer media capacity exceeded" }
        }
        val archivedMessages = snapshot.messages.filterNot { it.isOutgoing || (it.senderId to it.protocolMessageId) in skipped }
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
                // A visible row must still agree with the archived typed content.
                val archived = archivedMessages[key]
                if (archived != null) {
                    val current = messageDao.findBySenderAndProtocolMessageId(receipt.senderId, receipt.protocolMessageId)
                    if (current != null) check(sameArchiveRow(archived, current)) { "Conflicting receipt body" }
                }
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
        for (message in snapshot.messages.filter { it.isOutgoing && (it.senderId to it.protocolMessageId) !in skipped }) {
            val existing = messageDao.findBySenderAndProtocolMessageId(owner, message.protocolMessageId!!)
            if (existing != null) {
                check(sameArchiveRow(message, existing)) {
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

    private fun sameArchiveRow(a: MessageEntity, b: MessageEntity): Boolean =
        a.type == b.type && a.isOutgoing == b.isOutgoing && a.senderId == b.senderId &&
            a.conversationId == b.conversationId && a.protocolMessageId == b.protocolMessageId &&
            a.recipientNodeId == b.recipientNodeId && a.timestamp == b.timestamp && a.content == b.content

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

    suspend fun deleteMessage(messageId: String) = database.withTransaction {
        val row = messageDao.findById(messageId) ?: return@withTransaction
        if (row.type == MultipartTransfer.CHUNK) return@withTransaction
        if (row.type == MultipartTransfer.MANIFEST) {
            val id = row.protocolMessageId ?: return@withTransaction
            messageDao.transferChunks(row.senderId, id).forEach { messageDao.deleteById(it.id) }
        }
        messageDao.deleteById(messageId)
    }

    suspend fun deleteConversation(conversationId: String) {
        messageDao.deleteConversation(conversationId)
    }

    /** Explicit group retention: never delete an active outbound transfer or
     * only part of a file. Replay receipts remain even after payload deletion. */
    suspend fun cleanupOldMessages(olderThan: Long): Int = database.withTransaction {
        var deleted = messageDao.deleteMessagesOlderThan(olderThan)
        for (root in messageDao.oldTransferRoots(olderThan)) {
            val id = root.protocolMessageId ?: continue
            val chunks = messageDao.transferChunks(root.senderId, id)
            val group = listOf(root) + chunks
            if (group.any { it.timestamp >= olderThan || (it.isOutgoing && it.deliveryManaged &&
                    it.status in listOf(MessageStatus.QUEUED, MessageStatus.LOCAL_TRANSPORT_ACCEPTED)) }) continue
            group.forEach { messageDao.deleteById(it.id) }
            deleted += group.size
        }
        deleted
    }

    /** Opt-in maintenance only removes old incomplete/failed groups, not
     * delivered files or active outbound rows. Receipt tombstones are retained. */
    suspend fun cleanupExpiredIncompleteTransfers(olderThan: Long): Int = database.withTransaction {
        var deleted = 0
        for (root in messageDao.oldTransferRoots(olderThan)) {
            val id = root.protocolMessageId ?: continue
            val group = listOf(root) + messageDao.transferChunks(root.senderId, id)
            if (group.any { it.timestamp >= olderThan || (it.isOutgoing && it.deliveryManaged &&
                    it.status in listOf(MessageStatus.QUEUED, MessageStatus.LOCAL_TRANSPORT_ACCEPTED)) }) continue
            val complete = if (root.isOutgoing) {
                !root.deliveryManaged || (group.all { it.remoteReceivedAtMs != null } && HistoryArchive.validCompleteGroup(group))
            } else HistoryArchive.validCompleteGroup(group)
            if (complete) continue
            group.forEach { messageDao.deleteById(it.id) }
            deleted += group.size
        }
        deleted
    }

    suspend fun mediaUsage(): Int = messageDao.mediaCount()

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
