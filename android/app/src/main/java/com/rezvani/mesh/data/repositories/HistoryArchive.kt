package com.rezvani.mesh.data.repositories

import com.rezvani.mesh.data.entities.DirectReceiptEntity
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.MessageStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class HistorySnapshot(
    val owner: String,
    val receipts: List<DirectReceiptEntity>,
    val messages: List<MessageEntity>
)

/** Password-encrypted logical history. Never contains native state, keys or live queue status. */
internal object HistoryArchive {
    const val MAX_MESSAGES = 10_000
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val ITERATIONS = 600_000
    private val LEGACY_MAGIC = byteArrayOf(82, 90, 72, 49) // RZH1
    private val MAGIC = byteArrayOf(82, 90, 72, 50) // RZH2: typed history
    private const val HEADER_BYTES = 4 + 16 + 12

    private class BoundedBytes : ByteArrayOutputStream() {
        override fun write(b: Int) {
            require(size() < MAX_BYTES) { "Archive exceeds capacity" }
            super.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            require(len >= 0 && len <= MAX_BYTES - size()) { "Archive exceeds capacity" }
            super.write(b, off, len)
        }
    }

    private fun cipher(mode: Int, password: CharArray, header: ByteArray): Cipher {
        require(password.size in 12..256) { "Use a recovery password of 12–256 characters" }
        val spec = PBEKeySpec(password, header.copyOfRange(4, 20), ITERATIONS, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.copyOfRange(20, HEADER_BYTES)))
                updateAAD(header)
            }
        } finally {
            key.fill(0)
        }
    }

    fun digest(body: String): String = MessageDigest.getInstance("SHA-256")
        .digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun write(snapshot: HistorySnapshot, password: CharArray, output: OutputStream) {
        require(snapshot.receipts.size <= MessageRepository.MAX_RECEIPTS && snapshot.messages.size <= MAX_MESSAGES)
        validate(snapshot)
        val bytes = BoundedBytes()
        DataOutputStream(bytes).use { data ->
            data.writeUTF(snapshot.owner)
            data.writeInt(snapshot.receipts.size)
            snapshot.receipts.forEach {
                data.writeUTF(it.senderId)
                data.writeUTF(it.protocolMessageId)
                data.writeUTF(it.localMessageId)
                data.writeLong(it.createdAtMs)
                data.writeUTF(it.bodyHash.orEmpty())
            }
            data.writeInt(snapshot.messages.size)
            snapshot.messages.forEach {
                data.writeUTF(it.id)
                data.writeUTF(it.senderId)
                data.writeUTF(it.conversationId)
                data.writeUTF(it.protocolMessageId.orEmpty())
                data.writeUTF(it.recipientNodeId.orEmpty())
                data.writeLong(it.timestamp)
                data.writeBoolean(it.isOutgoing)
                data.writeByte(it.type)
                data.writeUTF(it.content)
            }
        }
        val header = ByteArray(HEADER_BYTES).also { SecureRandom().nextBytes(it); MAGIC.copyInto(it) }
        val plain = bytes.toByteArray()
        try {
            val encrypted = cipher(Cipher.ENCRYPT_MODE, password, header).doFinal(plain)
            output.write(header)
            output.write(encrypted)
            output.flush()
        } finally {
            plain.fill(0)
            bytes.reset()
        }
    }

    fun read(input: InputStream, password: CharArray): HistorySnapshot {
        val header = ByteArray(HEADER_BYTES)
        val stream = DataInputStream(input)
        stream.readFully(header)
        val magic = header.copyOfRange(0, 4)
        val legacy = magic.contentEquals(LEGACY_MAGIC)
        require(legacy || magic.contentEquals(MAGIC)) { "Unsupported archive format" }
        val encrypted = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(count > 0 && count <= MAX_BYTES + 16 - encrypted.size()) { "Archive exceeds capacity" }
            encrypted.write(buffer, 0, count)
        }
        // Authenticate the entire file before parsing or touching Room.
        val plain = cipher(Cipher.DECRYPT_MODE, password, header).doFinal(encrypted.toByteArray())
        try {
            val data = DataInputStream(ByteArrayInputStream(plain))
            val owner = data.readUTF()
            val receiptCount = data.readInt()
            require(receiptCount in 0..MessageRepository.MAX_RECEIPTS)
            val receipts = List(receiptCount) {
                DirectReceiptEntity(data.readUTF(), data.readUTF(), data.readUTF(), data.readLong(), data.readUTF().ifEmpty { null })
            }
            val messageCount = data.readInt()
            require(messageCount in 0..MAX_MESSAGES)
            val messages = List(messageCount) {
                val id = data.readUTF()
                val sender = data.readUTF()
                val conversation = data.readUTF()
                val protocol = data.readUTF()
                val recipient = data.readUTF().ifEmpty { null }
                val time = data.readLong()
                val outgoing = data.readBoolean()
                val kind = if (legacy) DirectMedia.TEXT else data.readUnsignedByte()
                MessageEntity(id, conversation, sender, time, kind, data.readUTF(), outgoing,
                    if (outgoing) MessageStatus.CANCELLED else MessageStatus.REMOTE_RECEIVED,
                    protocolMessageId = protocol, recipientNodeId = recipient)
            }
            require(data.read() == -1) { "Trailing archive content" }
            return HistorySnapshot(owner, receipts, messages).also(::validate)
        } finally {
            plain.fill(0)
        }
    }

    fun validate(snapshot: HistorySnapshot) {
        require(MessageRepository.isNodeId(snapshot.owner))
        val receipts = snapshot.receipts.associateBy { it.senderId to it.protocolMessageId }
        require(receipts.size == snapshot.receipts.size)
        snapshot.receipts.forEach {
            require(MessageRepository.isNodeId(it.senderId) && validId(it.protocolMessageId))
            require(it.localMessageId.length in 1..128 && it.createdAtMs > 0)
            require(it.bodyHash == null || it.bodyHash.matches(Regex("^[0-9a-f]{64}$")))
        }
        require(snapshot.messages.map { it.senderId to it.protocolMessageId }.toSet().size == snapshot.messages.size)
        snapshot.messages.forEach {
            require(it.timestamp > 0 && it.id.length in 1..128)
            require(MessageRepository.isNodeId(it.senderId) && validId(it.protocolMessageId.orEmpty()))
            val wire = DirectMedia.toWire(it.type, it.content) ?: error("Invalid typed archive body")
            if (it.isOutgoing) {
                require(it.senderId == snapshot.owner && MessageRepository.isNodeId(it.recipientNodeId.orEmpty()))
                require(it.conversationId == it.recipientNodeId)
            } else {
                val receipt = receipts[it.senderId to it.protocolMessageId] ?: error("Missing receipt")
                require(it.conversationId == it.senderId && receipt.localMessageId == it.id && receipt.createdAtMs == it.timestamp)
                require(receipt.bodyHash == DirectMedia.receiptHash(it.type, wire) ||
                    (it.type == DirectMedia.TEXT && receipt.bodyHash == null))
            }
        }
        multipartGroups(snapshot.messages).values.forEach { group ->
            require(validCompleteGroup(group)) { "Incomplete or inconsistent multipart history" }
        }
        val media = snapshot.messages.filter { DirectMedia.isMedia(it.type) }
        require(media.size <= MessageRepository.MAX_MEDIA_ROWS)
        require(media.groupingBy { it.conversationId }.eachCount().values.all { it <= MessageRepository.MAX_MEDIA_PER_PEER })
    }

    /** Group by original sender and canonical transfer ID, never by display name. */
    fun multipartGroups(messages: List<MessageEntity>): Map<Pair<String, String>, List<MessageEntity>> =
        messages.filter { MultipartTransfer.isPart(it.type) }.groupBy { it.senderId to it.content.take(32) }

    fun validCompleteGroup(group: List<MessageEntity>): Boolean {
        val root = group.singleOrNull { it.type == MultipartTransfer.MANIFEST } ?: return false
        val manifest = MultipartTransfer.manifestFromStored(root.content) ?: return false
        if (root.protocolMessageId != manifest.id || group.size != manifest.count + 1) return false
        val chunks = group.filter { it.type == MultipartTransfer.CHUNK }.map { row ->
            if (row.senderId != root.senderId || row.conversationId != root.conversationId ||
                row.isOutgoing != root.isOutgoing || row.timestamp != root.timestamp ||
                row.recipientNodeId != root.recipientNodeId) return false
            val chunk = MultipartTransfer.chunkFromStored(row.content) ?: return false
            if (chunk.id != manifest.id || row.protocolMessageId != MultipartTransfer.chunkId(chunk.id, chunk.index)) return false
            chunk
        }
        return MultipartTransfer.verify(manifest, chunks) != null
    }

    private fun validId(id: String): Boolean = ProtocolMessageId.toBytes(id)?.any { it != 0.toByte() } == true
}
