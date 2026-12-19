package com.rezvani.mesh.radio

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.rezvani.mesh.BuildConfig
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.utils.DiagLogger
import java.io.IOException
import java.net.InetAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PeerSnapshot(
    val nodeIdHex: String,
    val rssi: Int?,
    val connected: Boolean,
    val transports: Set<String> = emptySet()
)

class RadioControllerImpl(private val context: Context) : RadioController {

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter = bluetoothManager?.adapter
    private var bleScanner: BluetoothLeScanner? = runCatching { bluetoothAdapter?.bluetoothLeScanner }.getOrNull()
    private var bleAdvertiser: BluetoothLeAdvertiser? = runCatching { bluetoothAdapter?.bluetoothLeAdvertiser }.getOrNull()
    private var gattServer: BluetoothGattServer? = null
    private var gattServerStartAttempted = false

    private val bleGattMap = ConcurrentHashMap<String, BluetoothGatt>()
    private val bleSenderMap = ConcurrentHashMap<String, BlePacketSender>()
    private val negotiatedMtuByMac = ConcurrentHashMap<String, Int>()
    private val gattReassembler = BleReassembler()
    private val cachedRssiMap = ConcurrentHashMap<String, Int>()
    private val nodeIdToMac = ConcurrentHashMap<String, String>()

    // Serializes connection setup, pending admission, sender publication and teardown.
    private val bleLinkLock = Any()
    private val bleLinkHandler = Handler(Looper.getMainLooper())
    private var bleDestroyed = false
    private val pendingPacketsByMac = mutableMapOf<String, BleWriteQueue>()
    // Bounded discovery reconnect cooldown; both directions need client write links.
    private val bleConnectAttempts = LinkedHashMap<String, Long>()

    private val isScanning = AtomicBoolean(false)
    private val scanHandler = Handler(Looper.getMainLooper())

    private val isAdvertising = AtomicBoolean(false)
    // All discovery scheduling is serialized on the main looper.
    private var pendingAdvertiseData: ByteArray? = null
    private var activeAdvData: ByteArray? = null
    private var activeAdvTier = -1
    private var activeAdvCallback: AdvertiseCallback? = null
    private var nextAdvAttempt = 0L
    private var nextScanAttempt = 0L
    private var activeScanTier = -1
    private var scanRequested = false
    private var requestedScanTier = 2
    @Volatile private var discoveryDestroyed = false
    private var scanTier = -1
    private var advertiseTier = -1
    @Volatile private var allowWifiDiscovery = false
    private val scanReconcile = Runnable { reconcileScan() }
    private val advReconcile = Runnable { reconcileAdvertising() }

    private var ownNodeId: ByteArray? = null

    private val rxTotal = AtomicLong(0)
    private val rxLoopback = AtomicLong(0)
    private val rxPeer = AtomicLong(0)
    private val rxScanAll = AtomicLong(0)
    private val txStarts = AtomicLong(0)

