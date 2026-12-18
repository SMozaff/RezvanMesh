package com.rezvani.mesh.radio

import java.util.ArrayDeque

/** Per connected peer, including the packet currently being transmitted. */
internal const val BLE_MAX_QUEUE_PACKETS = 64
internal const val BLE_MAX_QUEUE_BYTES = 256 * 1024

/**
 * FIFO of complete, owned logical packets. The caller serializes all access
 * with the same lock used for sender lifecycle/worker ownership.
 * Keep the head reserved until its final write completes or the link closes.
 */
internal class BleWriteQueue(
    private val maxPackets: Int = BLE_MAX_QUEUE_PACKETS,
    private val maxBytes: Int = BLE_MAX_QUEUE_BYTES
) {
    private val packets = ArrayDeque<ByteArray>()
    var bytes: Int = 0
        private set
    val size: Int get() = packets.size

    fun offer(packet: ByteArray, mtu: Int): Boolean {
        val urgent = isEmergencyPacket(packet)
        val reserve = if (maxPackets >= 16) 4 else 0
        if (!urgent && (size >= maxPackets - reserve || packet.size > maxBytes - bytes - reserve * 1024)) return false
        if (urgent && packets.count(::isEmergencyPacket) >= 4) return false
        if (!BleFragmenter.canFragment(packet.size, mtu) ||
            size >= maxPackets || packet.size > maxBytes - bytes) return false
        if (urgent && packets.isNotEmpty()) {
            val head = packets.removeFirst()
            packets.addFirst(packet.copyOf())
            packets.addFirst(head)
        } else packets.addLast(packet.copyOf())
        bytes += packet.size
        return true
    }

    fun peek(): ByteArray? = packets.peekFirst()

    fun poll(): ByteArray? = packets.pollFirst()?.also { bytes -= it.size }

    fun clear() {
        packets.clear()
        bytes = 0
    }
}
