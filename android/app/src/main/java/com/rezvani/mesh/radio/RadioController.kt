// android/app/src/main/java/com/rezvani/mesh/radio/RadioController.kt

package com.rezvani.mesh.radio

interface RadioController {
    fun startBleScan(intervalMs: Long, windowMs: Long)
    fun stopBleScan()
    fun startBleAdvertising(adData: ByteArray, intervalMs: Int)
    fun stopBleAdvertising()
    fun connectToPeer(peerMacAddress: String): Boolean
    fun sendBlePacket(peerMacAddress: String, data: ByteArray): Boolean
    fun disconnectPeer(peerMacAddress: String)

    /** Queue a logical packet for each reachable peer using one admitted link.
     * Queued confirms local admission only, not remote delivery. */
    fun sendBroadcastPacket(data: ByteArray): SendResult

    fun isWifiDirectSupported(): Boolean
    fun startWifiDirectDiscovery()
    fun stopWifiDirectDiscovery()
    fun connectWifiDirect(peerMacAddress: String): Boolean
    fun sendWifiPacket(peerIpAddress: String, port: Int, data: ByteArray): Boolean
    fun sendWifiPacket(ip: Int, port: Int, data: ByteArray): Boolean
    fun disconnectWifiDirect(peerIpAddress: String)
    fun getCurrentRssi(peerMacAddress: String): Int
    fun setBleTxPower(dbm: Int)
    fun setWifiTxPower(dbm: Int)
    fun onDestroy()

    /** Resolve a mesh NodeId to a known BLE address; this is only a link hint. */
    fun getMacForNodeId(nodeIdHex: String): String?

    /** Admit a packet for the logical next-hop NodeId, independently of radio.
     * Never treat local admission as remote delivery or custody. */
    fun sendToNodeId(nodeIdHex: String, data: ByteArray): SendResult
}
