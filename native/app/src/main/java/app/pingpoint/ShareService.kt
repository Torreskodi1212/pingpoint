package app.pingpoint

import android.app.*
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Background live sharing through the E2E encrypted relay.
 * Each point is AES-256-GCM encrypted on this phone before it leaves;
 * the server stores one fixed-size ciphertext and cannot read it.
 * Always visible: persistent notification with Stop, whole session.
 */
class ShareService : Service(), LocationListener {
    private var server = ""; private var code = ""
    private var writeToken = ""; private var deleteToken = ""
    private var label = "My phone"; private var precision = "exact"
    private var ttlSec = 3600
    private var derived: RelayCrypto.Derived? = null
    private var salt: ByteArray = RelayCrypto.random(4)
    private var seq = 0L
    private var expiresAt = 0L
    private var readCount = 0
    @Volatile private var latest: Location? = null
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var lm: LocationManager? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSharing(erase = true); return START_NOT_STICKY }
            ACTION_EXTEND -> { extend(); return START_STICKY }
        }
        server = intent?.getStringExtra("server")?.trimEnd('/') ?: ""
        code = intent?.getStringExtra("code") ?: ""
        writeToken = intent?.getStringExtra("writeToken") ?: ""
        deleteToken = intent?.getStringExtra("deleteToken") ?: ""
        label = intent?.getStringExtra("label") ?: "My phone"
        precision = intent?.getStringExtra("precision") ?: "exact"
        ttlSec = intent?.getIntExtra("ttlSec", 3600) ?: 3600
        if (server.isEmpty() || code.isEmpty() || writeToken.isEmpty()) { stopSelf(); return START_NOT_STICKY }
        if (running) return START_STICKY // double-tap: never orphan a second room
        val gen = ++generation

        startForeground(42, notification("Starting encrypted sharing…"))
        running = true
        Thread {
            try {
                val d = RelayCrypto.deriveFromCode(code)
                derived = d
                val body = JSONObject()
                    .put("v", 2).put("lookupId", d.lookupId)
                    .put("readHash", RelayCrypto.sha256Hex(d.readToken))
                    .put("writeHash", RelayCrypto.sha256Hex(writeToken))
                    .put("deleteHash", RelayCrypto.sha256Hex(deleteToken))
                    .put("ttlSec", ttlSec).put("intervalSec", 10)
                if (!running || gen != generation) return@Thread // stopped during startup
                val (status, json) = http("POST", "$server/v2/rooms", null, body.toString())
                if (status !in 200..299) throw IllegalStateException(json.optString("e", "relay $status"))
                if (!running || gen != generation) {
                    // Stop was tapped while creating: erase the room we just made.
                    try { http("DELETE", "$server/v2/rooms/${d.lookupId}", deleteToken, null) } catch (e: Exception) {}
                    return@Thread
                }
                expiresAt = json.optLong("expiresAt", System.currentTimeMillis() + ttlSec * 1000L)
                handler.post {
                    startLocation()
                    updateNotification()
                    handler.postDelayed(publishLoop, 10000)
                }
            } catch (e: Exception) {
                handler.post {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(43, notification("Sharing failed: ${e.message}"))
                    stopSharing(erase = false)
                }
            }
        }.start()
        return START_STICKY
    }

    private val publishLoop = object : Runnable {
        override fun run() {
            if (!running) return
            if (System.currentTimeMillis() >= expiresAt && expiresAt > 0) {
                stopSharing(erase = false); return
            }
            publish()
            handler.postDelayed(this, 10000) // fixed 10s cadence, moved or not
        }
    }

    private fun startLocation() {
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            if (lm!!.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm!!.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000, 0f, this)
            if (lm!!.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm!!.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10000, 0f, this)
        } catch (e: SecurityException) { stopSharing(erase = true) }
    }

    override fun onLocationChanged(loc: Location) {
        val first = latest == null
        latest = loc
        if (first) publish()
    }
    @Deprecated("API 29") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) {}

    @Synchronized private fun publish() {
        val loc = latest ?: return
        val d = derived ?: return
        if (System.currentTimeMillis() - loc.time > 60_000) return // never republish stale as fresh
        Thread {
            try {
                val (lat, lng, snapAcc) = RelayCrypto.snap(loc.latitude, loc.longitude, precision)
                val exact = precision == "exact"
                val wire = synchronized(this) {
                    seq += 1 // atomic with encryption: nonce (salt+seq) can never repeat
                    RelayCrypto.encryptPoint(d, salt, RelayCrypto.Point(
                        lat, lng,
                        snapAcc ?: if (loc.hasAccuracy()) loc.accuracy.roundToInt() else 50,
                        label, loc.time, seq, precision,
                        if (exact && loc.hasAltitude()) loc.altitude else null,
                        if (exact && loc.hasSpeed()) loc.speed.toDouble() else null,
                        if (exact && loc.hasBearing()) loc.bearing.toDouble() else null,
                        batteryPct()))
                }
                val body = JSONObject().put("v", 2).put("seq", wire.seq)
                    .put("salt", wire.salt).put("sentAtBucket", wire.sentAtBucket)
                    .put("ct", wire.ct)
                val (status, json) = http("PUT", "$server/v2/rooms/${d.lookupId}/point",
                    writeToken, body.toString())
                if (status == 410 && json.optString("code") == "ended") { handler.post { stopSharing(erase = false) }; return@Thread }
                if (status in 200..299) {
                    readCount = json.optInt("readCount", readCount)
                    handler.post { updateNotification() }
                }
            } catch (e: Exception) { /* next cadence retries */ }
        }.start()
    }

    private fun batteryPct(): Int? = try {
        val bm = getSystemService(BatteryManager::class.java)
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .takeIf { it in 0..100 }
    } catch (e: Exception) { null }

    private fun extend() {
        val d = derived ?: return
        Thread {
            try {
                val (status, json) = http("POST", "$server/v2/rooms/${d.lookupId}/extend",
                    writeToken, JSONObject().put("ttlSec", 3600).toString())
                if (status in 200..299) {
                    expiresAt = json.optLong("expiresAt", expiresAt)
                    handler.post { updateNotification() }
                }
            } catch (e: Exception) {}
        }.start()
    }

    private fun http(method: String, url: String, token: String?, body: String?): Pair<Int, JSONObject> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("content-type", "application/json")
        if (token != null) conn.setRequestProperty("authorization", "Bearer $token")
        conn.connectTimeout = 10000; conn.readTimeout = 10000
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = conn.responseCode
        val text = try {
            (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: "{}"
        } catch (e: Exception) { "{}" }
        conn.disconnect()
        return status to try { JSONObject(text) } catch (e: Exception) { JSONObject() }
    }

    private fun notification(text: String): Notification {
        val channelId = "pingpoint-share"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Location sharing", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(this, 1,
            Intent(this, ShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(this, 2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("PingPoint is sharing your location (encrypted)")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop + erase", stopIntent).build())
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE) // code hidden on lock screen
            .build()
    }
    private fun updateNotification() {
        val mins = if (expiresAt > 0)
            ((expiresAt - System.currentTimeMillis()) / 60000).coerceAtLeast(0) else ttlSec / 60L
        getSystemService(NotificationManager::class.java).notify(42, notification(
            "Code $code · $mins min left · $readCount viewer reads · server cannot read your pin"))
    }

    private fun stopSharing(erase: Boolean) {
        running = false
        generation++ // any in-flight startup thread must abort + self-erase
        handler.removeCallbacks(publishLoop)
        try { lm?.removeUpdates(this) } catch (e: Exception) {}
        val d = derived
        if (erase && d != null && server.isNotEmpty()) {
            Thread {
                try { http("DELETE", "$server/v2/rooms/${d.lookupId}", deleteToken, null) }
                catch (e: Exception) {}
            }.start()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(publishLoop)
        try { lm?.removeUpdates(this) } catch (e: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.pingpoint.STOP_SHARING"
        const val ACTION_EXTEND = "app.pingpoint.EXTEND_SHARING"
    }
}
