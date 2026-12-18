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
}
