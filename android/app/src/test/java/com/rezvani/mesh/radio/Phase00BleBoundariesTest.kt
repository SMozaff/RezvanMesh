package com.rezvani.mesh.radio

import java.util.concurrent.ArrayBlockingQueue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase00BleBoundariesTest {
    @Test
    fun `P00 T05 idle queue accepts 128 fragments but rejects 129 across MTUs`() {
        // Whole-write limit is MTU-3, fragment chunk is MTU-3-8.
        // Exact golden boundaries, not derived from the production constant.
        val cases = listOf(23 to 1536, 247 to 30208, 517 to 64768)
        for ((mtu, boundary) in cases) {
            val packet = ByteArray(boundary) { (it % 251).toByte() }
            val accepted = BleFragmenter.fragment(packet, mtu, 42)
            assertEquals(128, accepted.size)
            val queue = ArrayBlockingQueue<ByteArray>(BLE_MAX_QUEUE_DEPTH)
            assertTrue(offerBleWrites(queue, accepted))
            assertEquals(128, queue.size)
            val receiver = BleReassembler()
            var rebuilt: ByteArray? = null
            while (queue.isNotEmpty()) {
                rebuilt = receiver.offer("fixture-peer", queue.remove()) ?: rebuilt
            }
            assertArrayEquals(packet, rebuilt)

            val rejected = BleFragmenter.fragment(ByteArray(boundary + 1), mtu, 43)
            assertTrue(BleFragmenter.canFragment(boundary + 1))
            assertEquals(129, rejected.size)
            assertFalse(offerBleWrites(queue, rejected))
            assertTrue(queue.isEmpty())
            println("P00-T05 BASELINE_QUEUE_LIMIT mtu=$mtu maxEmptyQueueBytes=$boundary rejectedBytes=${boundary + 1}")
        }
    }

    @Test
    fun `P00 T05 fragment limit differs from byte limit at default mtu`() {
        val maximumFragments = BleFragmenter.fragment(ByteArray(49152), 23, 8)
        assertEquals(4096, maximumFragments.size)
        assertTrue(BleFragmenter.canFragment(49153))
        assertTrue(BleFragmenter.fragment(ByteArray(49153), 23, 9).isEmpty())
        assertEquals(130, BleFragmenter.fragment(ByteArray(65536), 517, 10).size)
        assertFalse(offerBleWrites(
            ArrayBlockingQueue(BLE_MAX_QUEUE_DEPTH),
            BleFragmenter.fragment(ByteArray(65536), 517, 10)
        ))
        println("P00-T05 BASELINE_FRAGMENT_LIMIT defaultMtu=49152 maxMtuPacket=65536 queueRejects=true")
    }

    @Test
    fun `P00 T05 idle rollback preserves already queued writes`() {
        val queue = ArrayBlockingQueue<ByteArray>(BLE_MAX_QUEUE_DEPTH)
        val earlier = byteArrayOf(1, 2, 3)
        assertTrue(queue.offer(earlier))
        val writes = BleFragmenter.fragment(ByteArray(1536), 23, 4)
        assertEquals(128, writes.size)
        assertFalse(offerBleWrites(queue, writes))
        assertEquals(1, queue.size)
        assertArrayEquals(earlier, queue.remove())
    }
}
