package com.rezvani.mesh.radio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRuntimeTest {
    private val allowed = MeshRuntime.Access(
        blePermission = true, wifiPermission = false, bluetoothOn = false, wifiOn = false,
        backgroundRestricted = false, batteryExempt = false, notificationVisible = false, unlocked = true
    )

    @Test fun rebootRequiresOptInAndRespectsExplicitStop() {
        assertFalse(MeshRuntime.bootAllowed(false, false, allowed))
        assertFalse(MeshRuntime.bootAllowed(true, true, allowed))
        assertTrue(MeshRuntime.bootAllowed(true, false, allowed))
    }

    @Test fun unavailablePermissionOrSystemRestrictionBlocksBoot() {
        assertFalse(MeshRuntime.bootAllowed(true, false, allowed.copy(blePermission = false)))
        assertFalse(MeshRuntime.bootAllowed(true, false, allowed.copy(unlocked = false)))
        assertFalse(MeshRuntime.bootAllowed(true, false, allowed.copy(backgroundRestricted = true)))
        assertTrue(MeshRuntime.bootAllowed(true, false, allowed.copy(blePermission = false, wifiPermission = true)))
    }

    @Test fun permissionAndActualAvailabilityAreIndependent() {
        assertTrue(allowed.anyPermission)
        assertFalse(allowed.anyRadio)
        assertTrue(allowed.copy(bluetoothOn = true).anyRadio)
        assertFalse(allowed.copy(wifiOn = true).anyRadio)
    }
}
