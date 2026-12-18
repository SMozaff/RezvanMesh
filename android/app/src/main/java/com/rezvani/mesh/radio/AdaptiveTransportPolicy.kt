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
    val bytesPerSecond: Long? = null
)

internal object AdaptiveTransportPolicy {
    fun order(
        size: Int, battery: Int, charging: Boolean, links: List<LinkCapacity>
    ): List<LinkKind> = links.filter { it.ready && size in 1..it.maxPacket }
        .sortedBy { link ->
            val powerCost = if (link.kind == LinkKind.WIFI && battery <= 20 && !charging) 800L else 0L
            val congestion = link.queuedBytes / 128L
            // Actual RSSI and completed-write throughput when available.
            // Unknown links use neutral provisional costs, not fake metrics.
            val transfer = link.bytesPerSecond?.takeIf { it > 0 }?.let {
                ((size.toLong() + link.queuedBytes) * 1000 / it).coerceAtMost(60_000)
            } ?: if (link.kind == LinkKind.WIFI) 80L + size / 128L else 20L + size / 8L
            val weakBle = if (link.kind == LinkKind.BLE && (link.rssi ?: -65) < -80) 300L else 0L
            powerCost + congestion + transfer + weakBle
        }.map { it.kind }
}
