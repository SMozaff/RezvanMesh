package com.rezvani.mesh.radio

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** No identifiers or keys in recovery diagnostics. A running engine and a
 * usable link are distinct; neither is a remote delivery guarantee. */
object MeshRuntime {
    const val KEY_BOOT_RESTART = "restart_after_boot"
    const val KEY_BOOT_RESULT = "last_boot_result"
    enum class State { IDLE, STARTING, READY, PAUSED, FAILED, STOPPED }
    data class Status(val state: State = State.IDLE, val detail: String = "Mesh not running")
    data class Access(
        val blePermission: Boolean, val wifiPermission: Boolean,
        val bluetoothOn: Boolean, val wifiOn: Boolean,
        val backgroundRestricted: Boolean, val batteryExempt: Boolean,
        val notificationVisible: Boolean, val unlocked: Boolean
    ) {
        val anyPermission: Boolean get() = blePermission || wifiPermission
        val anyRadio: Boolean get() = (blePermission && bluetoothOn) || (wifiPermission && wifiOn)
    }

    private val mutableStatus = MutableStateFlow(Status())
    val status: StateFlow<Status> = mutableStatus
    fun report(state: State, detail: String) { mutableStatus.value = Status(state, detail) }

    fun inspect(context: Context): Access {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        val modern = Build.VERSION.SDK_INT >= 31
        val location = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val ble = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            if (modern) granted(Manifest.permission.BLUETOOTH_SCAN) &&
                granted(Manifest.permission.BLUETOOTH_ADVERTISE) && granted(Manifest.permission.BLUETOOTH_CONNECT)
            else location
        val wifi = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) &&
            if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.NEARBY_WIFI_DEVICES) else location
        val btOn = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)
        val wifiOn = runCatching { context.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true }.getOrDefault(false)
        val restricted = Build.VERSION.SDK_INT >= 28 &&
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        val exempt = context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
        val notifications = context.getSystemService(NotificationManager::class.java)
        val visible = notifications?.areNotificationsEnabled() == true &&
            (notifications?.getNotificationChannel(RezvanRadioService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE)
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        return Access(ble, wifi, btOn, wifiOn, restricted, exempt, visible, unlocked)
    }

    /** This intentionally does not check notification permission: Android
     * permits foreground services with a denied notification permission. */
    internal fun bootAllowed(optIn: Boolean, userStopped: Boolean, access: Access): Boolean =
        optIn && !userStopped && access.unlocked && access.anyPermission && !access.backgroundRestricted
}
