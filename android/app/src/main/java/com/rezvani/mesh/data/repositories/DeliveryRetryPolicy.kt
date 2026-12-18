package com.rezvani.mesh.data.repositories

/** Persistent outbox retry campaign limits. Explicit user retry starts a new campaign. */
internal object DeliveryRetryPolicy {
    const val MAX_ATTEMPTS = 64
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    fun backoffMs(attempts: Int): Long =
        (30_000L * (1L shl attempts.coerceIn(0, 4))).coerceAtMost(300_000L)
}
