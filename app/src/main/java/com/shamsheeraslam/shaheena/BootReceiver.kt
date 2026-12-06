package com.shamsheeraslam.shaheena

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Best effort: some phones/Android versions block starting the microphone service at boot. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val on = context.getSharedPreferences("shaheena", Context.MODE_PRIVATE).getBoolean("handsfree", false)
        if (!on) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, ListenService::class.java))
        } catch (e: Exception) {
            // not allowed on this device; the user can re-enable from the app or the quick tile
        }
    }
}
