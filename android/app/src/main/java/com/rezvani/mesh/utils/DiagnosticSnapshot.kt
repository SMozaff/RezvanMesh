package com.rezvani.mesh.utils

import android.os.Build
import android.content.Context
import com.rezvani.mesh.radio.MeshRuntime
import com.rezvani.mesh.BuildConfig
import com.rezvani.mesh.MeshCore
import com.rezvani.mesh.MeshServiceConnection
import org.json.JSONObject

/** Aggregate numeric counters only; never export peers, secrets, message bodies,
 * free-form logs, socket addresses or filesystem paths. Unavailable data is null. */
internal object DiagnosticSnapshot {
    fun json(context: Context): String {
        val service = MeshServiceConnection.activeService
        val ptr = MeshServiceConnection.meshCorePtr.value ?: 0L
        val native = if (ptr == 0L) null else runCatching {
            MeshCore.nativeGetResourceSnapshot(ptr)?.let { JSONObject(String(it, Charsets.UTF_8)) }
        }.getOrNull()
        val access = MeshRuntime.inspect(context)
        return JSONObject().apply {
            put("schema_version", 2)
            put("build_sha", BuildConfig.GIT_SHA)
            put("android_api", Build.VERSION.SDK_INT)
            val runtime = Runtime.getRuntime()
            put("process_resources", JSONObject().apply {
                put("elapsed_realtime_ms", android.os.SystemClock.elapsedRealtime())
                put("process_cpu_ms", android.os.Process.getElapsedCpuTime())
                put("managed_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
                put("managed_heap_limit_bytes", runtime.maxMemory())
                put("native_heap_allocated_bytes", android.os.Debug.getNativeHeapAllocatedSize())
            })
            put("service_connected", service != null)
            put("runtime_state", MeshRuntime.status.value.state.name)
            put("access", JSONObject().apply {
                put("ble_permission", access.blePermission)
                put("wifi_permission", access.wifiPermission)
                put("bluetooth_on", access.bluetoothOn)
                put("wifi_on", access.wifiOn)
                put("background_restricted", access.backgroundRestricted)
                put("battery_exempt", access.batteryExempt)
                put("notification_visible", access.notificationVisible)
                put("unlocked", access.unlocked)
            })
            put("battery_percent", MeshServiceConnection.batteryLevel.value)
            put("charging", MeshServiceConnection.isCharging.value)
            put("radio", service?.snapshotResourceCounters()?.let { JSONObject(it) } ?: JSONObject.NULL)
            put("native", native ?: JSONObject.NULL)
            put("logging", JSONObject(DiagLogger.snapshotCounters()))
        }.toString(2)
    }
}
