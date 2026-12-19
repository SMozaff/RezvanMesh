package com.rezvani.mesh.radio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Credential-protected, unlocked BOOT_COMPLETED only. Do not schedule
 * alarms/jobs to bypass a refused background foreground-service start. */
class MeshBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(RezvanRadioService.SERVICE_PREFS, Context.MODE_PRIVATE)
        val optIn = prefs.getBoolean(MeshRuntime.KEY_BOOT_RESTART, false)
        if (!optIn) return
        val access = MeshRuntime.inspect(context)
        val stopped = prefs.getBoolean(RezvanRadioService.KEY_USER_STOPPED, false)
        val result = if (!MeshRuntime.bootAllowed(optIn, stopped, access)) {
            when {
                stopped -> "Skipped: mesh was explicitly stopped"
                !access.unlocked -> "Skipped: device not unlocked"
                !access.anyPermission -> "Skipped: transport permission unavailable"
                else -> "Skipped: system background restriction"
            }
        } else {
            try {
                context.startForegroundService(Intent(context, RezvanRadioService::class.java))
                "Restart requested; service readiness is checked separately"
            } catch (_: RuntimeException) {
                "Restart refused by Android; open the app to start mesh"
            }
        }
        prefs.edit().putString(MeshRuntime.KEY_BOOT_RESULT, result).apply()
    }
}
