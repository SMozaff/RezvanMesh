package com.rezvani.mesh.radio

/**
 * Application-layer fragmentation + reassembly for GATT.
 *
 * A GATT write is capped at the negotiated ATT MTU (default 23B; we negotiate
 * up to 517). Olm pre-key messages (~200B), KeyAnnouncements (90B) and voice
 * clips (16-31KB) exceed one write, so packets sent over GATT are split into
 * fragments and rebuilt on the receiver. Advertisement traffic (26B) does NOT
 * go through here.
 *
 * Fragment wire format (one fragment == one GATT write):
 *   [0]      magic 0xF0   (a whole mesh packet starts with version 0x01, so
 *                          0xF0 unambiguously marks a fragment)
 *   [1]      reserved 0x00
 *   [2..3]   msgId  u16 BE (groups fragments of one logical packet)
 *   [4..5]   index  u16 BE (0-based fragment number)
 *   [6..7]   total  u16 BE (fragment count for this message)
 *   [8..]    chunk
 *
 * Single-hop, write-with-response transport is reliable and in-order, so v1
 * needs no ARQ/FEC. Multi-hop voice (future) would.
 */
object BleFragmenter {
    const val MAGIC: Byte = 0xF0.toByte()
    const val HEADER = 8
    private const val ATT_OVERHEAD = 3   // opcode + attribute handle
    private const val MIN_MTU = 23
    private const val MAX_MTU = 517
    const val MAX_WRITE_BYTES = 512 // GATT attribute value limit

    /**
     * Largest logical packet that can be fragmented and successfully reassembled.
     *
     * This must match [BleReassembler]'s default `maxPacketBytes`. The sender
     * used to impose no limit at all, which made oversized packets fail in two
     * different silent ways:
     *
     * * A packet large enough to need more than 65 535 fragments had its
     *   `total` field -- a `u16` on the wire -- wrap, so the receiver saw a
     *   small `total` and discarded every fragment.
     * * A packet over the receiver's 64 KiB cap was accepted fragment by
     *   fragment and then dropped at the byte-count check, having already
     *   consumed the receiver's reassembly budget.
     *
     * In both cases the sender believed it had queued the packet. Checking here
     * lets the sender report a real failure instead.
     */
    const val MAX_PACKET_BYTES = 64 * 1024

    /**
     * Ceiling on the fragment count.
     *
     * Matches [BleReassembler]'s maxFragments. At MTU 23 the
     * ceiling permits 49,152 payload bytes, not the full 64 KiB.
     */
    const val MAX_FRAGMENTS = 4_096

    /**
     * Whether a packet of [packetSize] bytes can be fragmented and reassembled.
     *
     * Callers must check this before queueing, so an oversized packet is
     * reported as rejected rather than vanishing.
     */
    fun canFragment(packetSize: Int): Boolean = packetSize in 1..MAX_PACKET_BYTES

    fun maxWriteBytes(mtu: Int): Int = minOf(MAX_WRITE_BYTES, mtu.coerceIn(MIN_MTU, MAX_MTU) - ATT_OVERHEAD)

    fun maxPacketBytes(mtu: Int): Int = minOf(MAX_PACKET_BYTES, (maxWriteBytes(mtu) - HEADER) * MAX_FRAGMENTS)

    fun canFragment(packetSize: Int, mtu: Int): Boolean = packetSize in 1..maxPacketBytes(mtu)

