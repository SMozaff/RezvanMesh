package com.rezvani.mesh.radio

import java.util.ArrayDeque

/** Per connected peer, including the packet currently being transmitted. */
internal const val BLE_MAX_QUEUE_PACKETS = 64
internal const val BLE_MAX_QUEUE_BYTES = 256 * 1024

/** Caller owns synchronization. Capacity includes the pinned in-flight head. */
internal class BoundedPacketQueue(private val maxPackets: Int, private val maxBytes: Int) {
    private val regular = ArrayDeque<ByteArray>()
    private val urgent = ArrayDeque<ByteArray>()
    private var active: ByteArray? = null
    private var burst = 0
    var completedPackets = 0L
        private set
    var completedBytes = 0L
        private set
    var bytes = 0
        private set
    val size: Int get() = regular.size + urgent.size + if (active == null) 0 else 1

    fun offer(packet: ByteArray): Boolean {
        val priority = isEmergencyPacket(packet)
        val reserve = if (maxPackets >= 16) 4 else 0
        if (packet.isEmpty() || size >= maxPackets || packet.size > maxBytes - bytes) return false
        if (!priority && (size >= maxPackets - reserve || packet.size > maxBytes - bytes - reserve * 1024)) return false
        if (priority && urgent.size + (if (active?.let(::isEmergencyPacket) == true) 1 else 0) >= 4) return false
        val owned = packet.copyOf()
        if (size == 0) active = owned
        else if (priority) urgent.addLast(owned)
        else regular.addLast(owned)
        bytes += owned.size
        return true
    }

    fun peek(): ByteArray? {
        if (active == null) active = if (urgent.isNotEmpty() && (regular.isEmpty() || burst < 2)) {
            urgent.pollFirst()
        } else regular.pollFirst()
        return active
    }

    fun poll(): ByteArray? = peek()?.also {
        bytes -= it.size
        completedPackets++
        completedBytes += it.size
        burst = if (isEmergencyPacket(it)) (burst + 1).coerceAtMost(2) else 0
        active = null
    }

    fun clear() {
        regular.clear()
        urgent.clear()
        active = null
        burst = 0
        bytes = 0
    }
}

internal class BleWriteQueue(
    maxPackets: Int = BLE_MAX_QUEUE_PACKETS,
    maxBytes: Int = BLE_MAX_QUEUE_BYTES
) {
    private val queue = BoundedPacketQueue(maxPackets, maxBytes)
    val bytes: Int get() = queue.bytes
    val size: Int get() = queue.size
    val completedPackets: Long get() = queue.completedPackets
    val completedBytes: Long get() = queue.completedBytes
    fun offer(packet: ByteArray, mtu: Int): Boolean =
        BleFragmenter.canFragment(packet.size, mtu) && queue.offer(packet)
    fun peek(): ByteArray? = queue.peek()
    fun poll(): ByteArray? = queue.poll()
    fun clear() = queue.clear()
}
