package com.rezvani.mesh.data.repositories

import com.rezvani.mesh.data.entities.DirectReceiptEntity
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class HistoryArchiveTest {
    @Test
    fun roundTripAndTamperRejection() {
        val owner = "0102030405060708"
        val sender = "1112131415161718"
        val id = "0102030405060708090a0b0c0d0e0f10"
        val message = MessageEntity("local", sender, sender, 1, 0, "body", false,
            MessageStatus.REMOTE_RECEIVED, protocolMessageId = id)
        val receipt = DirectReceiptEntity(sender, id, "local", 1, HistoryArchive.digest("body"))
        val snapshot = HistorySnapshot(owner, listOf(receipt), listOf(message))
        val password = "long recovery password".toCharArray()
        val out = ByteArrayOutputStream()
        HistoryArchive.write(snapshot, password, out)
        val bytes = out.toByteArray()
        assertEquals(snapshot, HistoryArchive.read(ByteArrayInputStream(bytes), password))
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        try {
            HistoryArchive.read(ByteArrayInputStream(bytes), password)
            fail("Tampered archive was accepted")
        } catch (_: java.security.GeneralSecurityException) {
            // Expected: GCM validation precedes parsing.
        }
    }

    @Test
    fun completeMultipartRoundTripAndIncompleteRejection() {
        val owner = "0102030405060708"
        val sender = "1112131415161718"
        val id = "0102030405060708090a0b0c0d0e0f10"
        val bytes = ByteArray(MultipartTransfer.CHUNK_BYTES + 15) { it.toByte() }
        val manifestPayload = MultipartTransfer.manifest(id, MultipartTransfer.FILE, bytes)
        val manifest = MultipartTransfer.parseManifest(manifestPayload)!!
        fun row(kind: Int, protocol: String, payload: ByteArray) = MessageEntity(
            protocol, sender, sender, 1, kind, DirectMedia.encode(kind, payload), false,
            MessageStatus.REMOTE_RECEIVED, protocolMessageId = protocol
        )
        val root = row(MultipartTransfer.MANIFEST, id, manifestPayload)
        val rows = listOf(root) + (0 until manifest.count).map { index ->
            val start = index * MultipartTransfer.CHUNK_BYTES
            row(MultipartTransfer.CHUNK, MultipartTransfer.chunkId(id, index),
                MultipartTransfer.chunk(manifest, index, bytes.copyOfRange(start, start + manifest.expectedBytes(index))))
        }
        val receipts = rows.map {
            DirectReceiptEntity(sender, it.protocolMessageId!!, it.id, 1,
                DirectMedia.receiptHash(it.type, DirectMedia.toWire(it.type, it.content)!!))
        }
        val snapshot = HistorySnapshot(owner, receipts, rows)
        val password = "long recovery password".toCharArray()
        val out = ByteArrayOutputStream()
        HistoryArchive.write(snapshot, password, out)
        assertEquals(snapshot, HistoryArchive.read(ByteArrayInputStream(out.toByteArray()), password))
        try {
            HistoryArchive.validate(snapshot.copy(messages = rows.dropLast(1)))
            fail("Incomplete media group accepted")
        } catch (_: IllegalArgumentException) {
            // Complete manifest verification is mandatory before restore.
        }
    }
}
