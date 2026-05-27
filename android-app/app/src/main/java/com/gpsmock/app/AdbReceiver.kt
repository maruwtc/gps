package com.gpsmock.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Receives ADB intent broadcasts and starts (or commands) the service.
 *
 * Usage from computer:
 *   adb shell am broadcast -a com.gpsmock.SET_LOCATION --ef lat 22.3193 --ef lon 114.1694
 */
class AdbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.gpsmock.SET_LOCATION") return
        val lat = intent.getDoubleExtra("lat", Double.MAX_VALUE)
        val lon = intent.getDoubleExtra("lon", Double.MAX_VALUE)
        if (lat == Double.MAX_VALUE || lon == Double.MAX_VALUE) return

        val si = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_SET
            putExtra("lat", lat)
            putExtra("lon", lon)
        }
        ContextCompat.startForegroundService(context, si)
    }
}
