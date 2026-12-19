package com.rezvani.mesh.radio

/** Local admission decisions only. Neither socket write nor GATT acceptance
 * proves receipt or custody. No cross-link resend after ambiguous acceptance:
 * native/Room retry owns the stable message identity and lifetime. */
internal enum class LinkKind { BLE, WIFI }

internal data class LinkCapacity(
    val kind: LinkKind,
    val ready: Boolean,
    val maxPacket: Int,
    val queuedBytes: Int,
    val rssi: Int? = null,
    val bytesPerSecond: Long? = null,
    val maxQueuedBytes: Int = Int.MAX_VALUE,
    val pressure: LinkPressure = LinkPressure.OPEN
)

internal object AdaptiveTransportPolicy {
    fun order(
        size: Int, battery: Int, charging: Boolean, links: List<LinkCapacity>, urgent: Boolean = false, powerSaver: Boolean = false
    ): List<LinkKind> = links.filter { it.ready && size in 1..it.maxPacket &&
            size.toLong() <= it.maxQueuedBytes.toLong() - it.queuedBytes - (if (urgent) 0 else 4096) }
        .sortedBy { link ->
            val powerCost = if (link.kind == LinkKind.WIFI && (powerSaver || battery <= 20) && !charging && !urgent) 800L else 0L
            val congestion = link.queuedBytes / 128L +
                1000L * link.queuedBytes / link.maxQueuedBytes.coerceAtLeast(1)
            // Actual RSSI and completed-write throughput when available.
            // Unknown links use neutral provisional costs, not fake metrics.
            val transfer = link.bytesPerSecond?.takeIf { it > 0 }?.let {
                ((size.toLong() + link.queuedBytes) * 1000 / it).coerceAtMost(60_000)
            } ?: if (link.kind == LinkKind.WIFI) 80L + size / 128L else 20L + size / 8L
            val weakBle = if (link.kind == LinkKind.BLE && (link.rssi ?: -65) < -80) 300L else 0L
            val queueCost = when (link.pressure) {
                LinkPressure.OPEN -> 0L
                LinkPressure.BUSY -> 1000L
                LinkPressure.SATURATED -> 60_000L
            }
            powerCost + congestion + transfer + weakBle + queueCost
        }.map { it.kind }
}
