package com.rezvani.mesh.radio

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveTransportPolicyTest {
    private val ble = LinkCapacity(LinkKind.BLE, true, 49152, 0, -60)
    private val wifi = LinkCapacity(LinkKind.WIFI, true, 65535, 0)

    @Test fun smallPacketsPreferBleAndLargePreferWifi() {
        assertEquals(listOf(LinkKind.BLE, LinkKind.WIFI), AdaptiveTransportPolicy.order(64, 80, false, listOf(ble, wifi)))
        assertEquals(LinkKind.WIFI, AdaptiveTransportPolicy.order(16384, 80, false, listOf(ble, wifi)).first())
    }

    @Test fun capacityAndAvailabilityAreHardLimits() {
        assertEquals(listOf(LinkKind.WIFI), AdaptiveTransportPolicy.order(50000, 80, false, listOf(ble, wifi)))
        assertEquals(emptyList<LinkKind>(), AdaptiveTransportPolicy.order(1, 80, false, listOf(ble.copy(ready = false))))
    }

    @Test fun ordinaryTrafficRespectsEmergencyHeadroom() {
        val almostFull = ble.copy(queuedBytes = 260000, maxQueuedBytes = 262144)
        assertEquals(emptyList<LinkKind>(), AdaptiveTransportPolicy.order(64, 80, false, listOf(almostFull)))
        assertEquals(listOf(LinkKind.BLE), AdaptiveTransportPolicy.order(64, 80, false, listOf(almostFull), urgent = true))
    }

    @Test fun congestedBleAndLowBatteryInfluenceChoice() {
        assertEquals(LinkKind.WIFI, AdaptiveTransportPolicy.order(64, 80, false,
            listOf(ble.copy(queuedBytes = 100000), wifi)).first())
        assertEquals(LinkKind.BLE, AdaptiveTransportPolicy.order(2048, 10, false, listOf(ble, wifi)).first())
    }
}
