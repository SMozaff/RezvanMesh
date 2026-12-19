package com.rezvani.mesh.radio

import org.junit.Assert.*
import org.junit.Test

class BoundedPacketQueueTest {
    private fun packet(id: Int, urgent: Boolean = false) =
        ByteArray(34).apply { this[1] = if (urgent) 3 else 2; this[33] = id.toByte() }

    @Test fun pinnedHeadAndFifoPriorityWithBoundedBurst() {
        val queue = BoundedPacketQueue(16, 8192)
        assertTrue(queue.offer(packet(1)))
        assertTrue(queue.offer(packet(2)))
        assertTrue(queue.offer(packet(3, true)))
        assertTrue(queue.offer(packet(4, true)))
        assertTrue(queue.offer(packet(5, true)))
        assertTrue(queue.offer(packet(6, true)))
        assertFalse(queue.offer(packet(7, true)))
        assertEquals(6 * 34, queue.bytes)
        assertEquals(listOf(1, 3, 4, 2, 5, 6), List(6) { queue.poll()!![33].toInt() })
        assertEquals(0, queue.bytes)
        assertNull(queue.peek())
    }

    @Test fun reservesCapacityAndCopiesOwnedBytes() {
        val queue = BoundedPacketQueue(16, 8192)
        val first = packet(1)
        assertTrue(queue.offer(first))
        first[33] = 9
        repeat(11) { assertTrue(queue.offer(packet(2))) }
        assertFalse(queue.offer(packet(3)))
        repeat(4) { assertTrue(queue.offer(packet(4, true))) }
        assertEquals(1, queue.peek()!![33].toInt())
        queue.clear()
        assertEquals(0, queue.size)
        assertEquals(0, queue.bytes)
    }
}
