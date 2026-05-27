package com.gpsmock.app

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.gpsmock.app.databinding.ActivityMainBinding
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var service: MockLocationService? = null
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, binder: IBinder?) {
            service = (binder as MockLocationService.LocalBinder).service
            bound = true
        }
        override fun onServiceDisconnected(n: ComponentName?) { service = null; bound = false }
    }

    // Refresh UI whenever the service broadcasts an update
    private val uiReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) { refresh() }
    }

    // Permission launcher for notifications (Android 13+)
    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) { /* UI updates regardless */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        b.btnToggle.setOnClickListener { toggleService() }
        b.btnRetry.setOnClickListener { retrySetup() }
        b.btnDeveloperSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        b.tvAdbCommand.setOnClickListener { copyAdbCommand() }
        b.tvAdbForward.setOnClickListener { copyText(b.tvAdbForward.text.toString()) }

        buildStaticInfo()
    }

    override fun onResume() {
        super.onResume()
        Intent(this, MockLocationService::class.java).also { bindService(it, conn, 0) }
        val filter = IntentFilter("com.gpsmock.UI_UPDATE")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(uiReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(uiReceiver, filter)
        }
        b.root.postDelayed(::refreshLoop, 500)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(uiReceiver)
        if (bound) { unbindService(conn); bound = false }
        b.root.removeCallbacks(::refreshLoop)
    }

    // ── Actions ───────────────────────────────────────────────────────────────
    private fun retrySetup() {
        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_RETRY
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "Retrying provider setup…", Toast.LENGTH_SHORT).show()
    }

    private fun toggleService() {
        if (MockLocationService.running) {
            stopService(Intent(this, MockLocationService::class.java))
            MockLocationService.running = false
        } else {
            ContextCompat.startForegroundService(
                this, Intent(this, MockLocationService::class.java))
        }
        refresh()
    }

    private fun copyAdbCommand() {
        copyText("adb shell am broadcast -a com.gpsmock.SET_LOCATION --ef lat 22.3193 --ef lon 114.1694")
    }

    private fun copyText(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("GPS Mock", text))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    // ── UI refresh ────────────────────────────────────────────────────────────
    private fun refreshLoop() {
        refresh()
        b.root.postDelayed(::refreshLoop, 500)
    }

    private fun refresh() {
        val active = MockLocationService.running
        b.statusDot.setBackgroundResource(if (active) R.drawable.dot_green else R.drawable.dot_grey)
        b.tvStatus.text  = if (active) "Active" else "Inactive"
        b.btnToggle.text = if (active) "Stop Mock GPS" else "Start Mock GPS"
        b.tvCoords.text  = if (active && MockLocationService.updateCount > 0)
            "%.6f,  %.6f".format(MockLocationService.currentLat, MockLocationService.currentLon)
        else if (active) "Waiting for first coordinate…"
        else "—"
        b.tvUpdates.text = if (active) "${MockLocationService.updateCount} updates" else ""

        val err = MockLocationService.lastError
        val errVis = if (err.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        b.tvError.text       = err
        b.tvError.visibility = errVis
        b.btnRetry.visibility = if (err.isNotEmpty() && MockLocationService.running) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun buildStaticInfo() {
        val ip = getLocalIp() ?: "not connected"
        b.tvHttpInfo.text = "HTTP  $ip:${MockLocationService.HTTP_PORT}"
        b.tvAdbForward.text = "adb forward tcp:${MockLocationService.HTTP_PORT} tcp:${MockLocationService.HTTP_PORT}"
        b.tvAdbCommand.text =
            "adb shell am broadcast -a com.gpsmock.SET_LOCATION \\\n  --ef lat 22.3193 --ef lon 114.1694"
        refresh()
    }

    private fun getLocalIp(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains('.') == true }
                ?.hostAddress
        } catch (_: Exception) { null }
    }
}