    /**
     * Split a full packet into MTU-sized fragments.
     *
     * Returns an empty list if the packet cannot be represented on the wire.
     * Callers should use [canFragment] first so they can surface a failure;
     * this check exists so the function cannot produce a corrupt `total` field
     * even if a future caller forgets.
     */
    fun fragment(packet: ByteArray, mtu: Int, msgId: Int): List<ByteArray> {
        if (!canFragment(packet.size, mtu)) return emptyList()

        val chunkSize = maxWriteBytes(mtu) - HEADER
        val total = ((packet.size + chunkSize - 1) / chunkSize).coerceAtLeast(1)
        // Belt and braces: at the minimum chunk size an oversized packet could
        // still exceed the fragment ceiling, and `total` is written as a u16.
        if (total > MAX_FRAGMENTS) return emptyList()

        val out = ArrayList<ByteArray>(total)
        var offset = 0
        for (idx in 0 until total) {
            val end = minOf(offset + chunkSize, packet.size)
            val chunk = packet.copyOfRange(offset, end)
            val frag = ByteArray(HEADER + chunk.size)
            frag[0] = MAGIC
            frag[1] = 0x00
            frag[2] = (msgId ushr 8).toByte(); frag[3] = msgId.toByte()
            frag[4] = (idx ushr 8).toByte();   frag[5] = idx.toByte()
            frag[6] = (total ushr 8).toByte(); frag[7] = total.toByte()
            chunk.copyInto(frag, HEADER)
            out.add(frag)
            offset = end
        }
        return out
    }
}

/**
 * Single bounded receive buffer shared by the GATT server. All mutation,
 * admission, expiry and completion are serialized so capacity is a hard limit.
 */
class BleReassembler(
    private val maxInFlight: Int = 8,
    private val timeoutMs: Long = 15_000L,
    private val maxFragments: Int = BleFragmenter.MAX_FRAGMENTS,
    private val maxPacketBytes: Int = BleFragmenter.MAX_PACKET_BYTES
) {
    data class Result(val accepted: Boolean, val packet: ByteArray? = null)

    private data class Key(val sender: String, val msgId: Int)
    private class Partial(
        val total: Int,
        val chunks: Array<ByteArray?>,
        var received: Int,
        var byteCount: Int,
        var lastProgress: Long
    )
    private val partials = mutableMapOf<Key, Partial>()

    fun offer(sender: String, data: ByteArray): ByteArray? = accept(sender, data).packet

    /** Distinguish an accepted incomplete fragment from a rejected write. */
    @Synchronized
    fun accept(sender: String, data: ByteArray): Result {
        if (data.isEmpty() || data.size > BleFragmenter.MAX_WRITE_BYTES) return Result(false)
        val now = System.nanoTime() / 1_000_000L
        partials.entries.removeAll { now - it.value.lastProgress >= timeoutMs }
        if (data[0] != BleFragmenter.MAGIC) {
            return if (data.size <= maxPacketBytes) Result(true, data) else Result(false)
        }
        if (data.size <= BleFragmenter.HEADER || data[1] != 0.toByte()) return Result(false)

        val msgId = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val index = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val total = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        if (total !in 1..minOf(maxFragments, maxPacketBytes) || index >= total) return Result(false)

        val key = Key(sender, msgId)
        val chunk = data.copyOfRange(BleFragmenter.HEADER, data.size)
        val partial = partials[key] ?: run {
            if (partials.size >= maxInFlight || chunk.size > maxPacketBytes) return Result(false)
            Partial(total, arrayOfNulls(total), 0, 0, now).also { partials[key] = it }
        }

        if (partial.total != total) return Result(false)
        val previous = partial.chunks[index]
        if (previous != null) return Result(previous.contentEquals(chunk))
        if (chunk.size > maxPacketBytes - partial.byteCount) {
            partials.remove(key)
            return Result(false)
        }
        partial.chunks[index] = chunk
        partial.byteCount += chunk.size
        partial.received++
        partial.lastProgress = now

        if (partial.received != partial.total) return Result(true)
        partials.remove(key)
        val packet = ByteArray(partial.byteCount)
        var offset = 0
        for (c in partial.chunks) {
            c!!.copyInto(packet, offset)
            offset += c.size
        }
        return Result(true, packet)
    }

    @Synchronized
    fun clearPeer(sender: String) {
        partials.keys.removeAll { it.sender == sender }
    }

    @Synchronized
    fun clear() = partials.clear()
}