    private val rawLogLimit = AtomicLong(5)

    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (discoveryDestroyed) return
            reconcileScan()
            reconcileAdvertising()
            DiagLogger.ble(
                "heartbeat",
                "scan" to isScanning.get().toString(),
                "adv" to isAdvertising.get().toString(),
                "rx" to rxTotal.get().toString(),
                "self" to rxLoopback.get().toString(),
                "peer" to rxPeer.get().toString(),
                "all" to rxScanAll.get().toString(),
                "tx" to txStarts.get().toString()
            )
            // GAP 6+7: push unique peer count (nodeIdToMac.size, not raw rxPeer)
            // and best RSSI to the StateFlows the UI observes.
            val uniquePeers = (nodeIdToMac.keys + wifiLinks.keys).toSet().size
            MeshServiceConnection.nodeCount.value = uniquePeers
            val bestRssi = cachedRssiMap.values.maxOrNull()
            MeshServiceConnection.signalStrength.value = bestRssi?.let { "$it dBm" } ?: "--"
            if (wifiRequested && !wifiDestroyed.get()) {
                refreshWifiConnectionInfo()
                if (allowWifiDiscovery && wifiGroupOwnerAddress == null) startWifiDirectDiscovery()
            }
            heartbeatHandler.postDelayed(this, 10_000L)
        }
    }

    private val wifiP2pManager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var wifiP2pChannel: WifiP2pManager.Channel? = null
    private var wifiDirectReceiver: BroadcastReceiver? = null

    private val wifiServerLock = Any()
    private val wifiDestroyed = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val wifiLinks = ConcurrentHashMap<String, WifiMeshLink>()
    private val wifiSockets = mutableSetOf<Socket>()
    private val wifiWatchdog = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
    }
    private var wifiGroup: Triple<InetAddress, InetAddress, Boolean>? = null
    private var wifiGeneration = 0L
    @Volatile private var transportBattery = 100
    @Volatile private var transportCharging = false
    private val wifiAccepted = AtomicLong()
    private val bleAccepted = AtomicLong()
    private val admissionRejected = AtomicLong()

    fun updateTransportBattery(percent: Int, charging: Boolean) {
        transportBattery = percent.coerceIn(0, 100)
        transportCharging = charging
    }
    private val serverThread = AtomicReference<Thread>()

    private val radioService: RezvanRadioService? =
        if (context is RezvanRadioService) context else null

    private val MESH_SERVICE_UUID = UUID.fromString("0000a1b2-0000-1000-8000-00805f9b34fb")
    private val MESH_CHARACTERISTIC_WRITE_UUID = UUID.fromString("0000a1b3-0000-1000-8000-00805f9b34fb")
    private val MESH_CHARACTERISTIC_NOTIFY_UUID = UUID.fromString("0000a1b4-0000-1000-8000-00805f9b34fb")

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED || discoveryDestroyed) return
            val state = runCatching { bluetoothAdapter?.state }.getOrNull() ?: return
            when (state) {
                BluetoothAdapter.STATE_ON -> {
                    bleScanner = runCatching { bluetoothAdapter?.bluetoothLeScanner }.getOrNull()
                    bleAdvertiser = runCatching { bluetoothAdapter?.bluetoothLeAdvertiser }.getOrNull()
                    gattServerStartAttempted = false
                    reconcileScan()
                    reconcileAdvertising()
                }
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    scanHandler.removeCallbacks(scanReconcile)
                    scanHandler.removeCallbacks(advReconcile)
                    endRadioScan()
                    endAdvertising()
                    synchronized(bleLinkLock) {
                        bleGattMap.keys.toList().forEach { disconnectPeer(it) }
                        pendingPacketsByMac.clear()
                        bleConnectAttempts.clear()
                    }
                    runCatching { gattServer?.close() }
                    gattServer = null
                    gattServerStartAttempted = false
                    gattReassembler.clear()
                    bleScanner = null
                    bleAdvertiser = null
                }
            }
        }
    }

    fun setOwnNodeId(nodeId: ByteArray) {
        if (nodeId.size != NODE_ID_LEN) {
            DiagLogger.ble("setOwnNodeId WRONG LENGTH: got ${nodeId.size}, expected $NODE_ID_LEN")
            return
        }
        ownNodeId = nodeId.copyOf()
        DiagLogger.ble("ownNodeId set", "prefix" to nodeId.take(4).joinToString("") { "%02x".format(it) })
    }

    fun isCurrentlyAdvertising(): Boolean = isAdvertising.get()
    fun isCurrentlyScanning(): Boolean = isScanning.get()

    fun snapshotCounters(): Map<String, Long> = mapOf(
        "rx_total" to rxTotal.get(), "rx_loopback" to rxLoopback.get(),
        "rx_peer" to rxPeer.get(), "tx_starts" to txStarts.get(),
        "scanning" to (if (isScanning.get()) 1L else 0L),
        "advertising" to (if (isAdvertising.get()) 1L else 0L),
        "wifi_ready" to wifiLinks.values.count { it.isReady }.toLong(),
        "wifi_handshake_ms_max" to (wifiLinks.values.mapNotNull { it.setupMillis }.maxOrNull() ?: 0L),
        "wifi_local_write_bps_max" to (wifiLinks.values.mapNotNull { it.throughput }.maxOrNull() ?: 0L),
        "wifi_admitted" to wifiAccepted.get(),
        "ble_admitted" to bleAccepted.get(),
        "transport_rejected" to admissionRejected.get()
    )

    /** A UI-safe view of observed peers. Bluetooth MAC addresses stay inside
     * the transport layer; the UI receives only an abbreviated mesh identity,
     * latest RSSI, and whether a GATT sender is ready. */
    fun snapshotPeers(): List<PeerSnapshot> = (nodeIdToMac.keys + wifiLinks.keys).toSet()
        .map { nodeId ->
            val mac = nodeIdToMac[nodeId]
            PeerSnapshot(
                nodeIdHex = nodeId,
                rssi = mac?.let { cachedRssiMap[it] },
                connected = wifiLinks[nodeId]?.isReady == true ||
                    (mac != null && bleSenderMap.containsKey(mac)),
                transports = buildSet {
                    if (wifiLinks[nodeId]?.isReady == true) add("Wi-Fi Direct")
                    if (mac != null && bleSenderMap.containsKey(mac)) add("BLE")
                }
            )
        }.sortedBy { it.nodeIdHex }

    init {
        DiagLogger.ble(
            "RadioController init",
            "adapter" to (bluetoothAdapter != null).toString(),
            "scanner" to (bleScanner != null).toString(),
            "advertiser" to (bleAdvertiser != null).toString(),
            "wifiP2p" to (wifiP2pManager != null).toString()
        )
        if (wifiP2pManager != null) {
            ensureWifiChannel()
            setupWifiDirectReceiver()
        }
        startHeartbeat()
        context.registerReceiver(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        // GATT server is deferred to startBleScan or tick – avoids Samsung null-parameter crash
    }

    /** Android coarse scan modes avoid repeatedly registering tiny scan windows.
     * The requested interval/window is translated to a conservative mode, not
     * reported as a measured controller duty cycle. */
    override fun startBleScan(intervalMs: Long, windowMs: Long) {
        if (discoveryDestroyed) return
        scanHandler.post {
            if (discoveryDestroyed) return@post
            scanRequested = true
            requestedScanTier = when {
                intervalMs <= 0 || windowMs >= intervalMs -> 2
                windowMs <= 0 || intervalMs >= 10_000 -> 0
                else -> 1
            }
            reconcileScan()
        }
    }

    fun applyPowerPolicy(state: Int) {
        if (discoveryDestroyed) return
        scanHandler.post {
            if (discoveryDestroyed) return@post
            scanTier = MeshPowerPolicy.scanTier(state)
            advertiseTier = MeshPowerPolicy.advertiseTier(state)
            scanRequested = true
            val wasWifiAllowed = allowWifiDiscovery
            allowWifiDiscovery = MeshPowerPolicy.wifiDiscovery(state)
            if (!allowWifiDiscovery && wasWifiAllowed) {
                // Stop discovering new groups; leave authenticated active links intact.
                runCatching { wifiP2pChannel?.let { wifiP2pManager?.stopPeerDiscovery(it, null) } }
            } else if (allowWifiDiscovery && !wasWifiAllowed && wifiRequested) {
                startWifiDirectDiscovery()
            }
            if (advertiseTier < 0) pendingAdvertiseData = null
            reconcileScan()
            reconcileAdvertising()
        }
    }

    private fun reconcileScan() {
        scanHandler.removeCallbacks(scanReconcile)
        val tier = minOf(scanTier, requestedScanTier)
        if (discoveryDestroyed || !scanRequested || tier < 0 ||
            !hasScanPermission() || !hasConnectPermission() ||
            !runCatching { bluetoothAdapter?.isEnabled == true }.getOrDefault(false)) {
            endRadioScan()
            return
        }
        if (isScanning.get() && activeScanTier == tier) return
        if (isScanning.get()) endRadioScan()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextScanAttempt) {
            scanHandler.postDelayed(scanReconcile, nextScanAttempt - now)
            return
        }
        // At most one new registration per 15s, including failure/reconfiguration.
        nextScanAttempt = now + 15_000L
        bleScanner = runCatching { bluetoothAdapter?.bluetoothLeScanner }.getOrNull()
        if (gattServer == null) startGattServerIfPermitted()
        val scanner = bleScanner
        if (scanner == null) {
            scanHandler.postDelayed(scanReconcile, 30_000L)
            return
        }
        val mode = when (tier) {
            2 -> ScanSettings.SCAN_MODE_LOW_LATENCY
            1 -> ScanSettings.SCAN_MODE_BALANCED
            else -> ScanSettings.SCAN_MODE_LOW_POWER
        }
        try {
            val settings = ScanSettings.Builder().setScanMode(mode).setReportDelay(0).build()
            // Match the mesh manufacturer ID, regardless of beacon payload.
            val filter = ScanFilter.Builder().setManufacturerData(MANUFACTURER_ID, byteArrayOf()).build()
            scanner.startScan(listOf(filter), settings, scanCallback)
            activeScanTier = tier
            isScanning.set(true)
        } catch (failure: RuntimeException) {
            isScanning.set(false)
            activeScanTier = -1
            nextScanAttempt = now + 30_000L
            scanHandler.postDelayed(scanReconcile, 30_000L)
            DiagLogger.err("BLE", "Scan registration unavailable", failure)
        }
    }

    private fun endRadioScan() {
        if (isScanning.getAndSet(false)) runCatching { bleScanner?.stopScan(scanCallback) }
        activeScanTier = -1
    }

    override fun stopBleScan() {
        scanHandler.post {
            scanRequested = false
            scanHandler.removeCallbacks(scanReconcile)
            endRadioScan()
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (discoveryDestroyed || !isScanning.get()) return
            rxScanAll.incrementAndGet()

            val scanRecord = result.scanRecord ?: return

            // Log only the first few raw advertisements for diagnostic purposes
            if (rawLogLimit.get() > 0) {
                val mfrData = scanRecord.getManufacturerSpecificData()
                val ids = mutableListOf<Int>()
                if (mfrData != null) {
                    for (i in 0 until mfrData.size()) {
                        ids.add(mfrData.keyAt(i))
                    }
                }
                DiagLogger.ble("raw_scan",
                    "addr" to result.device.address.takeLast(5),
                    "rssi" to result.rssi.toString(),
                    "mfr_ids" to ids.joinToString(","))
                rawLogLimit.decrementAndGet()
            }

            val manufacturerData = scanRecord.getManufacturerSpecificData(MANUFACTURER_ID) ?: return
            if (manufacturerData.size < 24) return  // AdvBeaconExt is 24 bytes

            rxTotal.incrementAndGet()

            val isSelf = ownNodeId?.let { own ->
                var match = true
                for (i in 0 until NODE_ID_LEN) {
                    if (manufacturerData[NODE_ID_OFFSET + i] != own[i]) { match = false; break }
                }
                match
            } ?: false

            if (isSelf) {
                rxLoopback.incrementAndGet()
                if (BuildConfig.DEBUG_LOOPBACK) {
                    DiagLogger.ble("LOOPBACK rx",
                        "rssi" to result.rssi.toString(),
                        "size" to manufacturerData.size.toString())
                    radioService?.onPacketReceived(manufacturerData, result.rssi)
                }
                return
            }

            rxPeer.incrementAndGet()
            DiagLogger.ble("BLE rx peer",
                "rssi" to result.rssi.toString(),
                "size" to manufacturerData.size.toString())
            cachedRssiMap[result.device.address] = result.rssi

            val nodeIdHex = manufacturerData.copyOfRange(NODE_ID_OFFSET, NODE_ID_OFFSET + NODE_ID_LEN)
                .joinToString("") { "%02x".format(it) }
            nodeIdToMac[nodeIdHex] = result.device.address

            // GAP 5: push immediately on discovery (don't wait 10s for heartbeat)
            MeshServiceConnection.nodeCount.value = (nodeIdToMac.keys + wifiLinks.keys).toSet().size
            val bestRssi = cachedRssiMap.values.maxOrNull() ?: result.rssi
            MeshServiceConnection.signalStrength.value = "$bestRssi dBm"

            radioService?.onPacketReceived(manufacturerData, result.rssi)


            // GATT writes are directional. Both peers need a client sender
            // for key announcements, direct traffic and return receipts.
            // Re-observation after a disconnect can reopen the link.
            ensureBleSender(nodeIdHex)

        }

        override fun onScanFailed(errorCode: Int) {
            scanHandler.post {
                if (discoveryDestroyed || !scanRequested || !isScanning.get()) return@post
                endRadioScan()
                nextScanAttempt = android.os.SystemClock.elapsedRealtime() + 30_000L
                scanHandler.removeCallbacks(scanReconcile)
                scanHandler.postDelayed(scanReconcile, 30_000L)
                DiagLogger.ble("BLE scan failed; bounded retry code=$errorCode")
            }
        }
    }

    override fun startBleAdvertising(adData: ByteArray, intervalMs: Int) {
        if (discoveryDestroyed || adData.size != 24) return
        val copy = adData.copyOf()
        scanHandler.post {
            if (discoveryDestroyed || advertiseTier < 0) return@post
            pendingAdvertiseData = copy
            reconcileAdvertising()
        }
    }

    private fun reconcileAdvertising() {
        scanHandler.removeCallbacks(advReconcile)
        val payload = pendingAdvertiseData
        if (discoveryDestroyed || advertiseTier < 0 || payload == null ||
            !hasAdvertisePermission() || !hasConnectPermission() ||
            !runCatching { bluetoothAdapter?.isEnabled == true }.getOrDefault(false)) {
            endAdvertising()
            return
        }
        if (activeAdvCallback != null && activeAdvTier == advertiseTier &&
            activeAdvData?.contentEquals(payload) == true) return
        // Immediately downgrade/stop the old mode rather than retaining it during backoff.
        if (activeAdvCallback != null && activeAdvTier != advertiseTier) endAdvertising()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextAdvAttempt) {
            scanHandler.postDelayed(advReconcile, nextAdvAttempt - now)
            return
        }
        endAdvertising()
        nextAdvAttempt = now + 5_000L
        bleAdvertiser = runCatching { bluetoothAdapter?.bluetoothLeAdvertiser }.getOrNull()
        val advertiser = bleAdvertiser
        if (advertiser == null) {
            nextAdvAttempt = now + 30_000L
            scanHandler.postDelayed(advReconcile, 30_000L)
            return
        }
        val tier = advertiseTier
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                scanHandler.post {
                    if (activeAdvCallback !== this || discoveryDestroyed) {
                        runCatching { advertiser.stopAdvertising(this) }
                        return@post
                    }
                    isAdvertising.set(true)
                    txStarts.incrementAndGet()
                }
            }
            override fun onStartFailure(errorCode: Int) {
                scanHandler.post {
                    if (activeAdvCallback !== this || discoveryDestroyed) return@post
                    endAdvertising()
                    nextAdvAttempt = android.os.SystemClock.elapsedRealtime() + 30_000L
                    scanHandler.removeCallbacks(advReconcile)
                    scanHandler.postDelayed(advReconcile, 30_000L)
                    DiagLogger.ble("BLE advertising failed; bounded retry code=$errorCode")
                }
            }
        }
        activeAdvCallback = callback
        activeAdvData = payload
        activeAdvTier = tier
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(when (tier) {
                2 -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                1 -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
                else -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            })
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false)
            .addManufacturerData(MANUFACTURER_ID, payload).build()
        try {
            advertiser.startAdvertising(settings, data, callback)
        } catch (failure: RuntimeException) {
            endAdvertising()
            nextAdvAttempt = now + 30_000L
            scanHandler.postDelayed(advReconcile, 30_000L)
            DiagLogger.err("BLE", "Advertising registration unavailable", failure)
        }
    }

    private fun endAdvertising() {
        val callback = activeAdvCallback
        activeAdvCallback = null
        activeAdvTier = -1
        activeAdvData = null
        isAdvertising.set(false)
        if (callback != null) runCatching { bleAdvertiser?.stopAdvertising(callback) }
    }

    override fun stopBleAdvertising() {
        scanHandler.post {
            pendingAdvertiseData = null
            scanHandler.removeCallbacks(advReconcile)
            endAdvertising()
        }
    }

    private fun startGattServerIfPermitted() {
        if (!hasScanPermission()) {
            DiagLogger.ble("GATT server start deferred: BLUETOOTH_SCAN permission missing")
            return
        }
        gattServerStartAttempted = true
        startGattServer()
    }

    private fun startGattServer() {
        try {
            gattServer?.close()
        } catch (_: Throwable) {}
        try {
            gattServer = bluetoothManager?.openGattServer(
                context.applicationContext,
                gattServerCallback
            )
            val service = BluetoothGattService(MESH_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val writeChar = BluetoothGattCharacteristic(
                MESH_CHARACTERISTIC_WRITE_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            service.addCharacteristic(writeChar)
            val notifyChar = BluetoothGattCharacteristic(
                MESH_CHARACTERISTIC_NOTIFY_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            service.addCharacteristic(notifyChar)
            gattServer?.addService(service)
            DiagLogger.ble("GATT server started")
        } catch (e: SecurityException) {
            DiagLogger.err("BLE", "GATT server start failed: permission missing", e)
        } catch (e: IllegalArgumentException) {
            DiagLogger.err("BLE", "GATT server start failed: ${e.message} — will retry when Bluetooth restarts", e)
        } catch (e: Exception) {
            DiagLogger.err("BLE", "GATT server start failed: ${e.message}", e)
        }
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) hasLocationPermission()
        else ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

    private fun hasAdvertisePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gattReassembler.clearPeer(device.address)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            val result = if (characteristic.uuid == MESH_CHARACTERISTIC_WRITE_UUID &&
                !preparedWrite && offset == 0) {
                gattReassembler.accept(device.address, value)
            } else {
                BleReassembler.Result(false)
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId,
                    if (result.accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    0, null)
            }
            result.packet?.let {
                radioService?.onPacketReceived(it, cachedRssiMap[device.address] ?: -100)
            }
        }
    }

    /** Starts a bounded reconnect if needed; true only once the write sender is ready. */
    internal fun ensureBleSender(nodeIdHex: String): Boolean = synchronized(bleLinkLock) {
        val mac = nodeIdToMac[nodeIdHex] ?: return@synchronized false
        if (bleDestroyed) return@synchronized false
        if (bleSenderMap.containsKey(mac)) return@synchronized true
        if (bleGattMap.containsKey(mac)) return@synchronized false
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = bleConnectAttempts[mac]
        if (previous != null && now - previous < 15_000L) return@synchronized false
        bleConnectAttempts.remove(mac)
        if (bleConnectAttempts.size >= 128) {
            bleConnectAttempts.keys.firstOrNull()?.let { bleConnectAttempts.remove(it) }
        }
        bleConnectAttempts[mac] = now
        connectToPeer(mac)
        false
    }

    override fun connectToPeer(peerMacAddress: String): Boolean = synchronized(bleLinkLock) {
        if (bleDestroyed || !hasConnectPermission()) return@synchronized false
        if (bleGattMap.containsKey(peerMacAddress)) return@synchronized true
        if (bleGattMap.size >= MAX_BLE_CLIENT_LINKS) return@synchronized false
        val gatt = try {
            val device = bluetoothAdapter?.getRemoteDevice(peerMacAddress) ?: return@synchronized false
            device.connectGatt(context, false, gattClientCallback)
        } catch (e: Exception) {
            Log.w(TAG, "GATT connection could not start", e)
            return@synchronized false
        } ?: return@synchronized false
        bleGattMap[peerMacAddress] = gatt
        // Bound pending lifetime even if an OEM never calls back for discovery.
        bleLinkHandler.postDelayed({
            synchronized(bleLinkLock) {
                if (bleGattMap[peerMacAddress] === gatt && !bleSenderMap.containsKey(peerMacAddress)) {
                    disconnectPeer(peerMacAddress)
                }
            }
        }, BLE_CONNECT_TIMEOUT_MS)
        true
    }

    override fun sendBlePacket(peerMacAddress: String, data: ByteArray): Boolean {
        val sender = bleSenderMap[peerMacAddress]
        if (sender == null) {
            DiagLogger.ble("sendBlePacket: no sender for $peerMacAddress, queuing after connect")
            return false
        }
        DiagLogger.ble("GATT write tx", "peer" to peerMacAddress.takeLast(5), "len" to data.size.toString())
        return sender.send(data)
    }

    override fun getMacForNodeId(nodeIdHex: String): String? = nodeIdToMac[nodeIdHex]

    internal fun ensureTransportReady(nodeIdHex: String): Boolean =
        wifiLinks[nodeIdHex]?.isReady == true || ensureBleSender(nodeIdHex)

    internal fun disconnectWifiNode(peer: ByteArray) {
        val hex = peer.joinToString("") { "%02x".format(it) }
        wifiLinks.remove(hex)?.close()
    }

    override fun sendToNodeId(nodeIdHex: String, data: ByteArray): SendResult {
        val wifi = wifiLinks[nodeIdHex]
        val mac = nodeIdToMac[nodeIdHex]
        val ble = mac?.let { bleSenderMap[it] }
        val candidates = buildList {
            val own = ownNodeId
            // A Wi-Fi link admits only packets attributable to this immediate hop.
            if (wifi != null && own != null && data.size >= 34 && data.copyOfRange(3, 11).contentEquals(own)) add(LinkCapacity(LinkKind.WIFI, wifi.isReady,
                WifiMeshLink.MAX_PACKET, wifi.queuedBytes, bytesPerSecond = wifi.throughput))
            if (mac != null && ble != null) add(LinkCapacity(LinkKind.BLE, true,
                BleFragmenter.maxPacketBytes(negotiatedMtuByMac[mac] ?: 23),
                ble.queuedBytes(), cachedRssiMap[mac]))
        }
        for (link in AdaptiveTransportPolicy.order(data.size, transportBattery, transportCharging, candidates)) {
            val accepted = when (link) {
                LinkKind.WIFI -> wifi?.offer(data) == true
                LinkKind.BLE -> ble?.send(data) == true
            }
            if (accepted) {
                if (link == LinkKind.WIFI) wifiAccepted.incrementAndGet() else bleAccepted.incrementAndGet()
                return SendResult.Queued(peerCount = 1)
            }
        }
        // Try BLE connection admission only if no ready BLE sender existed.
        // Never repeat an accepted packet on another local link.
        val result = if (ble == null && mac != null) sendToBleNode(nodeIdHex, data)
            else if (candidates.isEmpty()) SendResult.NoReachablePeer
            else SendResult.Failed("No transport admitted the packet")
        if (result is SendResult.Queued) bleAccepted.incrementAndGet() else admissionRejected.incrementAndGet()
        return result
    }

    private fun sendToBleNode(nodeIdHex: String, data: ByteArray): SendResult = synchronized(bleLinkLock) {
        if (bleDestroyed) return@synchronized SendResult.Failed("Radio is closed")
        val mac = nodeIdToMac[nodeIdHex] ?: return@synchronized SendResult.NoReachablePeer
        val sender = bleSenderMap[mac]
        if (sender != null) {
            return@synchronized if (sender.send(data)) SendResult.Queued(peerCount = 1)
            else SendResult.Failed("Local radio queue rejected the packet")
        }

        // Until MTU discovery, admit conservatively against the default MTU.
        // Never evict a previously accepted packet to make room for a new one.
        if (!BleFragmenter.canFragment(data.size, 23)) {
            // Establish the link for a subsequent durable relay attempt,
            // without claiming admission until the negotiated MTU is known.
            ensureBleSender(nodeIdHex)
            return@synchronized SendResult.Failed("Packet exceeds the pre-negotiation BLE limit")
        }
        if (!connectToPeer(mac)) {
            return@synchronized SendResult.Failed("Could not open a radio connection to the peer")
        }
        val pending = pendingPacketsByMac.getOrPut(mac) { BleWriteQueue() }
        if (pending.offer(data, 23)) SendResult.Queued(peerCount = 1)
        else SendResult.Failed("Pending radio queue is full")
    }

    override fun disconnectPeer(peerMacAddress: String) {
        synchronized(bleLinkLock) {
            bleSenderMap.remove(peerMacAddress)?.close()
            pendingPacketsByMac.remove(peerMacAddress)?.clear()
            negotiatedMtuByMac.remove(peerMacAddress)
            val gatt = bleGattMap.remove(peerMacAddress)
            try { gatt?.close() } catch (e: Exception) {
                Log.w(TAG, "GATT close failed", e)
            }
        }
    }

    override fun sendBroadcastPacket(data: ByteArray): SendResult {
        val readyNodes = (wifiLinks.keys + nodeIdToMac.entries
            .filter { bleSenderMap.containsKey(it.value) }.map { it.key }).toSet()
        if (readyNodes.isEmpty()) return SendResult.NoReachablePeer
        // At most one accepted transport per logical peer. A signed relay
        // packet is never rewritten by this layer.
        val accepted = readyNodes.count { sendToNodeId(it, data) is SendResult.Queued }
        return if (accepted > 0) SendResult.Queued(peerCount = accepted)
        else SendResult.Failed("Local transport queues rejected the broadcast")
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (gatt == null) return
            synchronized(bleLinkLock) {
                val addr = gatt.device.address
                if (bleGattMap[addr] !== gatt) return
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnectPeer(addr)
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    negotiatedMtuByMac[addr] = 23
                    try {
                        if (!gatt.requestMtu(517) && !gatt.discoverServices()) disconnectPeer(addr)
                    } catch (e: Exception) {
                        disconnectPeer(addr)
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            if (gatt == null) return
            synchronized(bleLinkLock) {
                val addr = gatt.device.address
                if (bleGattMap[addr] !== gatt || bleSenderMap.containsKey(addr)) return
                negotiatedMtuByMac[addr] = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
                try {
                    if (!gatt.discoverServices()) disconnectPeer(addr)
                } catch (e: Exception) {
                    disconnectPeer(addr)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt == null) return
            synchronized(bleLinkLock) {
                val addr = gatt.device.address
                if (bleGattMap[addr] !== gatt || bleSenderMap.containsKey(addr)) return
                val writeChar = if (status == BluetoothGatt.GATT_SUCCESS)
                    gatt.getService(MESH_SERVICE_UUID)?.getCharacteristic(MESH_CHARACTERISTIC_WRITE_UUID)
                else null
                if (writeChar == null || (writeChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                    disconnectPeer(addr)
                    return
                }
                val sender = BlePacketSender(gatt, negotiatedMtuByMac[addr] ?: 23) {
                    // Post cleanup so sender ownership never acquires the controller lock.
                    bleLinkHandler.post {
                        synchronized(bleLinkLock) {
                            if (bleGattMap[addr] === gatt) disconnectPeer(addr)
                        }
                    }
                }
                // Transfer under the same lock as producers; publish only after
                // the older pending packets have been admitted in FIFO order.
                val pending = pendingPacketsByMac.remove(addr)
                while (true) {
                    val packet = pending?.poll() ?: break
                    if (!sender.send(packet)) {
                        sender.close()
                        disconnectPeer(addr)
                        return
                    }
                }
                bleSenderMap[addr] = sender
                sender.setCharacteristic(writeChar)
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            if (gatt == null) return
            bleSenderMap[gatt.device.address]?.onWriteComplete(gatt, characteristic, status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    override fun isWifiDirectSupported() = wifiP2pManager != null &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    private fun ensureWifiChannel(): WifiP2pManager.Channel? {
        if (wifiDestroyed.get() || !isWifiDirectSupported()) return null
        wifiP2pChannel?.let { return it }
        wifiP2pChannel = runCatching {
            wifiP2pManager?.initialize(context, Looper.getMainLooper()) {
                wifiP2pChannel = null
                wifiRegistered = false
                wifiRequestAdded = false
                wifiRegistering = false
                wifiRefreshPending = false
                wifiGroupOwnerAddress = null
                stopWifiServer()
            }
        }.getOrNull()
        return wifiP2pChannel
    }

    @Volatile private var wifiRequested = false
    @Volatile private var wifiGroupOwnerAddress: String? = null
    private var wifiRegistered = false
    private var wifiRegistering = false
    private var wifiRequestAdded = false
    private var wifiLastDiscovery = -30_000L
    private var wifiLastConnect = -60_000L
    private var wifiRefreshPending = false
    @Volatile private var groupRequestedByService = false

    private fun wifiListener(ok: () -> Unit = {}, failed: () -> Unit = {}) =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() = ok()
            override fun onFailure(reason: Int) = failed()
        }

    override fun startWifiDirectDiscovery() {
        if (wifiDestroyed.get()) return
        wifiRequested = true
        heartbeatHandler.post {
            val manager = wifiP2pManager ?: return@post
            if (wifiDestroyed.get() || !wifiRequested || !allowWifiDiscovery || !hasWifiDirectPermission()) return@post
            val channel = ensureWifiChannel() ?: return@post
            if (wifiRegistering) return@post
            try {
                if (!wifiRegistered) {
                    wifiRegistering = true
                    manager.setDnsSdResponseListeners(channel, { instance, _, device ->
                        if (instance == WIFI_SERVICE_NAME && wifiRequested && allowWifiDiscovery &&
                            wifiGroupOwnerAddress == null && !wifiDestroyed.get()) {
                            connectWifiDirect(device.deviceAddress)
                        }
                    }, { _, _, _ -> })
                    manager.addLocalService(channel,
                        WifiP2pDnsSdServiceInfo.newInstance(WIFI_SERVICE_NAME, WIFI_SERVICE_TYPE,
                            mapOf("version" to "1")), wifiListener(ok = {
                            wifiRegistering = false
                            wifiRegistered = true
                            if (wifiRequested) startWifiDirectDiscovery()
                        }, failed = { wifiRegistering = false }))
                    return@post
                }
                if (!wifiRequestAdded) {
                    wifiRegistering = true
                    manager.addServiceRequest(channel, WifiP2pDnsSdServiceRequest.newInstance(WIFI_SERVICE_TYPE),
                        wifiListener(ok = {
                            wifiRegistering = false
                            wifiRequestAdded = true
                            if (wifiRequested) startWifiDirectDiscovery()
                        }, failed = { wifiRegistering = false }))
                    return@post
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - wifiLastDiscovery < 30_000L || wifiGroupOwnerAddress != null) return@post
                if (transportBattery <= 10 && !transportCharging) return@post
                wifiLastDiscovery = now
                manager.discoverServices(channel, wifiListener(failed = {
                    DiagLogger.ble("WiFi service discovery unavailable; BLE remains active")
                }))
            } catch (_: Exception) {
                wifiRegistering = false
            }
        }
    }

    override fun stopWifiDirectDiscovery() {
        wifiRequested = false
        heartbeatHandler.post {
            val manager = wifiP2pManager ?: return@post
            val channel = wifiP2pChannel ?: return@post
            runCatching { manager.stopPeerDiscovery(channel, null) }
            runCatching { manager.clearServiceRequests(channel, null) }
            runCatching { manager.clearLocalServices(channel, null) }
            wifiRegistered = false
            wifiRequestAdded = false
            wifiRegistering = false
        }
    }

    override fun connectWifiDirect(peerMacAddress: String): Boolean {
        val manager = wifiP2pManager ?: return false
        val channel = wifiP2pChannel ?: return false
        if (!wifiRequested || !allowWifiDiscovery || !hasWifiDirectPermission() || wifiDestroyed.get() ||
            wifiGroupOwnerAddress != null || transportBattery <= 10 && !transportCharging) return false
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(wifiServerLock) {
            if (now - wifiLastConnect < 60_000L) return false
            wifiLastConnect = now
        }
        return try {
            manager.connect(channel, WifiP2pConfig().apply { deviceAddress = peerMacAddress },
                wifiListener(ok = { groupRequestedByService = true }, failed = { DiagLogger.ble("WiFi group connection refused") }))
            true
        } catch (_: Exception) { false }
    }

    // Legacy address-specific JNI actions cannot create arbitrary TCP
    // connections. Only an authenticated in-group link may admit a packet.
    override fun sendWifiPacket(peerIpAddress: String, port: Int, data: ByteArray): Boolean {
        if (port != WIFI_PORT) return false
        return wifiLinks.values.firstOrNull {
            it.isReady && it.socket.inetAddress.hostAddress == peerIpAddress
        }?.offer(data) == true
    }

    override fun sendWifiPacket(ip: Int, port: Int, data: ByteArray): Boolean =
        sendWifiPacket((3 downTo 0).joinToString(".") { ((ip ushr (it * 8)) and 255).toString() }, port, data)

    override fun disconnectWifiDirect(peerIpAddress: String) {
        wifiLinks.values.filter { it.socket.inetAddress.hostAddress == peerIpAddress }.forEach { it.close() }
    }

    private fun setupWifiDirectReceiver() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshWifiConnectionInfo()
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                            wifiRegistered = false
                            wifiRequestAdded = false
                            wifiGroupOwnerAddress = null
                            stopWifiServer()
                        } else if (wifiRequested) startWifiDirectDiscovery()
                    }
                }
            }
        }
        wifiDirectReceiver = receiver
        context.registerReceiver(receiver, filter)
    }

    private fun refreshWifiConnectionInfo() {
        val manager = wifiP2pManager ?: return
        val channel = wifiP2pChannel ?: return
        if (!wifiRequested || !hasWifiDirectPermission() || wifiDestroyed.get()) {
            wifiGroupOwnerAddress = null
            stopWifiServer()
            return
        }
        if (wifiRefreshPending) return
        wifiRefreshPending = true
        try {
            manager.requestConnectionInfo(channel) { info ->
                if (wifiDestroyed.get() || !wifiRequested) {
                    wifiRefreshPending = false
                    return@requestConnectionInfo
                }
                val owner = info?.groupOwnerAddress
                if (info == null || !info.groupFormed || owner == null) {
                    wifiRefreshPending = false
                    wifiGroupOwnerAddress = null
                    stopWifiServer()
                    return@requestConnectionInfo
                }
                try {
                    manager.requestGroupInfo(channel) { group ->
                        wifiRefreshPending = false
                        if (wifiDestroyed.get() || !wifiRequested) return@requestGroupInfo
                        val local = runCatching {
                            val iface = NetworkInterface.getByName(group?.`interface` ?: return@runCatching null)
                                ?: return@runCatching null
                            iface.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()
                        }.getOrNull()
                        if (local == null || (info.isGroupOwner && local != owner)) {
                            wifiGroupOwnerAddress = null
                            stopWifiServer()
                            return@requestGroupInfo
                        }
                        wifiGroupOwnerAddress = owner.hostAddress
                        configureWifiGroup(local, owner, info.isGroupOwner)
                    }
                } catch (_: Exception) {
                    wifiRefreshPending = false
                    stopWifiServer()
                }
            }
        } catch (_: Exception) {
            wifiRefreshPending = false
            wifiGroupOwnerAddress = null
            stopWifiServer()
        }
    }

    private fun hasWifiDirectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else hasLocationPermission()

    private fun configureWifiGroup(local: InetAddress, owner: InetAddress, isOwner: Boolean) {
        synchronized(wifiServerLock) {
            if (wifiDestroyed.get()) return
            val group = Triple(local, owner, isOwner)
            if (wifiGroup != group) {
                stopWifiServer()
                wifiGroup = group
            }
            val generation = wifiGeneration
            if (isOwner) {
                if (serverSocket?.isClosed == false) return
                val server = try {
                    ServerSocket().apply {
                        try {
                            reuseAddress = true
                            bind(InetSocketAddress(local, WIFI_PORT), MAX_WIFI_CLIENTS)
                        } catch (e: IOException) {
                            close()
                            throw e
                        }
                    }
                } catch (_: IOException) { return }
                serverSocket = server
                val thread = Thread {
                    while (!server.isClosed) {
                        val socket = try { server.accept() } catch (_: IOException) { break }
                        synchronized(wifiServerLock) {
                            if (serverSocket !== server || wifiSockets.size >= MAX_WIFI_CLIENTS ||
                                wifiDestroyed.get()) {
                                runCatching { socket.close() }
                            } else {
                                wifiSockets.add(socket)
                                startWifiLink(socket, false, generation)
                            }
                        }
                    }
                    synchronized(wifiServerLock) {
                        if (serverSocket === server) {
                            runCatching { server.close() }
                            serverSocket = null
                        }
                    }
                }
                thread.isDaemon = true
                serverThread.set(thread)
                thread.start()
            } else if (wifiSockets.isEmpty() && (transportBattery > 10 || transportCharging)) {
                val socket = Socket()
                wifiSockets.add(socket)
                Thread {
                    try {
                        socket.bind(InetSocketAddress(local, 0))
                        socket.connect(InetSocketAddress(owner, WIFI_PORT), 5_000)
                        synchronized(wifiServerLock) {
                            if (generation == wifiGeneration && !wifiDestroyed.get() && wifiSockets.contains(socket)) {
                                startWifiLink(socket, true, generation)
                            } else socket.close()
                        }
                    } catch (_: Exception) {
                        synchronized(wifiServerLock) { wifiSockets.remove(socket) }
                        runCatching { socket.close() }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
    }

    private fun startWifiLink(socket: Socket, client: Boolean, generation: Long) {
        val service = radioService
        if (service == null) {
            wifiSockets.remove(socket)
            runCatching { socket.close() }
            return
        }
        val link = WifiMeshLink(socket, client, wifiWatchdog,
            proof = service::wifiLinkProof, verify = service::verifyWifiLink,
            onReady = { candidate, node -> synchronized(wifiServerLock) {
                if (wifiDestroyed.get() || generation != wifiGeneration ||
                    !wifiSockets.contains(socket) || wifiLinks[node]?.isReady == true) false
                else {
                    wifiLinks[node] = candidate
                    true
                }
            } },
            // Wi-Fi has no BLE RSSI; -75 is an internal conservative route
            // metric placeholder, never shown as a measured radio sample.
            onPacket = { frame -> service.onPacketReceived(frame, -75) },
            onClosed = { candidate -> synchronized(wifiServerLock) {
                candidate.nodeHex?.let { wifiLinks.remove(it, candidate) }
                wifiSockets.remove(socket)
            } })
        try { link.start() } catch (_: Exception) {
            wifiSockets.remove(socket)
            link.close()
        }
    }

    private fun stopWifiServer() {
        synchronized(wifiServerLock) {
            wifiGeneration++
            wifiGroup = null
            val server = serverSocket
            serverSocket = null
            serverThread.getAndSet(null)?.interrupt()
            runCatching { server?.close() }
            wifiLinks.values.forEach { it.close() }
            wifiLinks.clear()
            wifiSockets.forEach { runCatching { it.close() } }
            wifiSockets.clear()
        }
    }

    override fun getCurrentRssi(peerMacAddress: String): Int {
        // Bug fix: this was hardcoded to always return Int.MIN_VALUE, even
        // though the real, live RSSI cache (`cachedRssiMap`, populated in
        // scanCallback.onScanResult above) already exists in this same
        // class. Nothing calls this method today (confirmed: it's declared
        // on the RadioController interface but has no callers anywhere in
        // the app), so this was a landmine for any future caller rather
        // than an active bug -- but a public method silently ignoring the
        // working data sitting right next to it is exactly the kind of
        // thing that causes a confusing regression later. Int.MIN_VALUE is
        // kept as the not-found fallback (same sentinel the old code always
        // returned), now only for a MAC we've genuinely never heard from.
        return cachedRssiMap[peerMacAddress] ?: Int.MIN_VALUE
    }
    override fun setBleTxPower(dbm: Int) {}
    override fun setWifiTxPower(dbm: Int) {}

    private fun startHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        heartbeatHandler.postDelayed(heartbeatRunnable, 10_000L)
    }

    private fun stopHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
    }

    override fun onDestroy() {
        discoveryDestroyed = true
        wifiDestroyed.set(true)
        stopHeartbeat()
        scanHandler.removeCallbacksAndMessages(null)
        scanRequested = false
        pendingAdvertiseData = null
        endRadioScan()
        endAdvertising()
        synchronized(bleLinkLock) {
            bleDestroyed = true
            bleLinkHandler.removeCallbacksAndMessages(null)
            bleGattMap.keys.toList().forEach { disconnectPeer(it) }
            pendingPacketsByMac.clear()
            bleConnectAttempts.clear()
        }
        runCatching { gattServer?.close() }
        gattReassembler.clear()
        try { context.unregisterReceiver(btStateReceiver) } catch (_: Throwable) {}
        try { wifiDirectReceiver?.let { context.unregisterReceiver(it) } } catch (_: Throwable) {}
        stopWifiServer()
        if (groupRequestedByService) {
            runCatching { wifiP2pChannel?.let { wifiP2pManager?.cancelConnect(it, null) } }
            runCatching { wifiP2pChannel?.let { wifiP2pManager?.removeGroup(it, null) } }
        }
        wifiWatchdog.shutdownNow()
        wifiRequested = false
        runCatching { wifiP2pChannel?.let { wifiP2pManager?.clearLocalServices(it, null) } }
        runCatching { wifiP2pChannel?.let { wifiP2pManager?.clearServiceRequests(it, null) } }
        try { wifiP2pChannel?.let { wifiP2pManager?.stopPeerDiscovery(it, null) } } catch (_: Throwable) {}
        DiagLogger.ble("RadioController destroyed")
    }

    companion object {
        private const val TAG = "RadioControllerImpl"
        private const val MANUFACTURER_ID = 0xFFFF
        private const val NODE_ID_OFFSET = 2
        private const val NODE_ID_LEN = 8
        private val BLE_SERVICE_UUID = ParcelUuid(UUID.fromString("0000a1b2-0000-1000-8000-00805f9b34fb"))
        const val WIFI_PORT = 4237

        private const val WIFI_SERVICE_NAME = "RezvanMesh-v1"
        private const val WIFI_SERVICE_TYPE = "_rezvanmesh._tcp"
        private const val MAX_WIFI_CLIENTS = 8
        private const val MAX_BLE_CLIENT_LINKS = 32
        private const val BLE_CONNECT_TIMEOUT_MS = 30_000L
    }
}
