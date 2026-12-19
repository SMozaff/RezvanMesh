package com.rezvani.mesh.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshPowerPolicyTest {
    private fun state(battery: Int = 80, charging: Boolean = false,
                      requested: Int? = null, saver: Boolean = false,
                      idle: Boolean = false, thermal: Int = 0,
                      emergency: Boolean = false): Int =
        MeshPowerPolicy.effective(battery, charging, requested, saver, idle, thermal, emergency)

    @Test fun automaticPowerAndUserSetting() {
        assertEquals(MeshPowerPolicy.DEAD, state(battery = 5))
        assertEquals(MeshPowerPolicy.HIBERNATION, state(battery = 15))
        assertEquals(MeshPowerPolicy.MINIMAL, state(battery = 30))
        assertEquals(MeshPowerPolicy.SAVER, state(battery = 50))
        assertEquals(MeshPowerPolicy.BALANCED, state())
        assertEquals(MeshPowerPolicy.ACTIVE, state(charging = true))
        assertEquals(MeshPowerPolicy.ACTIVE, state(requested = MeshPowerPolicy.ACTIVE))
        assertEquals(MeshPowerPolicy.BALANCED, state(requested = MeshPowerPolicy.EMERGENCY))
    }

    @Test fun emergencyCannotOverrideSystemSafety() {
        assertEquals(MeshPowerPolicy.EMERGENCY, state(emergency = true))
        assertEquals(MeshPowerPolicy.SAVER, state(saver = true, emergency = true))
        assertEquals(MeshPowerPolicy.MINIMAL, state(idle = true, emergency = true))
        assertEquals(MeshPowerPolicy.HIBERNATION, state(thermal = 3, emergency = true))
        assertEquals(MeshPowerPolicy.DEAD, state(thermal = 4, emergency = true))
        assertEquals(MeshPowerPolicy.DEAD, state(battery = 5, emergency = true))
        assertEquals(MeshPowerPolicy.DEAD, state(requested = MeshPowerPolicy.DEAD, emergency = true))
    }

    @Test fun radioAndWakePolicyAreBounded() {
        assertEquals(2, MeshPowerPolicy.scanTier(MeshPowerPolicy.ACTIVE))
        assertEquals(0, MeshPowerPolicy.scanTier(MeshPowerPolicy.HIBERNATION))
        assertEquals(-1, MeshPowerPolicy.scanTier(MeshPowerPolicy.DEAD))
        assertEquals(-1, MeshPowerPolicy.advertiseTier(MeshPowerPolicy.MINIMAL))
        assertTrue(MeshPowerPolicy.wifiDiscovery(MeshPowerPolicy.BALANCED))
        assertFalse(MeshPowerPolicy.wifiDiscovery(MeshPowerPolicy.SAVER))
        assertFalse(MeshPowerPolicy.mayWakeForDelivery(MeshPowerPolicy.SAVER))
        assertTrue(MeshPowerPolicy.WAKE_TIMEOUT_MS < MeshPowerPolicy.WAKE_COOLDOWN_MS)
    }
}
