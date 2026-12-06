package com.shamsheeraslam.shaheena

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/** Quick-settings tile: one tap in the notification shade turns hands-free mode on/off. */
class ShaheenaTile : TileService() {

    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        val prefs = getSharedPreferences("shaheena", MODE_PRIVATE)
        if (ListenService.running) {
            startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_STOP))
            prefs.edit().putBoolean("handsfree", false).apply()
        } else {
            try {
                ContextCompat.startForegroundService(this, Intent(this, ListenService::class.java))
                prefs.edit().putBoolean("handsfree", true).apply()
            } catch (e: Exception) {
                openApp()
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ refresh() }, 700)
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    private fun refresh() {
        val t = qsTile ?: return
        t.state = if (ListenService.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "شاہینہ"
        t.updateTile()
    }
}
