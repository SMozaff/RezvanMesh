package com.rezvani.mesh

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rezvani.mesh.backup.IdentityBackupHelper
import com.rezvani.mesh.backup.IdentityArchive
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.rezvani.mesh.data.AppDatabase
import com.rezvani.mesh.radio.RezvanRadioService
import com.rezvani.mesh.ui.navigation.MainScreenWithBottomNav
import com.rezvani.mesh.ui.screens.OnboardingScreen
import com.rezvani.mesh.ui.theme.RezvanMeshTheme
import com.rezvani.mesh.ui.viewmodel.MainViewModel
import com.rezvani.mesh.utils.DiagLogger
import com.rezvani.mesh.utils.LocaleHelper
import com.rezvani.mesh.utils.PowerProfileManager
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {

    private var boundService: RezvanRadioService? = null
    private val isServiceBound: MutableState<Boolean> = mutableStateOf(false)

    private var serviceStarted = false
    private var activityResumed = false
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var bindingEpoch = 0L
    private val runtime = com.rezvani.mesh.radio.MeshRuntime
    private val userStopped = mutableStateOf(false)
    private val servicePrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == RezvanRadioService.KEY_USER_STOPPED) {
            userStopped.value = prefs.getBoolean(key, false)
            if (userStopped.value) releaseRadioBinding()
            else recheckAndStart()
        }
    }

    /**
     * Whether `bindService` actually succeeded for [serviceConnection].
     *
     * Tracked separately from [serviceStarted] because "we asked to start" and
     * "we hold a live binding" are different facts, and only the second one
     * licenses an `unbindService` call in onDestroy.
     */
    private var bindRequested = false

    // Live permission + radio state for the blocking UI
    private val permState = mutableStateOf(PermissionCheckResult())

    // Set if Keystore-backed secure storage is unavailable on this device --
    // we cannot safely create or load the user's identity/DB key in that case,
    // so we show a blocking error screen instead of silently degrading to
    // unencrypted storage (see IdentityStorageException / security audit
    // finding #6) or proceeding with no identity at all.
    private val identityStorageError = mutableStateOf<String?>(null)
    private val identitySetupRequired = mutableStateOf(false)
    private val identitySetupBusy = mutableStateOf(false)
    private val identitySetupStatus = mutableStateOf<String?>(null)
    private val databaseReady = mutableStateOf(false)
    private val databaseError = mutableStateOf(false)
    private val exportBusy = mutableStateOf(false)
    private val exportStatus = mutableStateOf<String?>(null)
    private var checkingDatabase = false

    private val recoveryExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) lifecycleScope.launch {
            exportBusy.value = true
            exportStatus.value = null
            try {
                withContext(Dispatchers.IO) {
                    val output = contentResolver.openOutputStream(uri, "w") ?: error("Cannot open destination")
                    output.use { AppDatabase.exportRecoveryArchive(this@MainActivity, it) }
                }
                exportStatus.value = "Rescue copy saved. Keep the archive private and preserve the original device and key."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                exportStatus.value = "Export failed. Original files are unchanged; discard any partial archive."
            } finally {
                exportBusy.value = false
            }
        }
    }

    // Listens for BT on/off changes even when user toggles via quick-settings tile
    // without leaving the app (onResume doesn't fire in that case).
    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent?.action != android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION) return
            recheckAndStart()
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, if (isGranted) "Location granted" else "Location denied")
        recheckAndStart()
    }

    private val bluetoothScanLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, if (isGranted) "BLUETOOTH_SCAN granted" else "BLUETOOTH_SCAN denied")
        recheckAndStart()
    }

    private val bluetoothAdvertiseLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, if (isGranted) "BLUETOOTH_ADVERTISE granted" else "BLUETOOTH_ADVERTISE denied")
        recheckAndStart()
    }

    private val bluetoothConnectLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, if (isGranted) "BLUETOOTH_CONNECT granted" else "BLUETOOTH_CONNECT denied")
        recheckAndStart()
    }

    /**
     * Wi-Fi Direct is a secondary transport, so denying this permission must
     * not block the app the way a missing Bluetooth permission does -- BLE
     * carries the mesh on its own. Requesting it is still necessary: without
     * it, every WifiP2pManager call on Android 13+ throws SecurityException and
     * the Wi-Fi path is dead with only a log line to show for it.
     */
    private val nearbyWifiLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, if (isGranted) "NEARBY_WIFI_DEVICES granted" else "NEARBY_WIFI_DEVICES denied")
        recheckAndStart()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? RezvanRadioService.LocalBinder
            boundService = binder?.getService()
            if (boundService != null) {
                MeshServiceConnection.onServiceConnected(boundService!!)
                isServiceBound.value = true
                reconnectAttempts = 0
                reconnectJob?.cancel()
                reconnectJob = null
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            MeshServiceConnection.onServiceDisconnected()
            boundService = null
            isServiceBound.value = false
            // Release the old connection before a bounded foreground retry.
            // A user stop or a backgrounded Activity must not start the service.
            releaseRadioBinding()
            DiagLogger.log(this@MainActivity, "Radio service disconnected; recovery requires allowed foreground start")
            scheduleRecovery()
        }
        override fun onBindingDied(name: ComponentName?) {
            MeshServiceConnection.onServiceDisconnected()
            releaseRadioBinding()
            scheduleRecovery()
        }
        override fun onNullBinding(name: ComponentName?) {
            releaseRadioBinding()
            scheduleRecovery()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        val context = LocaleHelper.setLocale(newBase, LocaleHelper.getSavedLanguage(newBase))
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val servicePrefs = getSharedPreferences(RezvanRadioService.SERVICE_PREFS, Context.MODE_PRIVATE)
        userStopped.value = servicePrefs.getBoolean(RezvanRadioService.KEY_USER_STOPPED, false)
        servicePrefs.registerOnSharedPreferenceChangeListener(servicePrefsListener)

        DiagLogger.log(this, "Manufacturer: ${Build.MANUFACTURER}, Model: ${Build.MODEL}")
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true))
            DiagLogger.log(this, "MIUI detected - verify Autostart + Battery unrestricted")

        lifecycleScope.launch {
            try {
                if (checkIdentityOrRequireSetup()) checkDatabaseAndStart()
            } catch (e: com.rezvani.mesh.backup.IdentityStorageException) {
                DiagLogger.log(this@MainActivity, "IDENTITY STORAGE FAILED: ${e.message}")
                identityStorageError.value = e.message ?: "Secure storage unavailable on this device."
            }
        }

        val prefs = getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
        val powerOverride = prefs.getString("power_override", null)?.let { runCatching { PowerState.valueOf(it) }.getOrNull() }
        if (powerOverride != null) PowerProfileManager.applyPowerState(this, powerOverride)

        // Register BT state receiver so the gate reacts immediately to BT toggle.
        // API 33+ requires an explicit export flag or registration throws.
        val btFilter = android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(btStateReceiver, btFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(btStateReceiver, btFilter)
        }

        setContent {
            val darkMode = getDarkModeState()
            val mainViewModel: MainViewModel = viewModel()
            val onboardingComplete by mainViewModel.isOnboardingComplete.collectAsState()
            RezvanMeshTheme(darkTheme = darkMode) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val storageError by identityStorageError
                    val perm by permState
                    val meshStatus by runtime.status.collectAsState()
                    if (storageError != null) {
                        IdentityStorageErrorScreen(message = storageError!!)
                    } else if (identitySetupRequired.value) {
                        IdentitySetupScreen(identitySetupBusy.value, identitySetupStatus.value,
                            onCreate = { completeIdentitySetup(null, null) },
                            onRestore = { uri, password -> completeIdentitySetup(uri, password) })
                    } else if (databaseError.value) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Database recovery", style = MaterialTheme.typography.headlineSmall)
                            Spacer(Modifier.height(16.dp))
                            Text("Encrypted history could not be opened. No files or keys were reset. Messaging is paused to protect your data.")
                            Spacer(Modifier.height(16.dp))
                            Text("Export the stored database files for recovery with the original device key. The unreadable files cannot be verified; keep the archive private. Restart the app before export if it previously opened the database.")
                            Spacer(Modifier.height(16.dp))
                            Button(
                                enabled = !exportBusy.value,
                                onClick = { recoveryExportLauncher.launch("rezvan-encrypted-rescue.zip") }
                            ) { Text("Export encrypted rescue copy") }
                            TextButton(
                                enabled = !exportBusy.value,
                                onClick = { lifecycleScope.launch { checkDatabaseAndStart(retry = true) } }
                            ) { Text("Retry opening database") }
                            exportStatus.value?.let { Text(it) }
                        }
                    } else if (!databaseReady.value) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else if (!perm.allGranted) {
                        PermissionGate(
                            result = perm,
                            onRequestPermissions = { requestMissingPermissions() },
                            onOpenBtSettings = { openBtSettings() },
                            onOpenWifiSettings = { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                            onOpenLocationSettings = { openLocationSettings() },
                            onOpenAppSettings = { openAppSettings() },
                            onOpenBattery = { openBatteryOptimization() }
                        )
                    } else if (!onboardingComplete) {
                        OnboardingScreen(onEnterMesh = { mainViewModel.setOnboardingComplete(true) })
                    } else if (userStopped.value) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Mesh stopped", style = MaterialTheme.typography.headlineSmall)
                            Text("Networking stays stopped until you explicitly start it.")
                            Button(onClick = {
                                getSharedPreferences(RezvanRadioService.SERVICE_PREFS, Context.MODE_PRIVATE)
                                    .edit().putBoolean(RezvanRadioService.KEY_USER_STOPPED, false).apply()
                            }) { Text("Start mesh") }
                        }
                    } else if (meshStatus.state == com.rezvani.mesh.radio.MeshRuntime.State.FAILED) {
                        Column(Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Mesh unavailable", style = MaterialTheme.typography.headlineSmall)
                            Text(meshStatus.detail)
                            Text("Check Android permissions and background restrictions. No identity or history has been reset.")
                            Button(onClick = {
                                releaseRadioBinding()
                                reconnectAttempts = 0
                                runtime.report(com.rezvani.mesh.radio.MeshRuntime.State.IDLE, "Retry requested")
                                recheckAndStart()
                            }) { Text("Retry mesh start") }
                            TextButton(onClick = { openAppSettings() }) { Text("App settings") }
                        }
                    } else {
                        MainScreenWithBottomNav()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        reconnectAttempts = 0
        if (bindRequested && !isServiceBound.value) releaseRadioBinding()
        recheckAndStart()
    }

    override fun onPause() {
        activityResumed = false
        reconnectJob?.cancel()
        reconnectJob = null
        super.onPause()
    }

    @Composable
    fun getDarkModeState(): Boolean {
        val prefs = remember { getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE) }
        var darkMode by remember { mutableStateOf(prefs.getBoolean("dark_mode", true)) }
        DisposableEffect(prefs) {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "dark_mode") darkMode = prefs.getBoolean("dark_mode", true)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return darkMode
    }

    private suspend fun checkDatabaseAndStart(retry: Boolean = false) {
        if (checkingDatabase) return
        checkingDatabase = true
        databaseError.value = false
        try {
            withContext(Dispatchers.IO) { AppDatabase.checkStorage(this@MainActivity, retry) }
            databaseReady.value = true
            recheckAndStart()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            databaseReady.value = false
            databaseError.value = true
            stopService(Intent(this, RezvanRadioService::class.java))
            DiagLogger.log(this, "Database open failed; recovery required")
        } finally {
            checkingDatabase = false
        }
    }

    private fun recheckAndStart() {
        permState.value = checkAll()
        if (databaseReady.value && permState.value.allGranted) {
            tryStartRadioService()
        }
    }

    private fun checkAll(): PermissionCheckResult {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val btEnabled = runCatching { btManager?.adapter?.isEnabled == true }.getOrDefault(false)
        val wifiEnabled = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT) &&
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)?.isWifiEnabled == true
        val locEnabled = (getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.let {
            it.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            it.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } == true
        val locPerm = hasLocationPermission()
        val scanPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasScanPermission() else true
        val advPerm  = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasAdvertisePermission() else true
        val connPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasConnectPermission() else true
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        DiagLogger.log(this, "PERM CHECK: bt=$btEnabled loc=$locEnabled " +
            "locPerm=$locPerm scan=$scanPerm adv=$advPerm conn=$connPerm " +
            "battery=$batteryOk")
        return PermissionCheckResult(
            btEnabled = btEnabled,
            wifiEnabled = wifiEnabled,
            locationEnabled = locEnabled,
            locationPermission = locPerm,
            btScanPermission = scanPerm,
            btAdvertisePermission = advPerm,
            btConnectPermission = connPerm,
            nearbyWifiPermission = hasNearbyWifiPermission(),
            batteryUnrestricted = batteryOk
        )
    }

    private fun requestMissingPermissions() {
        if (!hasLocationPermission())
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasScanPermission())      bluetoothScanLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
            if (!hasAdvertisePermission()) bluetoothAdvertiseLauncher.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
            if (!hasConnectPermission())   bluetoothConnectLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNearbyWifiPermission())
            nearbyWifiLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    private fun openBtSettings() {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun openLocationSettings() {
        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    private fun openBatteryOptimization() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = android.net.Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            // Some OEMs block the direct request; fall back to the list screen
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun scheduleRecovery() {
        if (!activityResumed || userStopped.value || reconnectJob?.isActive == true ||
            runtime.status.value.state == com.rezvani.mesh.radio.MeshRuntime.State.FAILED) return
        if (reconnectAttempts >= 3) {
            runtime.report(com.rezvani.mesh.radio.MeshRuntime.State.FAILED, "Service connection could not be recovered")
            return
        }
        val wait = 1_000L shl reconnectAttempts++
        reconnectJob = lifecycleScope.launch {
            delay(wait)
            reconnectJob = null
            recheckAndStart()
        }
    }

    private fun tryStartRadioService() {
        if (!activityResumed || userStopped.value || serviceStarted || bindRequested ||
            runtime.status.value.state == com.rezvani.mesh.radio.MeshRuntime.State.FAILED) return
        if (isServiceBound.value) return
        val seed = try {
            IdentityBackupHelper.loadSeed(this) ?: run {
                DiagLogger.log(this, "Service start deferred: no identity seed yet")
                return
            }
        } catch (e: com.rezvani.mesh.backup.IdentityStorageException) {
            DiagLogger.log(this, "IDENTITY STORAGE FAILED: ${e.message}")
            identityStorageError.value = e.message ?: "Secure storage unavailable on this device."
            return
        }
        if (!checkAll().allGranted) {
            DiagLogger.log(this, "Service start deferred: waiting for permissions")
            return
        }
        serviceStarted = true
        try {
            val intent = Intent(this, RezvanRadioService::class.java)
            startForegroundService(intent)
            // Record that a bind was actually requested *before* calling
            // bindService, so onDestroy can always pair an unbindService with a
            // bindService. Android throws IllegalArgumentException if you
            // unbind a connection that was never bound.
            // A binding observes the started service; it must not keep a
            // user-stopped service alive or create one in the background.
            bindRequested = bindService(intent, serviceConnection, 0)
            if (!bindRequested) {
                serviceStarted = false
                DiagLogger.log(this, "bindService returned false")
                scheduleRecovery()
            } else {
                // A device may accept a binding without ever returning a callback.
                val epoch = ++bindingEpoch
                lifecycleScope.launch {
                    delay(10_000L)
                    if (epoch == bindingEpoch && bindRequested && !isServiceBound.value && activityResumed) {
                        releaseRadioBinding()
                        scheduleRecovery()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start radio service", e)
            releaseRadioBinding()
            runtime.report(com.rezvani.mesh.radio.MeshRuntime.State.FAILED, "Android refused service start")
        }
    }

    private fun hasLocationPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun hasNearbyWifiPermission() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else true
    private fun hasScanPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    private fun hasAdvertisePermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
    private fun hasConnectPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    private fun hasBluetoothPermission() = hasScanPermission() && hasAdvertisePermission() && hasConnectPermission()

    private fun establishedStateExists(): Boolean =
        getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE).getBoolean("onboarding_complete", false) ||
            java.io.File(filesDir, "mesh_engine_state.bin").exists() ||
            AppDatabase.recoveryFiles(this).any { it.exists() } ||
            getSharedPreferences("rezvan_delivery_guard", Context.MODE_PRIVATE)
                .getBoolean("native_state_initialized", false)

    private suspend fun checkIdentityOrRequireSetup(): Boolean {
        val existing = withContext(Dispatchers.IO) {
            IdentityBackupHelper.loadSeed(this@MainActivity)
        }
        if (existing != null) {
            existing.fill(0)
            return true
        }
        if (withContext(Dispatchers.IO) { establishedStateExists() }) {
            throw com.rezvani.mesh.backup.IdentityStorageException(
                "Identity seed is missing; existing encrypted state was preserved."
            )
        }
        identitySetupRequired.value = true
        return false
    }

    private fun completeIdentitySetup(uri: Uri?, password: CharArray?) {
        if (identitySetupBusy.value || !identitySetupRequired.value) {
            password?.fill('\u0000')
            return
        }
        identitySetupBusy.value = true
        identitySetupStatus.value = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val recovered = if (uri != null && password != null) {
                        val input = contentResolver.openInputStream(uri) ?: error("Cannot open recovery file")
                        input.use { IdentityArchive.read(it, password) }
                    } else null
                    val seed = recovered?.seed ?: IdentityBackupHelper.generateSeed()
                    try {
                        val actual = MeshCore.nativeIdentityNodeId(seed) ?: error("Cannot derive identity")
                        require(actual.size == 8 && (recovered == null || actual.contentEquals(recovered.nodeId))) {
                            "Recovery identity does not match"
                        }
                        // A second Activity or delayed import must never replace a seed.
                        synchronized(IdentityBackupHelper) {
                            val current = IdentityBackupHelper.loadSeed(this@MainActivity)
                            if (current != null) {
                                current.fill(0)
                                error("An identity already exists")
                            }
                            check(!establishedStateExists()) { "Existing encrypted state must be preserved" }
                            IdentityBackupHelper.saveSeed(this@MainActivity, seed)
                        }
                    } finally {
                        seed.fill(0)
                    }
                }
                identitySetupRequired.value = false
                checkDatabaseAndStart()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                identitySetupStatus.value = "Identity setup rejected. Check password, file and device state. Existing data was not replaced."
            } catch (_: UnsatisfiedLinkError) {
                identitySetupStatus.value = "Native identity support is unavailable; no identity was imported."
            } finally {
                password?.fill('\u0000')
                identitySetupBusy.value = false
            }
        }
    }

    private fun releaseRadioBinding() {
        bindingEpoch++
        if (bindRequested) {
            runCatching { unbindService(serviceConnection) }
            bindRequested = false
        }
        boundService = null
        isServiceBound.value = false
        serviceStarted = false
    }

    override fun onDestroy() {
        activityResumed = false
        reconnectJob?.cancel()
        getSharedPreferences(RezvanRadioService.SERVICE_PREFS, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(servicePrefsListener)
        try { unregisterReceiver(btStateReceiver) } catch (_: Exception) {}
        releaseRadioBinding()
        super.onDestroy()
    }

    companion object { private const val TAG = "MainActivity" }
}

// ── Blocking identity-storage error screen ────────────────────────────────────
@Composable
fun IdentityStorageErrorScreen(message: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
    ) {
        Icon(
            Icons.Default.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(64.dp)
        )
        Text(
            "Secure Storage Unavailable",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Text(
            "Rezvan Mesh cannot safely create or load your identity and message " +
                "database without Android's Keystore-backed secure storage. To " +
                "protect you, the app will not fall back to storing this key " +
                "material unencrypted.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

// ── Permission state model ────────────────────────────────────────────────────
data class PermissionCheckResult(
    val btEnabled: Boolean = false,
    val locationEnabled: Boolean = false,
    val locationPermission: Boolean = false,
    val btScanPermission: Boolean = false,
    val btAdvertisePermission: Boolean = false,
    val btConnectPermission: Boolean = false,
    /**
     * NEARBY_WIFI_DEVICES, needed for Wi-Fi Direct on API 33+.
     *
     * Either transport may satisfy the entry gate. Always true below API 33,
     * where the location permission covers Wi-Fi discovery.
     */
    val nearbyWifiPermission: Boolean = true,
    val batteryUnrestricted: Boolean = false,
    val wifiEnabled: Boolean = false
) {
    /** Essential prerequisites for mesh operation. Battery optimisation is a
     * reliability recommendation, not an app-entry or service-start gate. */
    val allGranted get() = locationEnabled && ((btEnabled && locationPermission &&
        btScanPermission && btAdvertisePermission && btConnectPermission) ||
        (wifiEnabled && nearbyWifiPermission && (android.os.Build.VERSION.SDK_INT >= 33 || locationPermission)))
}

// ── Blocking permission gate UI ───────────────────────────────────────────────
@Composable
fun PermissionGate(
    result: PermissionCheckResult,
    onRequestPermissions: () -> Unit,
    onOpenBtSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenBattery: () -> Unit,
    onOpenWifiSettings: () -> Unit = onOpenAppSettings
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_rezvan_logo),
            contentDescription = "Rezvan Mesh",
            modifier = Modifier
                .size(120.dp)
                .clip(CircleShape)
        )
        Text("Rezvan Mesh", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold)
        Text("Enable at least one supported mesh transport.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center)

        Spacer(Modifier.height(8.dp))

        // Bluetooth toggle
        PermissionRow(
            icon = Icons.Default.Bluetooth,
            label = "Bluetooth",
            description = "Bluetooth mesh transport (alternative to Wi-Fi Direct)",
            granted = result.btEnabled,
            actionLabel = "Turn On",
            onAction = onOpenBtSettings
        )

        PermissionRow(
            icon = Icons.Default.Security,
            label = "Wi-Fi Direct",
            description = "Alternative transport when supported and Wi-Fi is enabled",
            granted = result.wifiEnabled && result.nearbyWifiPermission,
            actionLabel = if (result.wifiEnabled) "Grant" else "Turn On",
            onAction = if (result.wifiEnabled) onRequestPermissions else onOpenWifiSettings
        )

        // Location toggle
        PermissionRow(
            icon = Icons.Default.LocationOn,
            label = "Location Services",
            description = "Required by Android peer discovery on supported devices",
            granted = result.locationEnabled,
            actionLabel = "Turn On",
            onAction = onOpenLocationSettings
        )

        // Permissions
        if (!result.nearbyWifiPermission || !result.locationPermission || !result.btScanPermission ||
            !result.btAdvertisePermission || !result.btConnectPermission) {
            PermissionRow(
                icon = Icons.Default.Security,
                label = "Nearby Devices + Location",
                description = "Bluetooth Scan, Advertise, Connect, and Location permissions",
                granted = result.locationPermission && result.btScanPermission &&
                          result.btAdvertisePermission && result.btConnectPermission,
                actionLabel = "Grant",
                onAction = onRequestPermissions
            )
        }

        // Battery optimisation is optional. It improves background reliability
        // but must not block access to the app or essential mesh operation.
        PermissionRow(
            icon = Icons.Default.BatteryAlert,
            label = "Unrestricted Battery (recommended)",
            description = "Improves background reliability; you can continue without it",
            granted = result.batteryUnrestricted,
            actionLabel = "Allow",
            onAction = onOpenBattery
        )

        Spacer(Modifier.height(8.dp))

        Button(
            onClick = onRequestPermissions,
            modifier = Modifier.fillMaxWidth(),
            enabled = !result.allGranted
        ) {
            Text("Enable Mesh")
        }

        if (!result.btScanPermission || !result.btAdvertisePermission || !result.btConnectPermission) {
            OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
                Text("Open App Settings")
            }
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    label: String,
    description: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (granted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(icon, null,
                tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(24.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (granted) {
                Icon(Icons.Default.CheckCircle, null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            } else {
                FilledTonalButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun IdentitySetupScreen(
    busy: Boolean,
    status: String?,
    onCreate: () -> Unit,
    onRestore: (Uri, CharArray) -> Unit
) {
    var password by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<CharArray?>(null) }
    var restoring by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val secret = pending
        pending = null
        if (uri != null && secret != null) onRestore(uri, secret) else secret?.fill('\u0000')
    }
    DisposableEffect(Unit) { onDispose { pending?.fill('\u0000') } }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text("Mesh identity", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        Text("Create a new identity or recover your existing identity using a password-encrypted identity file.")
        Spacer(Modifier.height(16.dp))
        Button(onClick = onCreate, enabled = !busy && pending == null, modifier = Modifier.fillMaxWidth()) {
            Text("Create new identity")
        }
        TextButton(onClick = { restoring = true }, enabled = !busy && pending == null) { Text("Recover identity") }
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    if (restoring) {
        AlertDialog(
            onDismissRequest = { restoring = false; password = "" },
            title = { Text("Recover mesh identity") },
            text = {
                Column {
                    Text("Restore only on a fresh installation. Stop using the old device with this identity. Contacts must re-establish sessions; history and keys for previous conversations are not restored.")
                    OutlinedTextField(password, { password = it.take(256) }, label = { Text("Recovery password") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true)
                }
            },
            confirmButton = {
                TextButton(enabled = password.length >= 12, onClick = {
                    pending = password.toCharArray()
                    password = ""
                    restoring = false
                    picker.launch(arrayOf("*/*"))
                }) { Text("Choose encrypted identity file") }
            },
            dismissButton = { TextButton(onClick = { restoring = false; password = "" }) { Text("Cancel") } }
        )
    }
}
