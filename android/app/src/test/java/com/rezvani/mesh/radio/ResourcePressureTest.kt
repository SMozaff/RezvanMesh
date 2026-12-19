package com.rezvani.mesh.radio

import org.junit.Assert.*
import org.junit.Test

class ResourcePressureTest {
    private fun load(packets: Int, bytes: Int = 0, rate: Long? = null) =
        QueueLoad(bytes, packets, 100000, 100, rate)

    @Test fun packetSaturationAndHysteresis() {
        val policy = LinkBackpressure()
        assertEquals(LinkPressure.SATURATED, policy.update(LinkKind.BLE, load(80), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
        assertEquals(LinkPressure.SATURATED, policy.update(LinkKind.BLE, load(72), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
        assertEquals(LinkPressure.BUSY, policy.update(LinkKind.BLE, load(65), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
        assertEquals(LinkPressure.OPEN, policy.update(LinkKind.BLE, load(40), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
    }

    @Test fun measuredSlowLinkAndMemoryPressureTightenThresholds() {
        assertEquals(LinkPressure.SATURATED, LinkBackpressure().update(LinkKind.BLE,
            load(0, 65000, 1000), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
        assertEquals(LinkPressure.SATURATED, LinkBackpressure().update(LinkKind.WIFI,
            load(45), MeshPowerPolicy.ACTIVE, MemoryPressure.CRITICAL))
        assertEquals(LinkPressure.OPEN, LinkBackpressure().update(LinkKind.WIFI,
            load(45), MeshPowerPolicy.ACTIVE, MemoryPressure.NORMAL))
    }

    @Test fun pressureNeverEvictsReservedIngress() {
        val budget = IngressBudget()
        repeat(12) { assertTrue(budget.acquire(65535)) }
        budget.setPressure(MemoryPressure.CRITICAL)
        assertFalse(budget.acquire(1))
        assertEquals(12L, budget.snapshot()["ingress_packets"])
        repeat(12) { budget.release(65535) }
        assertEquals(0L, budget.snapshot()["ingress_bytes"])
        assertTrue(budget.acquire(1))
        budget.release(1)
    }

    @Test fun memoryHintsExpireAndHeapRecoveryIsHysteretic() {
        val policy = MemoryPressurePolicy()
        policy.hint(MemoryPressure.CRITICAL, 1000)
        assertEquals(MemoryPressure.CRITICAL, policy.evaluate(10, 100, 2000))
        assertEquals(MemoryPressure.NORMAL, policy.evaluate(10, 100, 31000))
        assertEquals(MemoryPressure.CRITICAL, policy.evaluate(90, 100, 32000))
        assertEquals(MemoryPressure.CRITICAL, policy.evaluate(82, 100, 33000))
        assertEquals(MemoryPressure.CONSTRAINED, policy.evaluate(70, 100, 34000))
        assertEquals(MemoryPressure.NORMAL, policy.evaluate(60, 100, 35000))
    }
}
