package com.gpsmock.app

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import org.json.JSONObject
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class MockLocationService : Service() {

    companion object {
        const val ACTION_SET   = "com.gpsmock.ACTION_SET_LOCATION"
        const val ACTION_STOP  = "com.gpsmock.ACTION_STOP"
        const val ACTION_RETRY = "com.gpsmock.ACTION_RETRY_SETUP"
        const val CHANNEL_ID  = "gps_mock"
        const val NOTIF_ID    = 1
        const val HTTP_PORT   = 8888
        private const val TAG = "MockLocationService"

        // Shared observable state read by MainActivity
        @Volatile var running    = false
        @Volatile var currentLat = 0.0
        @Volatile var currentLon = 0.0
        @Volatile var updateCount = 0L
        @Volatile var lastError  = ""
    }

    private lateinit var locationManager: LocationManager
    private lateinit var fusedClient: FusedLocationProviderClient
    private val httpActive = AtomicBoolean(false)
    private var httpThread: Thread? = null
    private var serverSocket: ServerSocket? = null

    inner class LocalBinder : Binder() { val service get() = this@MockLocationService }
    private val binder = LocalBinder()

    // In-process broadcast receiver so ADB intents also reach a running service
    private val adbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val lat = intent.getDoubleExtra("lat", Double.MAX_VALUE)
            val lon = intent.getDoubleExtra("lon", Double.MAX_VALUE)
            if (lat != Double.MAX_VALUE && lon != Double.MAX_VALUE) setLocation(lat, lon)
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────
    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        try { fusedClient.setMockMode(true) } catch (e: Exception) { Log.w(TAG, "setMockMode: ${e.message}") }
        createNotificationChannel()

        val filter = IntentFilter("com.gpsmock.SET_LOCATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(adbReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(adbReceiver, filter)
        }

        setupProviders()
        startHttpServer()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())
        when (intent?.action) {
            ACTION_SET   -> setLocation(intent.getDoubleExtra("lat", 0.0), intent.getDoubleExtra("lon", 0.0))
            ACTION_RETRY -> { setupProviders(); sendBroadcast(Intent("com.gpsmock.UI_UPDATE")) }
            ACTION_STOP  -> stopSelf()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        running = false
        httpActive.set(false)
        serverSocket?.close()
        httpThread?.interrupt()
        unregisterReceiver(adbReceiver)
        removeProviders()
        try { fusedClient.setMockMode(false) } catch (_: Exception) {}
    }

    // ── Core: inject mock GPS ─────────────────────────────────────────────────
    private val rng = java.util.Random()

    // Small sub-metre Gaussian jitter so each fix looks independently measured
    private fun jitter() = rng.nextGaussian() * 0.000003   // ~0.3 m std-dev

    // Realistic accuracy: 3–8 m, slightly random each fix
    private fun realisticAccuracy() = (3f + rng.nextFloat() * 5f)

    fun setLocation(lat: Double, lon: Double) {
        currentLat = lat
        currentLon = lon
        updateCount++
        lastError  = ""

        val now          = System.currentTimeMillis()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos()
        val acc          = realisticAccuracy()

        fun buildLoc(provider: String): Location = Location(provider).apply {
            latitude             = lat + jitter()
            longitude            = lon + jitter()
            altitude             = 28.0 + rng.nextGaussian() * 0.5   // realistic urban altitude
            accuracy             = acc
            bearing              = 0.0f
            speed                = 0.0f
            time                 = now
            elapsedRealtimeNanos = elapsedNanos
            // API 26+ extended accuracy fields — present on real GPS fixes
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                verticalAccuracyMeters      = acc * 1.5f
                speedAccuracyMetersPerSecond = 0.2f
                bearingAccuracyDegrees      = 45.0f
            }
        }

        // Mock via raw LocationManager (apps using LocationManager directly)
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                locationManager.setTestProviderLocation(provider, buildLoc(provider))
            } catch (e: Exception) {
                Log.w(TAG, "setTestProviderLocation($provider): ${e.message}")
                if (provider == LocationManager.GPS_PROVIDER) lastError = e.message ?: "unknown"
            }
        }

        // Mock via Fused Location Provider (Google Maps and Play Services apps)
        try {
            fusedClient.setMockLocation(buildLoc(LocationManager.GPS_PROVIDER))
        } catch (e: Exception) {
            Log.w(TAG, "setMockLocation: ${e.message}")
        }

        notifyManager().notify(NOTIF_ID, buildNotification())
        sendBroadcast(Intent("com.gpsmock.UI_UPDATE"))
    }

    // ── Mock provider setup ───────────────────────────────────────────────────
    private fun setupProviders() {
        var anyFailed = false
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            // Always remove first so retry starts from a clean state
            try { locationManager.removeTestProvider(provider) } catch (_: Exception) {}
            try {
                locationManager.addTestProvider(
                    provider,
                    /* requiresNetwork     */ false,
                    /* requiresSatellite   */ false,
                    /* requiresCell        */ false,
                    /* hasMonetaryCost     */ false,
                    /* supportsAltitude    */ true,
                    /* supportsSpeed       */ true,
                    /* supportsBearing     */ true,
                    /* powerRequirement    */ Criteria.POWER_LOW,
                    /* accuracy            */ Criteria.ACCURACY_FINE
                )
                locationManager.setTestProviderEnabled(provider, true)
                Log.i(TAG, "Test provider ready: $provider")
            } catch (e: SecurityException) {
                Log.w(TAG, "addTestProvider($provider) denied: ${e.message}")
                anyFailed = true
            } catch (e: Exception) {
                Log.w(TAG, "addTestProvider($provider) error: ${e.message}")
                anyFailed = true
            }
        }
        lastError = if (anyFailed) "Permission denied — select this app as Mock location app in Developer Options, then tap Retry." else ""
    }

    private fun removeProviders() {
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try { locationManager.removeTestProvider(provider) } catch (_: Exception) {}
        }
    }

    // ── Built-in HTTP server (no external dependencies) ───────────────────────
    //
    //   POST /location   {"lat": 22.3193, "lon": 114.1694}  → sets GPS
    //   GET  /status     → {"active":true,"lat":…,"lon":…,"updates":…}
    //
    private fun startHttpServer() {
        httpActive.set(true)
        httpThread = Thread {
            try {
                serverSocket = ServerSocket(HTTP_PORT)
                Log.i(TAG, "HTTP server on :$HTTP_PORT")
                while (httpActive.get()) {
                    try {
                        val client = serverSocket!!.accept()
                        Thread { handleRequest(client) }.start()
                    } catch (e: Exception) {
                        if (httpActive.get()) Log.e(TAG, "accept: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "HTTP server: ${e.message}")
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun handleRequest(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val out    = socket.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val headers = mutableMapOf<String, String>()
            var headerLine: String
            while (reader.readLine().also { headerLine = it ?: "" }.isNotEmpty()) {
                val i = headerLine.indexOf(':')
                if (i > 0) headers[headerLine.substring(0, i).trim().lowercase()] =
                    headerLine.substring(i + 1).trim()
            }

            val parts  = requestLine.split(" ")
            val method = parts.getOrElse(0) { "GET" }
            val path   = parts.getOrElse(1) { "/" }

            val cors = "Access-Control-Allow-Origin: *\r\n" +
                       "Access-Control-Allow-Methods: GET,POST,OPTIONS\r\n" +
                       "Access-Control-Allow-Headers: Content-Type"

            if (method == "OPTIONS") {
                out.write("HTTP/1.1 204 No Content\r\n$cors\r\nContent-Length: 0\r\n\r\n".toByteArray())
                return
            }

            var body: String
            var status: Int
            val contentType = "application/json"

            when {
                method == "POST" && path == "/location" -> {
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = CharArray(len)
                    reader.read(buf, 0, len)
                    val payload = String(buf)
                    try {
                        val json = JSONObject(payload)
                        val lat  = json.getDouble("lat")
                        val lon  = json.getDouble("lon")
                        setLocation(lat, lon)
                        body   = """{"ok":true,"lat":$lat,"lon":$lon}"""
                        status = 200
                    } catch (e: Exception) {
                        body   = """{"ok":false,"error":"${e.message}"}"""
                        status = 400
                    }
                }
                method == "GET" && path == "/status" -> {
                    body   = """{"active":$running,"lat":$currentLat,"lon":$currentLon,"updates":$updateCount,"error":"$lastError"}"""
                    status = 200
                }
                else -> {
                    body   = """{"service":"GPS Mock","port":$HTTP_PORT}"""
                    status = 200
                }
            }

            val response = "HTTP/1.1 $status OK\r\n$cors\r\nContent-Type: $contentType\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            out.write(response.toByteArray())
        } catch (e: Exception) {
            Log.e(TAG, "handleRequest: ${e.message}")
        } finally {
            socket.close()
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────
    private fun createNotificationChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "GPS Mock", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Mock GPS location service"
        notifyManager().createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, MockLocationService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE)

        val coordText = if (updateCount > 0)
            "%.5f, %.5f  ·  %d updates".format(currentLat, currentLon, updateCount)
        else
            "Waiting for coordinates…"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("GPS Mock Active")
            .setContentText(coordText)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun notifyManager() = getSystemService(NotificationManager::class.java)
}
