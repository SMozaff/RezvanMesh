package com.rezvani.mesh.radio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * Regression tests for action-frame dispatch.
 *
 * The Rust `Action` enum serializes `SendWifiPacket` as type `0x02`, but
 * `ActionDispatcher` had no case for it, so the frame parsed successfully and
 * then fell through to "Unknown action type" -- the packet was dropped with no
 * error surfaced to the caller.
 */
class ActionDispatcherTest {

    /** Records what the dispatcher asked the radio to do. */
    private class FakeRadioController : RadioController {
        var wifiIp: Int? = null
        var wifiPort: Int? = null
        var wifiData: ByteArray? = null
        var wifiAccepted = true
        val bleSends = mutableListOf<Pair<String, ByteArray>>()
        var advertised: ByteArray? = null
        var scanIntervalMs: Long? = null
        var scanWindowMs: Long? = null

        override fun sendWifiPacket(peerIpAddress: String, port: Int, data: ByteArray): Boolean {
            error("dispatcher must use the numeric-IP overload, not the string one")
        }

        override fun sendWifiPacket(ip: Int, port: Int, data: ByteArray): Boolean {
            wifiIp = ip
            wifiPort = port
            wifiData = data
            return wifiAccepted
        }

        override fun startBleAdvertising(adData: ByteArray, intervalMs: Int) {
            advertised = adData
        }

        override fun startBleScan(intervalMs: Long, windowMs: Long) {
            scanIntervalMs = intervalMs
            scanWindowMs = windowMs
        }

        override fun stopBleScan() = Unit
        override fun stopBleAdvertising() = Unit
        override fun connectToPeer(peerMacAddress: String) = false
        override fun sendBlePacket(peerMacAddress: String, data: ByteArray) = false
        override fun disconnectPeer(peerMacAddress: String) = Unit
        override fun sendBroadcastPacket(data: ByteArray) = SendResult.NoReachablePeer
        override fun isWifiDirectSupported() = true
        override fun startWifiDirectDiscovery() = Unit
        override fun stopWifiDirectDiscovery() = Unit
        override fun connectWifiDirect(peerMacAddress: String) = false
        override fun disconnectWifiDirect(peerIpAddress: String) = Unit
        override fun getCurrentRssi(peerMacAddress: String) = Int.MIN_VALUE
        override fun setBleTxPower(dbm: Int) = Unit
        override fun setWifiTxPower(dbm: Int) = Unit
        override fun onDestroy() = Unit
        override fun getMacForNodeId(nodeIdHex: String): String? = null
        override fun sendToNodeId(nodeIdHex: String, data: ByteArray): SendResult {
            bleSends.add(nodeIdHex to data.copyOf())
            return SendResult.NoReachablePeer
        }
    }

    /** Build an action frame exactly the way `rezvan-core/src/action.rs` does. */
    private fun actionFrame(type: Int, payload: ByteArray): ByteArray {
        val out = ArrayList<Byte>(3 + payload.size)
        out.add(1) // action count
        out.add(type.toByte())
        out.add(((payload.size shr 8) and 0xFF).toByte())
        out.add((payload.size and 0xFF).toByte())
        payload.forEach { out.add(it) }
        return out.toByteArray()
    }

    private fun wifiPayload(ip: ByteArray, port: Int, data: ByteArray): ByteArray {
        require(ip.size == 4)
        return ip + byteArrayOf(
            ((port shr 8) and 0xFF).toByte(),
            (port and 0xFF).toByte()
        ) + data
    }

    @Test
    fun `wifi action is dispatched with the parsed ip port and payload`() {
        val radio = FakeRadioController()
        val data = byteArrayOf(9, 8, 7)
        val frame = actionFrame(0x02, wifiPayload(byteArrayOf(192.toByte(), 168.toByte(), 0, 1), 4237, data))

        val result = ActionDispatcher.dispatch(frame, radio)

        assertTrue("expected Queued, got $result", result is SendResult.Queued)
        // 192.168.0.1 in network byte order, i.e. the sign bit set.
        assertEquals(0xC0A80001.toInt(), radio.wifiIp)
        assertEquals(4237, radio.wifiPort)
        assertArrayEquals(data, radio.wifiData)
    }

    @Test
    fun `wifi action reports failure when the transport rejects it`() {
        val radio = FakeRadioController().apply { wifiAccepted = false }
        val frame = actionFrame(0x02, wifiPayload(byteArrayOf(10, 0, 0, 5), 1, byteArrayOf(1)))

        val result = ActionDispatcher.dispatch(frame, radio)

        assertTrue("expected Failed, got $result", result is SendResult.Failed)
    }

    @Test
    fun `wifi action with a short header is rejected`() {
        val radio = FakeRadioController()

        // Only 5 bytes: IP but no port.
        val tooShort = actionFrame(0x02, byteArrayOf(192.toByte(), 168.toByte(), 0, 1, 0))
        assertTrue(ActionDispatcher.dispatch(tooShort, radio) is SendResult.Failed)

        // Header present but no packet data.
        val noData = actionFrame(0x02, wifiPayload(byteArrayOf(192.toByte(), 168.toByte(), 0, 1), 4237, ByteArray(0)))
        assertTrue(ActionDispatcher.dispatch(noData, radio) is SendResult.Failed)

        assertEquals(null, radio.wifiIp)
    }

    @Test
    fun `ble advertisement action is still dispatched`() {
        val radio = FakeRadioController()
        val adv = ByteArray(24) { 0x5A.toByte() }
        ActionDispatcher.dispatch(actionFrame(0x01, adv), radio)
        assertArrayEquals(adv, radio.advertised)
    }

