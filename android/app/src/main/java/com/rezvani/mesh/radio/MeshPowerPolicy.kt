package com.rezvani.mesh.radio

/** Native PowerState ordinals; conservatively constrained by Android policy.
 * These are provisional operating policies, not measured energy budgets. */
internal object MeshPowerPolicy {
    const val EMERGENCY = 0
    const val ACTIVE = 1
    const val BALANCED = 2
    const val SAVER = 3
    const val MINIMAL = 4
    const val HIBERNATION = 5
    const val DEAD = 6
    const val EMERGENCY_LEASE_MS = 120_000L
    const val WAKE_TIMEOUT_MS = 5_000L
    const val WAKE_COOLDOWN_MS = 30_000L

    fun effective(battery: Int, charging: Boolean, requested: Int?,
                  saver: Boolean, idle: Boolean, thermal: Int, emergency: Boolean): Int {
        val auto = when {
            charging -> ACTIVE
            battery <= 5 -> DEAD
            battery <= 15 -> HIBERNATION
            battery <= 30 -> MINIMAL
            battery <= 50 -> SAVER
            battery <= 80 -> BALANCED
            else -> ACTIVE
        }
        val manual = requested?.takeIf { it in ACTIVE..DEAD } ?: auto
        // A manual setting cannot defeat critical battery or thermal limits.
        val safetyFloor = when {
            (!charging && battery <= 5) || thermal >= 4 -> DEAD
            thermal >= 3 || (!charging && battery <= 15) -> HIBERNATION
            idle -> MINIMAL
            saver -> SAVER
            else -> EMERGENCY
        }
        val preferred = if (emergency && manual < DEAD) EMERGENCY else manual
        return maxOf(preferred, safetyFloor)
    }

    fun scanTier(state: Int): Int = when (state) {
        EMERGENCY, ACTIVE -> 2
        BALANCED -> 1
        SAVER, MINIMAL, HIBERNATION -> 0
        else -> -1
    }
    fun advertiseTier(state: Int): Int = when (state) {
        EMERGENCY, ACTIVE -> 2
        BALANCED -> 1
        SAVER -> 0
        else -> -1
    }
    fun wifiDiscovery(state: Int): Boolean = state <= BALANCED
    fun mayWakeForDelivery(state: Int): Boolean = state <= BALANCED
}
