package com.rezvani.mesh.radio

/** Runtime-only policy. Hard queue capacities never grow or evict accepted work. */
internal enum class MemoryPressure { NORMAL, CONSTRAINED, CRITICAL }
internal enum class LinkPressure { OPEN, BUSY, SATURATED }

internal data class QueueLoad(
    val bytes: Int,
    val packets: Int,
    val byteLimit: Int,
    val packetLimit: Int,
    val bytesPerSecond: Long?,
    val completedPackets: Long = 0,
    val completedBytes: Long = 0
) {
    val percent: Int get() = maxOf(
        (100L * bytes / byteLimit.coerceAtLeast(1)).toInt(),
        (100L * packets / packetLimit.coerceAtLeast(1)).toInt()
    ).coerceIn(0, 100)
}

/** A distinct state machine per connection; hysteresis avoids flapping near
 * thresholds. A measured slow drain lowers the permitted backlog. */
internal class LinkBackpressure {
    private var state = LinkPressure.OPEN

    @Synchronized
    fun update(kind: LinkKind, load: QueueLoad, power: Int, memory: MemoryPressure): LinkPressure {
        val slow = load.bytesPerSecond?.let { it < (if (kind == LinkKind.BLE) 2048L else 32768L) } == true
        val constrained = power >= MeshPowerPolicy.SAVER || memory != MemoryPressure.NORMAL
        val high = when {
            memory == MemoryPressure.CRITICAL -> 45
            constrained || slow -> 60
            else -> 80
        }
        val busy = high - 20
        val percent = load.percent
        state = when (state) {
            LinkPressure.SATURATED -> if (percent >= high - 10) LinkPressure.SATURATED
                else if (percent >= busy - 10) LinkPressure.BUSY else LinkPressure.OPEN
            LinkPressure.BUSY -> if (percent >= high) LinkPressure.SATURATED
                else if (percent >= busy - 10) LinkPressure.BUSY else LinkPressure.OPEN
            LinkPressure.OPEN -> if (percent >= high) LinkPressure.SATURATED
                else if (percent >= busy) LinkPressure.BUSY else LinkPressure.OPEN
        }
        return state
    }
}

/** Byte and packet reservation is one transaction; release exactly once on
 * coroutine completion. Tightening is non-destructive to existing reservations. */
internal class IngressBudget {
    private var bytes = 0
    private var packets = 0
    private var peak = 0
    private var pressure = MemoryPressure.NORMAL

    @Synchronized fun setPressure(value: MemoryPressure) { pressure = value }
    private fun byteLimit() = when (pressure) {
        MemoryPressure.NORMAL -> 8 * 1024 * 1024
        MemoryPressure.CONSTRAINED -> 2 * 1024 * 1024
        MemoryPressure.CRITICAL -> 512 * 1024
    }
    private fun packetLimit() = when (pressure) {
        MemoryPressure.NORMAL -> 128
        MemoryPressure.CONSTRAINED -> 32
        MemoryPressure.CRITICAL -> 8
    }

    @Synchronized fun acquire(size: Int): Boolean {
        if (size !in 1..65535 || packets >= packetLimit() || size > byteLimit() - bytes) return false
        packets++
        bytes += size
        peak = maxOf(peak, bytes)
        return true
    }

    @Synchronized fun release(size: Int) {
        check(packets > 0 && size in 1..bytes)
        packets--
        bytes -= size
    }

    @Synchronized fun snapshot(): Map<String, Long> = mapOf(
        "ingress_bytes" to bytes.toLong(),
        "ingress_packets" to packets.toLong(),
        "ingress_peak_bytes" to peak.toLong(),
        "ingress_byte_limit" to byteLimit().toLong(),
        "ingress_packet_limit" to packetLimit().toLong(),
        "ingress_available_slots" to (packetLimit() - packets).coerceAtLeast(0).toLong()
    )
}

/** Callback hints are leased, not sticky. Sampled heap pressure has hysteresis. */
internal class MemoryPressurePolicy {
    private var hint = MemoryPressure.NORMAL
    private var until = 0L
    private var heapPressure = MemoryPressure.NORMAL

    @Synchronized fun hint(value: MemoryPressure, now: Long) {
        if (now >= until || value.ordinal >= hint.ordinal) hint = value
        until = now + 30_000L
    }

    @Synchronized fun evaluate(used: Long, limit: Long, now: Long): MemoryPressure {
        val percent = if (limit > 0) used.coerceIn(0, limit).toDouble() / limit * 100 else 0.0
        heapPressure = when {
            percent >= 90 || (heapPressure == MemoryPressure.CRITICAL && percent >= 80) -> MemoryPressure.CRITICAL
            percent >= 75 || (heapPressure != MemoryPressure.NORMAL && percent >= 65) -> MemoryPressure.CONSTRAINED
            else -> MemoryPressure.NORMAL
        }
        val currentHint = if (now < until) hint else MemoryPressure.NORMAL
        return maxOf(heapPressure, currentHint)
    }
}