    @Test
    fun `scan interval action is still parsed`() {
        val radio = FakeRadioController()
        val payload = byteArrayOf(
            0x00, 0x00, 0x03, 0xE8.toByte(), // intervalMs = 1000
            0x00, 0x00, 0x03, 0xE8.toByte()  // windowMs  = 1000
        )
        ActionDispatcher.dispatch(actionFrame(0x04, payload), radio)
        assertEquals(1000L, radio.scanIntervalMs)
        assertEquals(1000L, radio.scanWindowMs)
    }

    @Test
    fun `truncated frame is rejected without dispatching`() {
        val radio = FakeRadioController()
        assertTrue(ActionDispatcher.dispatch(byteArrayOf(1, 2, 3), radio) is SendResult.Failed)
        assertTrue(ActionDispatcher.dispatch(ByteArray(0), radio) is SendResult.Failed)
    }

    @Test
    fun `ble packet action is still dispatched`() {
        val radio = FakeRadioController()
        val target = ByteArray(8) { 0x11.toByte() }
        val data = byteArrayOf(1, 2, 3, 4)
        val frame = actionFrame(0x03, target + data)
        // No MAC is registered for this NodeId, so the fake reports no reachable
        // peer -- what matters is that it reached the BLE path at all.
        ActionDispatcher.dispatch(frame, radio)
        assertEquals(null, radio.wifiIp)
    }

    /**
     * P00-T01: observe baseline loss, NOT a passing delivery regression.
     * The identical type-03 bytes reach the radio via the outgoing dispatcher.
     * On the actual service receive seam, the UI/ACK callbacks still execute,
     * but no radio call is made. Phase 01 must invert the zero-send assertion.
     */
    @Test
    fun phase00IncomingRelayLossCharacterization() = runBlocking {
        val target = ByteArray(8) { 0x11 }
        val packet = byteArrayOf(1, 2, 3, 4)
        val messageId = ByteArray(16) { 0x22 }
        val senderId = ByteArray(8) { 0x33 }
        val ui = ByteArray(39).apply {
            this[36] = 1 // content length, big endian
            this[37] = 0x41 // content
            this[38] = 0 // no protocol message ID
        }
        val relay = actionFrame(0x03, target + packet)
        val notify = actionFrame(0x05, ui)
        val ack = actionFrame(0x07, messageId + senderId)
        val batch = byteArrayOf(3) + relay.copyOfRange(1, relay.size) +
                notify.copyOfRange(1, notify.size) + ack.copyOfRange(1, ack.size)

        val outgoing = FakeRadioController()
        ActionDispatcher.dispatch(relay, outgoing)
        assertEquals(1, outgoing.bleSends.size)
        assertEquals("1111111111111111", outgoing.bleSends.single().first)
        assertArrayEquals(packet, outgoing.bleSends.single().second)

        val receiving = FakeRadioController()
        val events = mutableListOf<String>()
        dispatchIncomingActions(batch, receiving, { msg ->
            assertArrayEquals(byteArrayOf(0x41), msg.content)
            events.add("UI")
        }, { id, sender ->
            assertArrayEquals(messageId, id)
            assertArrayEquals(senderId, sender)
            events.add("ACK")
        })
        assertEquals(listOf("UI", "ACK"), events)
        assertEquals("RZ-001 baseline: incoming relay was dropped; invert after remediation",
            0, receiving.bleSends.size)
        println("P00-T01 BASELINE_DEFECT_OBSERVED: outgoing=1 incoming=0 UI=1 ACK=1")
    }

    @Test
    fun phase00IncomingMalformedFramesDoNotNotify() = runBlocking {
        val radio = FakeRadioController()
        val frames = listOf(null, byteArrayOf(), byteArrayOf(0),
            byteArrayOf(1, 7, 0), byteArrayOf(1, 7, 0, 24, 1),
            actionFrame(0x7f, byteArrayOf(1)), actionFrame(0x05, ByteArray(37)))
        for (frame in frames) {
            dispatchIncomingActions(frame, radio,
                { error("Malformed frame notified UI") },
                { _, _ -> error("Malformed frame notified ACK") })
        }
        assertTrue(radio.bleSends.isEmpty())
    }

    @Test
    fun phase00IncomingTimestampUnitsCharacterization() = runBlocking {
        val createdMs = 1_700_000_000_123L
        val receivedUs = 1_700_000_000_456_000L
        val id = ByteArray(16) { 0x33 }
        fun notify(timestamp: Long, protocolId: ByteArray?): ByteArray {
            val payload = ByteArray(39 + (protocolId?.size ?: 0))
            java.nio.ByteBuffer.wrap(payload).putLong(24, timestamp)
            payload[36] = 1 // content length
            payload[37] = 0x41
            if (protocolId != null) {
                payload[38] = 1
                protocolId.copyInto(payload, 39)
            }
            return actionFrame(0x05, payload)
        }

        val observed = mutableListOf<Long>()
        val frames = listOf(notify(createdMs, id), notify(receivedUs, null))
        for (frame in frames) {
            dispatchIncomingActions(frame, FakeRadioController(), { msg ->
                observed.add(msg.timestamp)
            }, { _, _ -> error("NotifyUi must not emit receipt action") })
        }
        // BASELINE DEFECT: the incoming decoder forwards both units unchanged.
        assertEquals(listOf(createdMs, receivedUs), observed)
        println("P00-T05 BASELINE_JVM_TIMESTAMP v1=${observed[0]} legacy=${observed[1]}")
    }
}
