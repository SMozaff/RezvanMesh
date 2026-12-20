// android/app/src/main/java/com/rezvani/mesh/radio/RezvanRadioService.kt

package com.rezvani.mesh.radio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.data.AppDatabase
import com.rezvani.mesh.data.DbKeyProvider
import com.rezvani.mesh.data.entities.MessageStatus
import com.rezvani.mesh.data.repositories.DirectMedia
import com.rezvani.mesh.data.repositories.MessageRepository
import com.rezvani.mesh.data.repositories.ProtocolMessageId
import com.rezvani.mesh.data.repositories.DeliveryRetryPolicy
import com.rezvani.mesh.data.entities.VoiceBroadcastLogEntity
import com.rezvani.mesh.rust.DecryptedMessage
import com.rezvani.mesh.ui.components.PowerState
import java.io.File
import com.rezvani.mesh.backup.IdentityBackupHelper
import com.rezvani.mesh.utils.DiagLogger
import com.rezvani.mesh.radio.failureMessage
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

class RezvanRadioService : Service() {

    companion object {
        /**
         * Decode the packed big-endian `u32` list returned by
         * `MeshCore.nativeGetChannelKeyIds`.
         *
         * Throws on a payload whose length is not a whole number of ids: that
         * would mean the JNI boundary and this decoder disagree about the
         * format, which is a bug worth surfacing rather than silently
         * truncating (a truncated list would make us miss a channel that needs
         * revoking).
         */
        @Throws(IllegalArgumentException::class)
        fun decodeChannelKeyIds(packed: ByteArray?): Set<Int> {
            if (packed == null) return emptySet()
            require(packed.size % BYTES_PER_CHANNEL_ID == 0) {
                "packed channel key id list must be a multiple of " +
                    "$BYTES_PER_CHANNEL_ID bytes, got ${packed.size}"
            }
            val ids = LinkedHashSet<Int>(packed.size / BYTES_PER_CHANNEL_ID)
            var offset = 0
            while (offset < packed.size) {
                var value = 0
                for (i in 0 until BYTES_PER_CHANNEL_ID) {
                    value = (value shl 8) or (packed[offset + i].toInt() and 0xFF)
                }
                ids.add(value)
                offset += BYTES_PER_CHANNEL_ID
            }
            return ids
        }

        /**
         * Channels the engine still holds a key for that the database says we
         * are no longer in.
         *
         * This is the revoke half of reconciliation, extracted as a pure
         * function because it is the easy half to get wrong and the half with
         * no other test coverage.
         */
        fun channelsToRevoke(engineIds: Set<Int>, authoritativeIds: Set<Int>): List<Int> =
            engineIds.filter { it !in authoritativeIds }.sorted()

        private const val BYTES_PER_CHANNEL_ID = 4

        const val CHANNEL_ID = "rezvan_mesh"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.rezvani.mesh.STOP_SERVICE"
        const val SERVICE_PREFS = "rezvan_service"
        const val KEY_USER_STOPPED = "user_stopped"
        private const val SEED_RETRY_DELAY_MS = 500L
        private const val SEED_MAX_RETRIES = 10

        /**
         * How many 1s ticks between engine-state saves.
         *
         * State only changes when we send/receive something, and a save
         * re-encrypts the whole session blob, so this trades a bounded amount
         * of worst-case loss (messages queued in the last interval) against
         * steady-state I/O and flash writes on a device that is battery
         * powered and expected to run all day.
         */
        private const val STATE_SAVE_INTERVAL_TICKS = 30
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val powerLock = Any()
    private var lastWakeAt = -MeshPowerPolicy.WAKE_COOLDOWN_MS
    @Volatile private var currentPower = MeshPowerPolicy.DEAD
    private var batteryPercent = 50
    private var charging = false
    private var emergencyUntil = 0L
    private var lastAppliedPower: Int? = null
    @Volatile private var lastThermal = -1
    @Volatile private var initialized = false
    private var notificationStatus: MeshRuntime.Status? = null

    @Volatile private var radioController: RadioControllerImpl? = null
    @Volatile private var enginePtr: Long = 0L
    @Volatile var ownNodeId: ByteArray? = null
        private set
    @Volatile private var meshConnection: MeshServiceConnection? = null

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var tickJob: Job? = null
    private var deliveryJob: Job? = null
    private val backgroundConnection by lazy { MeshServiceConnection(applicationContext) }
    private val deliveryRepo by lazy { MessageRepository(applicationContext, DbKeyProvider.getOrCreateKey(applicationContext)) }
    private var isDestroyed = AtomicBoolean(false)
    @Volatile private var foregroundStarted = false

    private fun userStopped(): Boolean = getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE)
        .getBoolean(KEY_USER_STOPPED, false)

    override fun onCreate() {
        super.onCreate()
        MeshRuntime.report(MeshRuntime.State.STARTING, "Initializing secure mesh")
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        createNotificationChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
            foregroundStarted = true
        } catch (failure: RuntimeException) {
            DiagLogger.err("SERVICE", "Foreground start unavailable", failure)
            failStart("Android refused foreground service start")
            return
        }

        if (userStopped()) {
            MeshRuntime.report(MeshRuntime.State.STOPPED, "Stopped by user")
            stopSelf()
            return
        }
        val access = MeshRuntime.inspect(this)
        if (!access.unlocked || !access.anyPermission) {
            failStart("Unlock device and grant a supported transport permission")
            return
        }
        try {
            radioController = RadioControllerImpl(this).also { it.applyMemoryPressure(memoryPressure) }
        } catch (failure: RuntimeException) {
            DiagLogger.err("SERVICE", "Radio controller initialization unavailable", failure)
            failStart("Radio initialization unavailable")
            return
        }
        DiagLogger.ble("Controllers built")
        val scanOk = checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val advOk = checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        DiagLogger.ble("Permissions scan=$scanOk adv=$advOk sdk=${Build.VERSION.SDK_INT}")
        // No scanning or advertising until secure engine initialization commits.

