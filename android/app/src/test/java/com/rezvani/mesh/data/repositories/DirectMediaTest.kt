package com.rezvani.mesh.data.repositories

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class DirectMediaTest {
    @Test fun codecRoundTripAndValidation() {
        val payload = byteArrayOf(0, -1, 3)
        val kind = DirectMedia.ATTACHMENT
        val stored = DirectMedia.encode(kind, payload)
        val wire = DirectMedia.toWire(kind, stored)!!
        assertArrayEquals(payload, DirectMedia.payload(kind, wire))
        assertNull(DirectMedia.toWire(DirectMedia.VOICE, stored))
        assertNull(DirectMedia.toWire(kind, stored + "\n"))
        val corrupt = wire.copyOf().apply { this[lastIndex] = 4 }
        assertNull(DirectMedia.payload(kind, corrupt))
        assertNull(DirectMedia.payload(kind, wire.copyOf(wire.size - 1)))
        assertNotEquals(DirectMedia.receiptHash(kind, wire), DirectMedia.receiptHash(DirectMedia.TEXT, wire))
    }

    @Test fun boundedReadRejectsOversizeAndEmpty() {
        val max = ByteArray(DirectMedia.MAX_PAYLOAD_BYTES)
        assertArrayEquals(max, DirectMedia.readBounded(ByteArrayInputStream(max)))
        assertTrue(runCatching { DirectMedia.readBounded(ByteArrayInputStream(max + byteArrayOf(1))) }.isFailure)
        assertTrue(runCatching { DirectMedia.readBounded(ByteArrayInputStream(byteArrayOf())) }.isFailure)
    }
}
