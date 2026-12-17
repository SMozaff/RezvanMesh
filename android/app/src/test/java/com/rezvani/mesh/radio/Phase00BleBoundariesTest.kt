package com.rezvani.mesh.radio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Existing Phase 00 boundary fixtures updated for Phase 01 packet admission. */
class Phase00BleBoundariesTest {
    @Test
    fun `logical packets cross the old 128 fragment boundary across MTUs`() {
        val cases = listOf(23 to 1536, 247 to 30208, 517 to 64768)
        for ((mtu, boundary) in cases) {
            val packet = ByteArray(boundary + 1) { (it % 251).toByte() }
            val queue = BleWriteQueue()
            assertTrue(queue.offer(packet, mtu))
            assertEquals(1, queue.size)
            assertEquals(packet.size, queue.bytes)
            val receiver = BleReassembler()
            var rebuilt: ByteArray? = null
            val writes = BleFragmenter.fragment(queue.peek()!!, mtu, 42)
            assertTrue(writes.size > 128)
            writes.forEach { rebuilt = receiver.offer("fixture-peer", it) ?: rebuilt }
            assertArrayEquals(packet, rebuilt)
            queue.poll()
            assertEquals(0, queue.size)
            assertEquals(0, queue.bytes)
        }
    }

    @Test
    fun `fragment limit differs from byte limit at default mtu`() {
        val queue = BleWriteQueue()
        assertEquals(4096, BleFragmenter.fragment(ByteArray(49152), 23, 8).size)
        assertTrue(queue.offer(ByteArray(49152), 23))
        assertFalse(queue.offer(ByteArray(49153), 23))
        assertTrue(BleFragmenter.fragment(ByteArray(49153), 23, 9).isEmpty())
        assertEquals(131, BleFragmenter.fragment(ByteArray(65536), 517, 10).size)
        assertTrue(queue.offer(ByteArray(65536), 517))
    }

    @Test
    fun `rejection preserves previously admitted packets`() {
        val queue = BleWriteQueue(maxPackets = 2, maxBytes = 10)
        val earlier = byteArrayOf(1, 2, 3)
        assertTrue(queue.offer(earlier, 23))
        assertFalse(queue.offer(ByteArray(8), 23))
        assertEquals(1, queue.size)
        assertEquals(3, queue.bytes)
        assertArrayEquals(earlier, queue.poll())
    }
}