        loadIdentityAndInitEngine()
        startPeriodicTick()
        startDeliveryWorker()
        DiagLogger.ble("onCreate COMPLETE")
    }

    private fun failStart(reason: String) {
        initialized = false
        foregroundStarted = false
        if (userStopped()) MeshRuntime.report(MeshRuntime.State.STOPPED, "Stopped by user")
        else MeshRuntime.report(MeshRuntime.State.FAILED, reason)
        stopSelf()
    }

    private fun updateRuntimeStatus() {
        if (!initialized || isDestroyed.get()) return
        val access = MeshRuntime.inspect(this)
        val next = when {
            !access.anyPermission -> MeshRuntime.Status(MeshRuntime.State.PAUSED, "Transport permissions unavailable")
            currentPower == MeshPowerPolicy.DEAD || lastThermal >= 3 -> MeshRuntime.Status(MeshRuntime.State.PAUSED, "Critical power or thermal policy")
            !access.anyRadio -> MeshRuntime.Status(MeshRuntime.State.PAUSED, "Bluetooth and Wi-Fi unavailable")
            else -> MeshRuntime.Status(MeshRuntime.State.READY, "Secure engine ready; peer delivery not guaranteed")
        }
        MeshRuntime.report(next.state, next.detail)
        if (notificationStatus != next) {
            notificationStatus = next
            runCatching { notificationManager.notify(NOTIFICATION_ID, buildNotification()) }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Rezvan Mesh",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Mesh networking service" }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, RezvanRadioService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, Intent(this, com.rezvani.mesh.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Rezvan Mesh")
            .setContentText(MeshRuntime.status.value.detail)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .build()
    }

    /** A short, non-renewing lease only for actual delivery work; no idle hold. */
    private fun acquireDeliveryWakeLock(): Unit = synchronized(powerLock) {
        if (isDestroyed.get() || !MeshPowerPolicy.mayWakeForDelivery(currentPower)) return@synchronized
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWakeAt < MeshPowerPolicy.WAKE_COOLDOWN_MS) return@synchronized
        lastWakeAt = now
        runCatching {
            val lock = wakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "RezvanMesh::Delivery"
            ).apply { setReferenceCounted(false) }.also { wakeLock = it }
            if (!lock.isHeld) lock.acquire(MeshPowerPolicy.WAKE_TIMEOUT_MS)
        }.onFailure { DiagLogger.err("SERVICE", "Delivery wake lease unavailable", it) }
        Unit
    }

    private fun releaseDeliveryWakeLock() = synchronized(powerLock) {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        Unit
    }

    private fun loadIdentityAndInitEngine() {
        serviceScope.launch {
            var retries = 0
            while (retries < SEED_MAX_RETRIES && !isDestroyed.get()) {
                try {
                    val seed = IdentityBackupHelper.loadSeed(this@RezvanRadioService)
                    if (seed != null) {
                        try {
                            withContext(Dispatchers.IO) { AppDatabase.checkStorage(applicationContext) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            DiagLogger.err("SERVICE", "Database unavailable; mesh delivery paused")
                            failStart("Encrypted database unavailable; recovery required")
                            return@launch
                        }
                        DiagLogger.ble("Service seed bytes: ${seed.size}")
                        initMeshEngine(seed)
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: com.rezvani.mesh.backup.IdentityStorageException) {
                    // Secure storage is unavailable on this device -- retrying won't
                    // help. Log and stop; MainActivity's blocking error screen is the
                    // user-facing signal for this, not the background service.
                    DiagLogger.err("SERVICE", "Identity storage unavailable", e)
                    failStart("Identity storage unavailable; open app for recovery")
                    return@launch
                } catch (e: Exception) {
                    DiagLogger.err("SERVICE", "Error loading identity: ${e.message}", e)
                }
                retries++
                DiagLogger.ble("Seed not ready, retry $retries/$SEED_MAX_RETRIES")
                delay(SEED_RETRY_DELAY_MS)
            }
            DiagLogger.ble("Seed loading failed after $SEED_MAX_RETRIES retries")
            failStart("Identity is not available; open app to initialize or restore")
        }
    }

    /**
     * Initialise the native engine and then restore channel membership.
     *
     * Suspend because [restoreChannelKeys] awaits the database. Called from
     * [loadIdentityAndInitEngine]'s coroutine, so this adds no scheduling cost.
     */
    private suspend fun initMeshEngine(seed: ByteArray) {
        if (enginePtr != 0L) return
        try {
            val guard = getSharedPreferences("rezvan_delivery_guard", Context.MODE_PRIVATE)
            val statePath = java.io.File(filesDir, "mesh_engine_state.bin")
            if (!statePath.isFile &&
                (guard.getBoolean("native_state_initialized", false) ||
                    withContext(Dispatchers.IO) { deliveryRepo.hasReliableHistory() })) {
                DiagLogger.err("SERVICE", "Native state is missing after initialization; recovery required")
                failStart("Native state recovery required")
                return
            }
            val initializedPtr = com.rezvani.mesh.MeshCore.tryNativeInit(seed, filesDir.absolutePath)
            if (initializedPtr == null || initializedPtr == 0L) {
                DiagLogger.err(
                    "SERVICE",
                    "Mesh engine unavailable: native JNI symbols are missing or the library failed to load"
                )
                MeshServiceConnection.meshCorePtr.value = 0L
                failStart("Native engine unavailable")
                return
            }
            // No packet processing or UI handle publication until the initial
            // authenticated state is durable and its existence is recorded.
            val committed = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        com.rezvani.mesh.MeshCore.nativeSaveState(initializedPtr, filesDir.absolutePath, seed) &&
                            guard.edit().putBoolean("native_state_initialized", true).commit()
                    }.getOrDefault(false)
                }
            } catch (e: CancellationException) {
                com.rezvani.mesh.MeshCore.nativeDestroy(initializedPtr)
                throw e
            }
            if (!committed || isDestroyed.get()) {
                com.rezvani.mesh.MeshCore.nativeDestroy(initializedPtr)
                DiagLogger.err("SERVICE", "Native state initialization checkpoint failed")
                failStart("Secure state checkpoint failed")
                return
            }
            // Publish ownership on main, serialized against onDestroy. An
            // unpublished native handle must be destroyed even on cancellation.
            var published = false
            try {
                withContext(Dispatchers.Main) {
                    if (isDestroyed.get()) return@withContext
                    val nodeId = com.rezvani.mesh.MeshCore.nativeGetNodeId(initializedPtr)
                    if (nodeId == null || nodeId.size != 8) {
                        failStart("Native identity unavailable")
                        return@withContext
                    }
                    com.rezvani.mesh.MeshCore.nativeAdvanceElapsed(initializedPtr, android.os.SystemClock.elapsedRealtime())
                    enginePtr = initializedPtr
                    published = true
                    ownNodeId = nodeId
                    MeshServiceConnection.ownNodeId.value = nodeId.copyOf()
                    radioController?.setOwnNodeId(nodeId)
                    MeshServiceConnection.meshCorePtr.value = initializedPtr
                    val batteryIntent = registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    batteryIntent?.let { batteryReceiver.onReceive(this@RezvanRadioService, it) }
                    getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
                        .registerOnSharedPreferenceChangeListener(prefsListener)
                    applyPowerOverride()
                    radioController?.startWifiDirectDiscovery()
                    initialized = true
                    MeshServiceConnection.onServiceConnected(this@RezvanRadioService)
                    updateRuntimeStatus()
                }
            } finally {
                if (!published) com.rezvani.mesh.MeshCore.nativeDestroy(initializedPtr)
            }
            if (!published) return

            // Channel keys are restored last: it is the only part of start-up
            // that needs the database, and doing it after the engine is live
            // means the radio is already usable if it fails.
            restoreChannelKeys()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Engine init failed", e)
            failStart("Secure engine initialization failed")
        }
    }

    /**
     * Make the engine's channel membership match the database exactly.
     *
     * The database is authoritative, and the engine holds a *second* copy -- in
     * memory for the process lifetime, and in the encrypted engine-state file
     * which is rewritten on every periodic save. So reconciliation has to run in
     * **both** directions, and the revoke direction is the one that is easy to
     * forget:
     *
     *  * install — a channel the database has a key for must be in the engine,
     *    even if the engine-state file predates the database write.
     *  * revoke — a channel the engine holds but the database does **not** is
     *    one the user has left (leaving clears the row *and* the key), and must
     *    be dropped from the engine.
     *
     * Installing alone leaves the bug this fixes: the engine would keep
     * decrypting a channel the user had left, and the next state save would
     * write that key straight back into the state file, so the revocation would
     * never take effect -- not even after a restart.
     *
     * Failures are logged and swallowed: a database problem must not stop the
     * radio from starting, since BLE and direct messages do not depend on any
     * of this. If the read fails we do **not** guess, and skip reconciliation
     * entirely rather than risk revoking channels the user is still in.
     */
    private suspend fun restoreChannelKeys() {
        val ptr = enginePtr
        if (ptr == 0L) return
        try {
            val ctx = applicationContext
            val passphrase = com.rezvani.mesh.data.DbKeyProvider.getOrCreateKey(ctx)
            val repo = com.rezvani.mesh.data.repositories.ChannelRepository(ctx, passphrase)
            val keyed = repo.getChannelsWithKeys()
            val authoritativeIds = keyed.map { it.first }.toSet()

            val engineIds = runCatching {
                decodeChannelKeyIds(com.rezvani.mesh.MeshCore.nativeGetChannelKeyIds(ptr))
            }.getOrElse { error ->
                DiagLogger.err("SERVICE", "Could not read engine channel key ids: ${error.message}")
                return
            }

            var installed = 0
            for ((channelId, key) in keyed) {
                if (com.rezvani.mesh.MeshCore.nativeSetChannelKey(ptr, channelId, key)) {
                    installed++
                } else {
                    DiagLogger.err("SERVICE", "Could not install sender key for channel $channelId")
                }
            }

            val stale = channelsToRevoke(engineIds, authoritativeIds)
            var revoked = 0
            for (channelId in stale) {
                if (com.rezvani.mesh.MeshCore.nativeRemoveChannelKey(ptr, channelId)) {
                    revoked++
                    DiagLogger.ble("Revoked stale sender key for channel $channelId")
                }
            }

            DiagLogger.ble(
                "Channel keys reconciled: installed=$installed/${keyed.size} revoked=$revoked/${stale.size}"
            )

            // If anything was revoked, the state file still holds those keys.
            // Persist immediately rather than waiting for the next periodic
            // save, so a crash in between cannot resurrect them.
            if (revoked > 0) saveEngineState()
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Channel key reconciliation failed: ${e.message}", e)
        }
    }

    /**
     * Revoke our membership of a channel in the engine.
     *
     * The database half of leaving happens in `ChannelRepository`; this is the
     * other half, and it is the one that actually stops message decryption.
     */
    fun removeChannelKey(channelId: Int): Boolean {
        val ptr = enginePtr
        if (ptr == 0L) return false
        return com.rezvani.mesh.MeshCore.nativeRemoveChannelKey(ptr, channelId)
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (enginePtr == 0L || i == null || isDestroyed.get()) return
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val pct = (level * 100L / scale).toInt().coerceIn(0, 100)
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            synchronized(powerLock) {
                batteryPercent = pct
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                com.rezvani.mesh.MeshCore.nativeUpdateBattery(enginePtr, pct, charging)
                radioController?.updateTransportBattery(pct, charging)
                MeshServiceConnection.batteryLevel.value = pct
                MeshServiceConnection.isCharging.value = charging
            }
            applyPowerOverride()
        }
    }

    private fun applyPowerOverride(): Unit = synchronized(powerLock) {
        val ptr = enginePtr
        if (ptr == 0L || isDestroyed.get()) return@synchronized
        val ov = getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
            .getString("power_override", null)
        val requested = ov?.let { runCatching { PowerState.valueOf(it).ordinal }.getOrNull() }
        val thermal = if (Build.VERSION.SDK_INT >= 29) powerManager.currentThermalStatus else 0
        val effective = MeshPowerPolicy.effective(batteryPercent, charging, requested,
            powerManager.isPowerSaveMode, powerManager.isDeviceIdleMode, thermal,
            android.os.SystemClock.elapsedRealtime() < emergencyUntil)
        if (effective == lastAppliedPower && thermal == lastThermal) return@synchronized
        com.rezvani.mesh.MeshCore.nativeSetPowerOverride(ptr, effective)
        lastAppliedPower = effective
        lastThermal = thermal
        currentPower = effective
        radioController?.applyPowerPolicy(effective, thermal)
        if (!MeshPowerPolicy.mayWakeForDelivery(effective)) releaseDeliveryWakeLock()
        DiagLogger.ble("Effective radio power state=$effective")
    }

    private fun beginEmergencyLease(): Unit = synchronized(powerLock) {
        if (android.os.SystemClock.elapsedRealtime() >= emergencyUntil) {
            emergencyUntil = android.os.SystemClock.elapsedRealtime() + MeshPowerPolicy.EMERGENCY_LEASE_MS
            applyPowerOverride()
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "power_override") {
            if (getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
                    .getString("power_override", null) == "EMERGENCY") beginEmergencyLease()
            else synchronized(powerLock) { emergencyUntil = 0L }
            applyPowerOverride()
        }
    }

    private val pressurePolicy = MemoryPressurePolicy()
    private val memoryLock = Any()
    @Volatile private var memoryPressure = MemoryPressure.NORMAL
    @Volatile private var lastTrimLevel = -1
    @Volatile private var pendingDirect = -1
    private val pressureChanges = java.util.concurrent.atomic.AtomicLong()
    private val ingressBudget = IngressBudget()

    private fun refreshMemoryPressure(hint: MemoryPressure? = null) = synchronized(memoryLock) {
        if (isDestroyed.get()) return@synchronized
        val now = android.os.SystemClock.elapsedRealtime()
        if (hint != null) pressurePolicy.hint(hint, now)
        val runtime = Runtime.getRuntime()
        val next = pressurePolicy.evaluate(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory(), now)
        if (next != memoryPressure) {
            memoryPressure = next
            pressureChanges.incrementAndGet()
            ingressBudget.setPressure(next)
            radioController?.applyMemoryPressure(next)
            DiagLogger.setRingLimit(when (next) {
                MemoryPressure.NORMAL -> 2000
                MemoryPressure.CONSTRAINED -> 500
                MemoryPressure.CRITICAL -> 100
            })
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        lastTrimLevel = level
        // UI_HIDDEN alone is not a memory-pressure signal.
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL until ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                refreshMemoryPressure(MemoryPressure.CRITICAL)
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW until ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                refreshMemoryPressure(MemoryPressure.CONSTRAINED)
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        refreshMemoryPressure(MemoryPressure.CRITICAL)
    }

    private fun startPeriodicTick() {
        tickJob = serviceScope.launch {
            var ticksSinceSave = 0
            var nextMemorySample = 0L
            while (isActive && !isDestroyed.get()) {
                delay(1000L)
                if (enginePtr == 0L) continue
                try {
                    applyPowerOverride()
                    val elapsed = android.os.SystemClock.elapsedRealtime()
                    if (elapsed >= nextMemorySample) {
                        nextMemorySample = elapsed + 5_000L
                        refreshMemoryPressure()
                    }
                    withContext(Dispatchers.Main) { updateRuntimeStatus() }
                    val result = withContext(Dispatchers.IO) {
                        com.rezvani.mesh.MeshCore.nativeTickElapsed(enginePtr, android.os.SystemClock.elapsedRealtime())
                    }
                    if (result != null) {
                        radioController?.let { ActionDispatcher.dispatch(result, it) }
                    }

                    // Relay retries have their own bounded batch. Persist the
                    // updated retry counters and signing sequence before radio dispatch.
                    val regularAllowed = (radioController?.deliveryBatchLimit() ?: 0) > 0
                    if (!regularAllowed) congestionDeferred.incrementAndGet()
                    val blocked = radioController?.congestedNextHops() ?: ByteArray(0)
                    val relayResult = withContext(Dispatchers.IO) {
                        com.rezvani.mesh.MeshCore.nativeDrainRelayQueueWithBackpressure(enginePtr, regularAllowed, blocked)
                    }
                    if (relayResult != null && withContext(Dispatchers.IO) { saveEngineState() }) {
                        radioController?.let { ActionDispatcher.dispatch(relayResult, it) }
                    }

                    reconcileRoomJournal()

                    // Persist session state on a slow cadence, and always
                    // before doing anything that can end this service. Android
                    // gives no reliable "about to be killed" signal, so a save
                    // that only happened in onDestroy would lose everything
                    // exactly when it mattered most.
                    if (++ticksSinceSave >= STATE_SAVE_INTERVAL_TICKS) {
                        ticksSinceSave = 0
                        saveEngineState()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiagLogger.err("SERVICE", "Tick error: ${e.message}", e)
                }
            }
        }
    }

    /**
     * Single service-owned outbox pump. Claim before network work so process
     * death cannot orphan a row in an in-flight state. Recreate ciphertext on
     * every attempt, keeping protocol identity and creation time immutable.
     */
    private fun startDeliveryWorker() {
        deliveryJob = serviceScope.launch(Dispatchers.IO) {
            var ownerSeen: String? = null
            var lastClamp = 0L
            var lastRetention = 0L
            var nextCountSample = 0L
            while (isActive && !isDestroyed.get()) {
                try {
                    val owner = ownNodeId?.joinToString("") { "%02x".format(it) }
                    if (enginePtr != 0L && owner != null && MessageRepository.isNodeId(owner)) {
                        val now = System.currentTimeMillis()
                        val elapsed = android.os.SystemClock.elapsedRealtime()
                        if (ownerSeen != owner || elapsed >= nextCountSample) {
                            pendingDirect = deliveryRepo.pendingDirectCount(owner)
                            nextCountSample = elapsed + 10_000L
                        }
                        if (ownerSeen != owner || now < lastClamp || now - lastClamp >= 60_000L) {
                            deliveryRepo.clampDirectDue(owner, now + 300_000L)
                            ownerSeen = owner
                            lastClamp = now
                        }
                        deliveryRepo.expireDirect(owner, now)
                        if (now < lastRetention || now - lastRetention >= 3_600_000L) {
                            lastRetention = now
                            if (getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
                                    .getBoolean("auto_expire_incomplete_media", false)) {
                                deliveryRepo.cleanupExpiredIncompleteTransfers(now - 30L * 24 * 60 * 60 * 1000)
                            }
                        }
                        if (currentPower == MeshPowerPolicy.DEAD || radioController?.canAttemptDelivery() != true) {
                            delay(1000L)
                            continue
                        }
                        val batch = radioController?.deliveryBatchLimit() ?: 0
                        if (batch == 0) {
                            congestionDeferred.incrementAndGet()
                            delay(1000L)
                            continue
                        }
                        for (row in deliveryRepo.dueDirect(owner, now, batch)) {
                            ensureActive()
                            if (isDestroyed.get() || currentPower == MeshPowerPolicy.DEAD || radioController?.canAttemptDelivery() != true ||
                                ownNodeId?.joinToString("") { "%02x".format(it) } != owner) break
                            if (radioController?.deliveryBatchLimit() == 0) {
                                congestionDeferred.incrementAndGet()
                                break
                            }
                            val candidatePeer = row.recipientNodeId.orEmpty()
                            if (MessageRepository.isNodeId(candidatePeer) && candidatePeer != owner) {
                                val candidate = ByteArray(8) { candidatePeer.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                                val ptr = enginePtr
                                if (ptr != 0L) {
                                    com.rezvani.mesh.MeshCore.nativeAdvanceElapsed(ptr, android.os.SystemClock.elapsedRealtime())
                                    val hop = com.rezvani.mesh.MeshCore.nativeReliableNextHop(ptr, candidate)
                                    if (hop != null && radioController?.isTargetCongested(
                                            hop.joinToString("") { "%02x".format(it) }) == true) {
                                        val deferredAt = System.currentTimeMillis()
                                        if (deliveryRepo.deferDirect(row, owner, deferredAt, deferredAt + 3_000L))
                                            congestionDeferred.incrementAndGet()
                                        continue
                                    }
                                }
                            }
                            val attemptAt = System.currentTimeMillis()
                            val backoff = DeliveryRetryPolicy.backoffMs(row.deliveryAttempts)
                            val attempt = deliveryRepo.claimDirect(row, owner, attemptAt, attemptAt + backoff) ?: continue
                            val peer = row.recipientNodeId.orEmpty()
                            val messageId = ProtocolMessageId.toBytes(row.protocolMessageId.orEmpty())
                            val body = DirectMedia.toWire(row.type, row.content)
                            if (!MessageRepository.isNodeId(peer) || peer == owner || messageId == null ||
                                body == null || row.timestamp <= 0) {
                                deliveryRepo.finishDirectAttempt(row.id, owner, attempt, MessageStatus.FAILED)
                                continue
                            }
                            val recipient = ByteArray(8) { peer.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                            if (!deliveryRepo.isDirectClaimActive(row.id, owner, attempt)) continue
                            acquireDeliveryWakeLock()
                            val result = sendMessage(recipient, messageId, row.timestamp, row.type, body) {
                                deliveryRepo.isDirectClaimActive(row.id, owner, attempt)
                            }
                            if (result is SendResult.Queued) {
                                deliveryRepo.finishDirectAttempt(row.id, owner, attempt, MessageStatus.LOCAL_TRANSPORT_ACCEPTED)
                            }
                            // Every transient failure stays eligible at the persisted
                            // next deadline. No path here can write REMOTE_RECEIVED.
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiagLogger.err("SERVICE", "Durable delivery worker failed", e)
                } catch (e: UnsatisfiedLinkError) {
                    // A stale bundled JNI library must not send a legacy packet
                    // in place of a reliable message; keep the rows queued.
                    DiagLogger.err("SERVICE", "Reliable message JNI unavailable", e)
                }
                delay(1000L)
            }
        }
    }

    /**
     * A native event is peeked, checkpointed, committed to Room, then
     * removed and checkpointed. Process death at either boundary replays
     * the same stable ID through Room's idempotent transactions.
     */
    private suspend fun reconcileRoomJournal() {
        val ptr = enginePtr
        if (ptr == 0L || isDestroyed.get()) return
        val result = withContext(Dispatchers.IO) {
            com.rezvani.mesh.MeshCore.nativePeekRoomEvent(ptr)
        } ?: return
        if (!withContext(Dispatchers.IO) { saveEngineState() }) return
        val connection = meshConnection ?: backgroundConnection
        dispatchIncomingActions(
            result,
            null,
            onMessage = { msg ->
                val id = msg.protocolMessageId
                if (id != null) {
                    if ((msg.messageType.toInt() and 0xFF) == 4) {
                        handleVoiceBroadcast(msg, id)
                    } else {
                        val receipt = connection.commitJournaledDirect(msg)
                        confirmRoomEvent(ptr, false, msg.senderId, id, receipt != null)
                        if (receipt != null) {
                            if (!receipt.emergency) sendReceivedAcknowledgement(receipt.originalSender, receipt.protocolMessageId)
                        } else {
                            DiagLogger.ble("Reliable inbound event rejected by Room; no receipt sent")
                        }
                    }
                }
            },
            onAck = { id, peer ->
                val owner = ownNodeId?.copyOf()
                if (owner != null) {
                    val accepted = connection.onMessageAcknowledged(id, peer, owner)
                    confirmRoomEvent(ptr, true, peer, id, accepted)
                }
            }
        )
    }

    /**
     * Voice broadcast journal event (message_type 4): the engine already
     * reassembled and digest-verified the audio and parked it. Persist the
     * audio file and the voice broadcast log row, then confirm the room
     * event so the engine can release the parked audio.
     */
    private suspend fun handleVoiceBroadcast(msg: DecryptedMessage, id: ByteArray) {
        val ptr = enginePtr
        if (ptr == 0L || isDestroyed.get()) return
        if (id.size != 16) {
            DiagLogger.ble("Voice broadcast id has wrong size ${id.size}")
            return
        }
        val audio = withContext(Dispatchers.IO) {
            com.rezvani.mesh.MeshCore.nativeGetVoiceBroadcast(ptr, id)
        }
        if (audio == null) {
            DiagLogger.ble("Voice broadcast audio missing for id=${id.joinToString("") { "%02x".format(it) }}")
            confirmRoomEvent(ptr, false, msg.senderId, id, false)
            return
        }
        val meta = parseVoiceBroadcastMeta(msg.content)
        if (meta == null) {
            DiagLogger.ble("Voice broadcast metadata invalid for id=${id.joinToString("") { "%02x".format(it) }}")
            confirmRoomEvent(ptr, false, msg.senderId, id, false)
            return
        }
        val hexId = id.joinToString("") { "%02x".format(it) }
        val ext = if (meta.codec == 1) "m4a" else "amr"
        val file = File(applicationContext.cacheDir, "voice_$hexId.$ext")
        file.writeBytes(audio)
        val entity = VoiceBroadcastLogEntity(
            id = hexId,
            timestamp = if (msg.timestamp > 0) msg.timestamp else System.currentTimeMillis(),
            senderNodeId = msg.senderId.joinToString("") { "%02x".format(it) },
            severity = meta.severity,
            codec = meta.codec,
            rssi = 0,
            audioFilePath = file.absolutePath,
            durationMs = meta.durationMs.toInt(),
            isIncoming = true
        )
        val db = AppDatabase.getInstance(applicationContext, DbKeyProvider.getOrCreateKey(applicationContext))
        withContext(Dispatchers.IO) { db.voiceBroadcastLogDao().insert(entity) }
        // Confirm the room event (persists engine state) before releasing
        // the parked audio, so a retry can still find the audio if confirm
        // fails mid-way.
        confirmRoomEvent(ptr, false, msg.senderId, id, true)
        withContext(Dispatchers.IO) {
            com.rezvani.mesh.MeshCore.nativeConfirmVoiceBroadcast(ptr, id)
            saveEngineState()
        }
    }

    /** Parse the 30-byte voice broadcast summary in a message content. */
    private fun parseVoiceBroadcastMeta(content: ByteArray?): VoiceBroadcastMetaContent? {
        if (content == null || content.size != 30) return null
        val severity = content[16].toInt() and 0xFF
        val codec = content[17].toInt() and 0xFF
        var total_len = 0
        for (i in 0 until 4) {
            val byte = content[18 + i].toInt() and 0xFF
            total_len = (total_len shl 8) or byte
        }
        var durationMs = 0L
        for (i in 0 until 8) {
            val byte = content[22 + i].toLong() and 0xFFL
            durationMs = (durationMs shl 8) or byte
        }
        if (total_len <= 0 || total_len > 512 * 1024) return null
        return VoiceBroadcastMetaContent(severity, codec, durationMs)
    }

    private data class VoiceBroadcastMetaContent(
        val severity: Int,
        val codec: Int,
        val durationMs: Long
    )

    private suspend fun confirmRoomEvent(ptr: Long, ack: Boolean, peer: ByteArray, id: ByteArray, accepted: Boolean) {
        if (isDestroyed.get() || enginePtr != ptr) return
        val custody = withContext(Dispatchers.IO) {
            com.rezvani.mesh.MeshCore.nativeConfirmRoomEvent(ptr, ack, peer, id, accepted)
        }
        if (withContext(Dispatchers.IO) { saveEngineState() } && custody != null && !isDestroyed.get()) {
            radioController?.let { ActionDispatcher.dispatch(custody, it) }
        }
    }

    /**
     * Writes the native engine's session state to encrypted storage.
     *
     * Direct sends and receipts require successful persistence before radio
     * dispatch; periodic and shutdown saves are best effort.
     */
    private fun saveEngineState(): Boolean {
        val ptr = enginePtr
        if (ptr == 0L) return false
        val seed = runCatching { IdentityBackupHelper.loadSeed(this) }.getOrNull()
        if (seed == null) {
            DiagLogger.err("SERVICE", "Cannot persist engine state: identity seed unavailable")
            return false
        }
        val ok = runCatching {
            com.rezvani.mesh.MeshCore.nativeAdvanceElapsed(ptr, android.os.SystemClock.elapsedRealtime())
            com.rezvani.mesh.MeshCore.nativeSaveState(ptr, filesDir.absolutePath, seed)
        }.getOrElse { e ->
            DiagLogger.err("SERVICE", "Engine state save failed: ${e.message}", e)
            return false
        }
        DiagLogger.ble("Engine state saved=$ok")
        return ok
    }

    private val ingressRejected = java.util.concurrent.atomic.AtomicLong()
    private val congestionDeferred = java.util.concurrent.atomic.AtomicLong()

    fun snapshotResourceCounters(): Map<String, Long> = mapOf(
        "ingress_rejected" to ingressRejected.get(),
        "heap_used_bytes" to (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()),
        "heap_max_bytes" to Runtime.getRuntime().maxMemory(),
        "memory_pressure" to memoryPressure.ordinal.toLong(),
        "memory_pressure_changes" to pressureChanges.get(),
        "last_trim_level" to lastTrimLevel.toLong(),
        "congestion_deferred" to congestionDeferred.get(),
        "power_state" to currentPower.toLong(),
        "thermal_status" to lastThermal.toLong()
    ) + ingressBudget.snapshot() +
        (if (pendingDirect >= 0) mapOf("room_pending_direct" to pendingDirect.toLong()) else emptyMap()) +
        (radioController?.snapshotCounters() ?: emptyMap())

    internal fun wifiLinkProof(transcript: ByteArray): ByteArray? =
        com.rezvani.mesh.MeshCore.nativeWifiLinkProof(enginePtr, transcript)

    internal fun verifyWifiLink(transcript: ByteArray, proof: ByteArray): ByteArray? =
        com.rezvani.mesh.MeshCore.nativeVerifyWifiLink(enginePtr, transcript, proof)

    fun onPacketReceived(data: ByteArray, rssi: Int) {
        if (enginePtr == 0L || isDestroyed.get() || data.size !in 1..65535 || !ingressBudget.acquire(data.size)) {
            ingressRejected.incrementAndGet()
            return
        }
        serviceScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    com.rezvani.mesh.MeshCore.nativeAdvanceElapsed(enginePtr, android.os.SystemClock.elapsedRealtime())
                    com.rezvani.mesh.MeshCore.nativeProcessIncoming(enginePtr, data, rssi, System.currentTimeMillis() * 1000)
                }
                if (result != null && !withContext(Dispatchers.IO) { saveEngineState() }) return@launch
                dispatchIncomingActions(
                    result,
                    radioController,
                    onMessage = { msg ->
                        val receipt = (meshConnection ?: backgroundConnection).addReceivedMessage(msg)
                        if (receipt != null) {
                            if (receipt.emergency) sendEmergencyReceipt(receipt.originalSender, receipt.protocolMessageId)
                            else sendReceivedAcknowledgement(receipt.originalSender, receipt.protocolMessageId)
                        }
                    },
                    onAck = { protocolMessageId, ackSender ->
                        ownNodeId?.copyOf()?.let { owner ->
                            (meshConnection ?: backgroundConnection).onMessageAcknowledged(protocolMessageId, ackSender, owner)
                        }
                    }
                )
            } catch (e: Exception) {
                DiagLogger.err("SERVICE", "Packet error: ${e.message}", e)
            }
        }.invokeOnCompletion { ingressBudget.release(data.size) }
    }

    /** Read the pinned signing key and any blocked key-change indication. */
    fun peerIdentity(peer: ByteArray): Pair<ByteArray?, Boolean> {
        val ptr = enginePtr
        if (ptr == 0L || peer.size != 8) return null to false
        return com.rezvani.mesh.MeshCore.nativePeerFingerprint(ptr, peer) to
            com.rezvani.mesh.MeshCore.nativePeerIdentityChanged(ptr, peer)
    }

    fun peerContactPin(peer: ByteArray): ByteArray? {
        val ptr = enginePtr
        if (ptr == 0L || peer.size != 8) return null
        return runCatching { com.rezvani.mesh.MeshCore.nativeContactPin(ptr, peer) }.getOrNull()
    }

    /** Native verification and durable pin precede UI verification status. */
    fun pinContactCard(card: ByteArray): Boolean {
        val ptr = enginePtr
        if (ptr == 0L || card.size != 108) return false
        return com.rezvani.mesh.MeshCore.nativePinContactCard(ptr, card) && saveEngineState()
    }

    /** Called after explicit user confirmation. A new announcement is required. */
    fun setPeerAllowed(peer: ByteArray, allowed: Boolean): Boolean {
        val ptr = enginePtr
        if (ptr == 0L || peer.size != 8) return false
        val changed = if (allowed) com.rezvani.mesh.MeshCore.nativeApprovePeer(ptr, peer)
            else com.rezvani.mesh.MeshCore.nativeRevokePeer(ptr, peer)
        if (changed && !allowed) radioController?.disconnectWifiNode(peer)
        return changed && saveEngineState()
    }

    fun setConnection(conn: MeshServiceConnection?) {
        meshConnection = conn
    }

    /**
     * Submits a direct message to the native engine and local radio queue.
     * A successful result is intentionally limited to local queue acceptance;
     * the current protocol does not prove remote delivery here.
     */
    private suspend fun sendMessage(
        recipient: ByteArray,
        protocolMessageId: ByteArray,
        createdAtMs: Long,
        kind: Int,
        plaintext: ByteArray,
        stillActive: suspend () -> Boolean
    ): SendResult {
        if (enginePtr == 0L || radioController == null) return SendResult.NotReady
        if (protocolMessageId.size != 16) return SendResult.Failed("Invalid persistent message identity")
        return try {
            val radio = radioController ?: return SendResult.NotReady
            val target = withContext(Dispatchers.IO) {
                com.rezvani.mesh.MeshCore.nativeAdvanceElapsed(enginePtr, android.os.SystemClock.elapsedRealtime())
                com.rezvani.mesh.MeshCore.nativeReliableNextHop(enginePtr, recipient)
            } ?: return SendResult.NoReachablePeer
            val targetHex = target.joinToString("") { "%02x".format(it) }
            if (!radio.ensureTransportReady(targetHex)) return SendResult.NoReachablePeer
            val result = withContext(Dispatchers.IO) {
                com.rezvani.mesh.MeshCore.nativeSendReliableMessage(
                    enginePtr, recipient, protocolMessageId, createdAtMs, kind, plaintext
                )
            } ?: return SendResult.Failed("Peer does not yet support reliable delivery or has no session")
            if (!withContext(Dispatchers.IO) { saveEngineState() }) return SendResult.Failed("Cannot persist send state")
            if (isDestroyed.get() || !stillActive()) return SendResult.NotReady
            ActionDispatcher.dispatch(result, radio)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Gate 1 send error: ${e.message}", e)
            SendResult.Failed(e.message ?: "Could not submit message to the mesh")
        }
    }

    /** Sends a receipt only after [MeshServiceConnection] reports durable inbound storage.
     *  Retries with increasing backoff so transient radio unavailability doesn't
     *  permanently block the sender from learning the message was received. */
    private suspend fun sendReceivedAcknowledgement(originalSender: ByteArray, messageId: ByteArray) {
        if (enginePtr == 0L || radioController == null || originalSender.size != 8 || messageId.size != 16) return
        val maxAttempts = 3
        repeat(maxAttempts) { attempt ->
            try {
                val result = withContext(Dispatchers.IO) {
                    com.rezvani.mesh.MeshCore.nativeBuildMessageReceivedAck(
                        enginePtr, originalSender, messageId, System.currentTimeMillis()
                    )
                } ?: return
                if (!withContext(Dispatchers.IO) { saveEngineState() } || isDestroyed.get()) return
                val radio = radioController ?: return
                val dispatch = ActionDispatcher.dispatch(result, radio)
                if (dispatch is SendResult.Queued) {
                    DiagLogger.ble("Receipt acknowledgement queued (attempt ${attempt + 1})")
                    return
                }
                DiagLogger.ble("Receipt acknowledgement attempt ${attempt + 1} not queued: ${dispatch.failureMessage()}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagLogger.err("SERVICE", "Receipt acknowledgement attempt ${attempt + 1} error: ${e.message}", e)
            }
            if (attempt < maxAttempts - 1) {
                delay(2000L * (attempt + 1))
            }
        }
        DiagLogger.ble("Receipt acknowledgement failed after $maxAttempts attempts")
    }

    private suspend fun sendEmergencyReceipt(sender: ByteArray, id: ByteArray) {
        val ptr = enginePtr
        val radio = radioController ?: return
        if (ptr == 0L) return
        val actions = withContext(Dispatchers.IO) {
            com.rezvani.mesh.MeshCore.nativeBuildEmergencyReceipt(ptr, sender, id)
        } ?: return
        if (!withContext(Dispatchers.IO) { saveEngineState() } || isDestroyed.get()) return
        ActionDispatcher.dispatch(actions, radio)
    }

    suspend fun emergencyReceiptStatus(): ByteArray? = withContext(Dispatchers.IO) {
        val ptr = enginePtr
        if (ptr == 0L || isDestroyed.get()) null
        else com.rezvani.mesh.MeshCore.nativeEmergencyReceiptStatus(ptr)
    }

    /** Submits a signed emergency broadcast to the local mesh transport. */
    suspend fun sendBroadcast(message: ByteArray): SendResult {
        if (enginePtr == 0L || radioController == null) return SendResult.NotReady
        return try {
            val result = withContext(Dispatchers.IO) {
                com.rezvani.mesh.MeshCore.nativeSendBroadcast(enginePtr, message)
            } ?: return SendResult.Failed("Emergency alert rejected or rate limit reached")
            if (!withContext(Dispatchers.IO) { saveEngineState() }) return SendResult.Failed("Could not persist emergency state")
            beginEmergencyLease()
            acquireDeliveryWakeLock()
            ActionDispatcher.dispatch(result, radioController ?: return SendResult.NotReady)
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Broadcast error: ${e.message}", e)
            SendResult.Failed(e.message ?: "Could not submit emergency alert to the mesh")
        }
    }

    /** Submits a sender-key channel message to the local mesh transport. */
    suspend fun sendChannelMessage(channelId: Int, message: ByteArray): SendResult {
        if (enginePtr == 0L || radioController == null) return SendResult.NotReady
        return try {
            val result = withContext(Dispatchers.IO) {
                com.rezvani.mesh.MeshCore.nativeSendChannelMessage(enginePtr, channelId, message)
            } ?: return SendResult.Failed("No current channel membership is available")
            if (!withContext(Dispatchers.IO) { saveEngineState() }) return SendResult.Failed("Could not persist channel state")
            ActionDispatcher.dispatch(result, radioController!!)
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Channel send error: ${e.message}", e)
            SendResult.Failed(e.message ?: "Could not submit channel message to the mesh")
        }
    }

    private val channelCommandLock = kotlinx.coroutines.sync.Mutex()

    suspend fun managedChannelCommand(op: Int, data: ByteArray = ByteArray(0)): ByteArray? {
        channelCommandLock.lock()
        try {
            val ptr = enginePtr
            if (ptr == 0L || isDestroyed.get()) return null
            return withContext(Dispatchers.IO) {
                val result = com.rezvani.mesh.MeshCore.nativeManagedChannelControl(ptr, op, data)
                // Even a refused import may have consumed an Olm ratchet key.
                if (op != 0 && !saveEngineState()) {
                    stopSelf()
                    null
                } else result
            }
        } finally {
            channelCommandLock.unlock()
        }
    }

    /** Generates and returns a new shared key for a channel we just created. */
    fun createChannelKey(channelId: Int): ByteArray? {
        if (enginePtr == 0L) return null
        return com.rezvani.mesh.MeshCore.nativeCreateChannelKey(enginePtr, channelId)
    }

    /** Stores a channel key obtained out-of-band (joining an existing channel). */
    fun setChannelKey(channelId: Int, key: ByteArray): Boolean {
        if (enginePtr == 0L) return false
        return com.rezvani.mesh.MeshCore.nativeSetChannelKey(enginePtr, channelId, key)
    }

    /**
     * Sends a voice broadcast: the native engine splits the audio into
     * signed chunk packets (protocol type 0x10) and broadcasts them to the
     * mesh. Raw recordings never enter the packet transport directly;
     * they travel inside the authenticated chunk envelopes.
     */
    suspend fun sendVoiceBroadcast(
        severity: Int,
        codec: Int,
        audio: ByteArray,
        durationMs: Long
    ): SendResult {
        if (enginePtr == 0L || radioController == null) return SendResult.NotReady
        return try {
            val result = withContext(Dispatchers.IO) {
                com.rezvani.mesh.MeshCore.nativeSendVoiceBroadcast(
                    enginePtr,
                    severity,
                    codec,
                    audio,
                    durationMs,
                    System.currentTimeMillis()
                )
            }
            if (result == null) {
                return SendResult.Failed("Voice broadcast rejected or rate limit reached")
            }
            if (!withContext(Dispatchers.IO) { saveEngineState() }) {
                return SendResult.Failed("Could not persist voice broadcast state")
            }
            ActionDispatcher.dispatch(result, radioController!!)
        } catch (e: Exception) {
            DiagLogger.err("SERVICE", "Voice broadcast send error: ${e.message}", e)
            SendResult.Failed(e.message ?: "Could not submit voice broadcast to the mesh")
        }
    }

    fun getRadioController(): RadioControllerImpl? = radioController

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            MeshRuntime.report(MeshRuntime.State.STOPPED, "Stopped by user")
            // A deliberate stop must survive sticky restart and activity recreation.
            getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_USER_STOPPED, true).commit()
        }
        if (intent?.action == ACTION_STOP || userStopped() || !foregroundStarted) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        fun getService(): RezvanRadioService = this@RezvanRadioService
    }

    override fun onDestroy() {
        // 1) Flip the destroyed flag FIRST so any coroutine that is racing to
        //    start a native call sees it and bails out.
        isDestroyed.set(true)
        initialized = false
        if (userStopped()) MeshRuntime.report(MeshRuntime.State.STOPPED, "Stopped by user")
        else if (MeshRuntime.status.value.state != MeshRuntime.State.FAILED)
            MeshRuntime.report(MeshRuntime.State.IDLE, "Service not running")
        // Serialize against any outstanding battery/thermal policy JNI update.
        synchronized(powerLock) { releaseDeliveryWakeLock() }

        // 2) Stop the periodic tick job, then cancel the whole service scope.
        //    Both are required: cancelling the scope alone would not interrupt a
        //    tick that is currently blocked inside a native call, and leaving
        //    tickJob alive keeps dispatching actions against a destroyed radio.
        tickJob?.cancel()
        tickJob = null
        deliveryJob?.cancel()
        deliveryJob = null
        serviceScope.cancel()

        runCatching { unregisterReceiver(batteryReceiver) }
        runCatching {
            getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(prefsListener)
        }

        // Best-effort save on the way out. This is a belt-and-braces companion
        // to the periodic save in the tick loop, not the primary mechanism: by
        // the time onDestroy runs the tick job has already been cancelled, so
        // this only captures state that changed since the last periodic save.
        runCatching { saveEngineState() }

        // 3) Destroy the native engine and IMMEDIATELY zero the pointer so no
        //    late-arriving coroutine can call nativeDestroy twice or use a freed
        //    handle. meshCorePtr is cleared first so callers bail out before the
        //    free actually happens. Every consumer of meshCorePtr already treats
        //    0 as "not running", so this is the correct sentinel here.
        val ptr = enginePtr
        enginePtr = 0L
        if (MeshServiceConnection.meshCorePtr.value == ptr) {
            MeshServiceConnection.meshCorePtr.value = 0L
        }
        if (ptr != 0L) {
            runCatching { com.rezvani.mesh.MeshCore.nativeDestroy(ptr) }
        }

        ownNodeId = null
        MeshServiceConnection.ownNodeId.value = null
        if (MeshServiceConnection.activeService === this) MeshServiceConnection.onServiceDisconnected()
        MeshServiceConnection.nodeCount.value = 0
        MeshServiceConnection.signalStrength.value = "--"
        radioController?.onDestroy()
        radioController = null
        meshConnection = null
        releaseDeliveryWakeLock()
        synchronized(powerLock) { wakeLock = null }
        DiagLogger.ble("Service destroyed")
        super.onDestroy()
    }
}