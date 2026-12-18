package app.pingpoint

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.*
import android.location.*
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.*
import android.telephony.TelephonyManager
import android.text.InputType
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/**
 * PingPoint Advanced — native.
 * What native unlocks that the web version cannot:
 *  - GPS + network providers in parallel, Kalman-fused
 *  - GNSS satellite sky data (constellation, CN0, used-in-fix)
 *  - Cell tower detail (serving + neighbours, RSRP) — display only;
 *    Android gives no tower coordinates and no carrier triangulation
 *  - Wi-Fi + BLE scans with RSSI distance estimates, anchor trilateration
 *  - BLE beacon mode: this phone advertises, another phone ranges it
 *    for last-50-metres finding where GPS fails
 *  - Compass (rotation vector), barometer/step counter if the hardware has them
 *  - Background live sharing via a visible foreground service
 * Consent rule throughout: nothing leaves this phone unless Kodi taps it,
 * and sharing is always visible with a Stop button.
 */
class MainActivity : Activity(), LocationListener, SensorEventListener {

    private lateinit var status: TextView
    private lateinit var lm: LocationManager
    private val prefs by lazy { getSharedPreferences("pingpoint", MODE_PRIVATE) }
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }

    // location state
    private var rawFix: GeoMath.Fix? = null
    private var rawProvider = ""; private var rawAlt: Double? = null
    private var rawSpeed: Float? = null; private var rawBearing: Float? = null
    private var me: GeoMath.Fix? = null
    private var kfRef: Pair<Double, Double>? = null
    private var kfX: GeoMath.Kalman? = null; private var kfY: GeoMath.Kalman? = null
    private val pingFixes = mutableListOf<GeoMath.Fix>()
    private var pinging = false; private var tracking = false
    private val trail = mutableListOf<GeoMath.Fix>()
    private var target: Pair<Double, Double>? = null
    private var fenceRadius = 100.0; private var fenceInside: Boolean? = null

    // sensors / radios
    private var gnssText = "GNSS: waiting for first fix…"
    private var compassDeg: Double? = null
    private var pressureHpa: Double? = null
    private var steps: Long? = null; private var stepsBase: Long? = null
    private var cellText = "Cell: tap Refresh cell"
    private var wifiText = "Wi-Fi: tap Scan Wi-Fi"
    private var bleText = "BLE: tap Scan BLE"
    private val wifiSeen = mutableMapOf<String, Pair<Int, String>>() // BSSID -> (RSSI, SSID)
    private val bleSeen = mutableMapOf<String, Triple<String, Int, Long>>()
    private var bleScanning = false; private var beaconOn = false
    private var relayText = ""

    private lateinit var targetInput: EditText
    private lateinit var anchorBssid: EditText
    private lateinit var anchorCoords: EditText
    private lateinit var serverInput: EditText
    private lateinit var joinCodeInput: EditText
    private lateinit var relayLabelInput: EditText
    private var watching = false
    private var watchLastSeq = 0L
    private lateinit var radar: RadarView
    private lateinit var sky: SkyView
    private lateinit var durationSpinner: Spinner
    private lateinit var precisionSpinner: Spinner
    private lateinit var fingerprintInput: EditText
    private var satsUsed = 0
    private var lastShareCode: String? = null
    private var otherPin: Pair<Double, Double>? = null
    private val otherTrail = mutableListOf<GeoMath.Fix>()
    private var otherLabel = "Their phone"
    private var followOther = true
    private var otherAlerts = true
    private var otherWasMoving = false
    private var otherArrivalInside: Boolean? = null
    private var otherAlertAnchor: GeoMath.Fix? = null
    private var otherLastAlertAt = 0L
    private lateinit var followOtherBtn: Button
    private lateinit var otherAlertsBtn: Button
    private lateinit var arrivalRadiusInput: EditText

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { readWifiResults() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        buildUi()
        restoreInputs()
        ensurePermissions()
        registerGnss()
        registerSensors()
        try { registerReceiver(wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)) }
        catch (e: Exception) {}
        updateUi()
    }

    override fun onDestroy() {
        try { unregisterReceiver(wifiReceiver) } catch (e: Exception) {}
        stopBleScan(); stopBeacon()
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        super.onDestroy()
    }

    /* ---------------- UI ---------------- */
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 15f; setTextColor(Color.WHITE)
        setPadding(0, dp(16), 0, dp(4)); typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun btn(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text; textSize = 15f
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }
    private fun input(hint: String, numeric: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint; textSize = 15f; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or
            InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(32))
            setBackgroundColor(Color.parseColor("#0d1117"))
        }
        root.addView(TextView(this).apply {
            text = "📍 PingPoint Advanced v2.1.0"; textSize = 24f; setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "GPS + network + satellites + cell + Wi-Fi + BLE, fused on this phone. " +
                "A number alone can never produce a pin — the pin comes from the phone itself, " +
                "and only when its owner taps Allow / Share."
            textSize = 13f; setTextColor(Color.LTGRAY); setPadding(0, dp(4), 0, dp(8))
        })

        // ---- Instructions (bordered card, toggle; open on first run) ----
        val firstRun = !prefs.getBoolean("seenInstructions", false)
        val instructionsBody = TextView(this).apply {
            text = INSTRUCTIONS
            textSize = 14f; setTextColor(Color.parseColor("#c9d1d9"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#161b22"))
                setStroke(dp(2), Color.parseColor("#3A4A5C"))
                cornerRadius = dp(8).toFloat()
            }
            visibility = if (firstRun) View.VISIBLE else View.GONE
        }
        root.addView(row(
            btn("📖 Instructions — tap to show / hide") {
                instructionsBody.visibility =
                    if (instructionsBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                prefs.edit().putBoolean("seenInstructions", true).apply()
            }
        ))
        root.addView(instructionsBody)
        status = TextView(this).apply {
            textSize = 14f; setTextColor(Color.parseColor("#c9d1d9"))
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(Color.parseColor("#161b22")); setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(status)
        root.addView(label("Radar — you, target, your trail, their trail (no tiles leave the phone)"))
        radar = RadarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(340))
        }
        root.addView(radar)
        root.addView(label("GNSS sky plot"))
        sky = SkyView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(300))
        }
        root.addView(sky)

        root.addView(label("Ping + tracking"))
        root.addView(row(
            btn("📡 Ping") { startPing() },
            btn("▶ Track") { toggleTracking() }
        ))
        root.addView(row(
            btn("🔗 Share ping") { sharePing() },
            btn("🆘 SOS text") { sos() }
        ))
        root.addView(row(
            btn("⬇ GPX trail") { shareGpx() },
            btn("Clear trail") { trail.clear(); updateUi() }
        ))

        root.addView(label("Guide to a specific place + geofence"))
        targetInput = input("Target lat, lng  e.g. 34.7304, -86.5861")
        root.addView(targetInput)
        root.addView(row(
            btn("🎯 Set target") { setTargetFromInput() },
            btn("Target = my pin") {
                me?.let { target = it.lat to it.lng
                    targetInput.setText("%.6f, %.6f".format(it.lat, it.lng)); saveInputs(); updateUi() }
            }
        ))

        root.addView(label("Radios — cell / Wi-Fi / BLE"))
        root.addView(row(
            btn("📶 Refresh cell") { readCell() },
            btn("🛜 Scan Wi-Fi") { scanWifi() }
        ))
        root.addView(row(
            btn("🔵 Scan BLE") { toggleBleScan() },
            btn("📣 Beacon mode") { toggleBeacon() }
        ))

        fingerprintInput = input("Place name for Wi-Fi fingerprint (Home, Gate…)")
        root.addView(fingerprintInput)
        root.addView(row(
            btn("💾 Fingerprint place") { saveFingerprint() },
            btn("📍 Recognize place") { recognizePlace() }
        ))

        root.addView(label("Wi-Fi anchor trilateration (indoor positioning)"))
        anchorBssid = input("Anchor router BSSID  e.g. aa:bb:cc:dd:ee:ff")
        anchorCoords = input("Anchor lat, lng (where that router sits)")
        root.addView(anchorBssid); root.addView(anchorCoords)
        root.addView(row(
            btn("💾 Save anchor") { saveAnchor() },
            btn("🧮 Solve from Wi-Fi") { solveFromWifi() }
        ))

        root.addView(label("Track a phone — live share / watch, end-to-end encrypted"))
        root.addView(TextView(this).apply {
            text = "Track another phone with its owner's permission: they tap Create code + share " +
                "and send you the code; you tap Watch code. Their trail, speed, distance and ETA " +
                "are calculated on this phone only. The server cannot read the location. Sharing " +
                "is visible on their phone, expires, and Stop + erase deletes the pin."
            textSize = 13f; setTextColor(Color.LTGRAY); setPadding(0, dp(2), 0, dp(6))
        })
        serverInput = input("Relay URL  https://pingpoint-relay.…workers.dev")
        relayLabelInput = input("Your label (inside the encryption)")
        joinCodeInput = input("Watch: enter their code XXXX-XXXX-XXXX")
        root.addView(serverInput); root.addView(relayLabelInput); root.addView(joinCodeInput)
        durationSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Share 15 minutes", "Share 1 hour", "Share 4 hours", "Share 12 hours"))
            setSelection(1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        precisionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Exact pin", "~100 m area", "~1 km area"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        root.addView(row(durationSpinner, precisionSpinner))
        root.addView(row(
            btn("🔗 Share my code") { shareCode() }
        ))
        root.addView(row(
            btn("🔐 Create code + share") { startLiveShare() },
            btn("⏹ Stop + erase") { stopLiveShare() }
        ))
        root.addView(row(
            btn("👀 Watch code") { toggleWatch() },
            btn("⏱ Extend 1h") {
                startService(Intent(this, ShareService::class.java)
                    .setAction(ShareService.ACTION_EXTEND))
                toast("Extend sent (max 24h from creation)")
            }
        ))
        arrivalRadiusInput = input("Arrival alert radius metres (default 100)", numeric = true)
        arrivalRadiusInput.setText("100")
        root.addView(arrivalRadiusInput)
        followOtherBtn = btn("🧭 Follow them: ON") {
            followOther = !followOther
            followOtherBtn.text = "🧭 Follow them: ${if (followOther) "ON" else "OFF"}"
            if (followOther) otherPin?.let { target = it
                targetInput.setText("%.6f, %.6f".format(it.first, it.second)) }
            updateUi()
        }
        otherAlertsBtn = btn("🔔 Move/arrival alerts: ON") {
            otherAlerts = !otherAlerts
            otherAlertsBtn.text = "🔔 Move/arrival alerts: ${if (otherAlerts) "ON" else "OFF"}"
            updateUi()
        }
        root.addView(row(followOtherBtn, otherAlertsBtn))
        root.addView(row(
            btn("⬇ Their GPX trail") { shareOtherGpx() },
            btn("Clear their trail") { clearOtherTrail(); updateUi() }
        ))
        root.addView(row(
            btn("Permissions") { ensurePermissions(force = true) }
        ))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0d1117")); addView(root)
        })
    }

    private fun restoreInputs() {
        targetInput.setText(prefs.getString("target", ""))
        serverInput.setText(prefs.getString("server", ""))
        relayLabelInput.setText(prefs.getString("relayLabel", "My phone"))
        // join code is a secret: never persisted
        parseCoords(targetInput.text.toString())?.let { target = it }
    }
    private fun saveInputs() {
        prefs.edit().putString("target", targetInput.text.toString())
            .putString("server", serverInput.text.toString())
            .putString("relayLabel", relayLabelInput.text.toString())
            .apply()
    }
    private fun parseCoords(s: String): Pair<Double, Double>? {
        val m = Regex("""(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)""").find(s) ?: return null
        val lat = m.groupValues[1].toDouble(); val lng = m.groupValues[2].toDouble()
        return if (lat in -90.0..90.0 && lng in -180.0..180.0) lat to lng else null
    }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun beep() { try { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (e: Exception) {} }
    private fun buzz(pattern: LongArray) {
        try {
            val v = getSystemService(Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= 26)
                v.vibrate(VibrationEffect.createWaveform(pattern, -1))
            else @Suppress("DEPRECATION") v.vibrate(pattern, -1)
        } catch (e: Exception) {}
    }

    private fun ensurePermissions(force: Boolean = false) {
        val wanted = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 31) {
            wanted.add(Manifest.permission.BLUETOOTH_SCAN)
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
            wanted.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty() && (force || !prefs.getBoolean("askedPerms", false))) {
            prefs.edit().putBoolean("askedPerms", true).apply()
            requestPermissions(missing.toTypedArray(), 7)
        }
    }
    private fun hasFineLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /* ---------------- location: ping, track, Kalman fusion ---------------- */
    private fun startLocationUpdates() {
        if (!hasFineLocation()) { ensurePermissions(force = true); toast("Allow location first"); return }
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0f, this)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000, 0f, this)
        } catch (e: SecurityException) { toast("Location permission denied") }
    }
    private fun startPing() {
        pingFixes.clear(); pinging = true; kfRef = null
        startLocationUpdates(); readCell()
        toast("Pinging — collecting GPS + network fixes…")
        Handler(Looper.getMainLooper()).postDelayed({
            if (pinging) { pinging = false; if (!tracking) try { lm.removeUpdates(this) } catch (e: Exception) {}
                GeoMath.combineFixes(pingFixes)?.let { me = it }; beep(); buzz(longArrayOf(0, 120, 80, 120)); updateUi() }
        }, 12000)
    }
    private fun toggleTracking() {
        tracking = !tracking
        if (tracking) { kfRef = null; startLocationUpdates(); toast("Tracking — trail recording on this phone") }
        else if (!pinging) try { lm.removeUpdates(this) } catch (e: Exception) {}
        updateUi()
    }

    override fun onLocationChanged(loc: Location) {
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 50.0
        rawFix = GeoMath.Fix(loc.latitude, loc.longitude, acc, loc.time,
            if (loc.hasAltitude()) loc.altitude else null,
            if (loc.hasSpeed()) loc.speed else null)
        rawProvider = loc.provider ?: "?"
        rawAlt = if (loc.hasAltitude()) loc.altitude else null
        rawSpeed = if (loc.hasSpeed()) loc.speed else null
        rawBearing = if (loc.hasBearing()) loc.bearing else null

        if (pinging) {
            pingFixes.add(rawFix!!)
            GeoMath.combineFixes(pingFixes)?.let { me = it }
            beep()
            if (pingFixes.size >= 8) pinging = false
        }
        // Kalman fusion in local metres, whatever the mode
        if (kfRef == null) {
            kfRef = loc.latitude to loc.longitude
            kfX = GeoMath.Kalman(0.0, acc * acc); kfY = GeoMath.Kalman(0.0, acc * acc)
        } else {
            val (ex, ey) = GeoMath.toENU(loc.latitude, loc.longitude, kfRef!!.first, kfRef!!.second)
            val mv = max(9.0, acc * acc)
            kfX?.step(ex, mv); kfY?.step(ey, mv)
        }
        if (tracking && kfX != null && kfY != null && kfRef != null) {
            val (sLat, sLng) = GeoMath.fromENU(kfX!!.x, kfY!!.x, kfRef!!.first, kfRef!!.second)
            val pt = GeoMath.Fix(sLat, sLng, max(3.0, sqrt(max(kfX!!.p, kfY!!.p))),
                loc.time, rawAlt, rawSpeed)
            me = pt
            val prev = trail.lastOrNull()
            if (prev == null || GeoMath.haversineM(prev.lat, prev.lng, pt.lat, pt.lng) > 2 ||
                loc.time - prev.at > 10000) trail.add(pt)
        }
        checkFence()
        updateUi()
    }
    @Deprecated("API 29") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) { toast("Provider off: $p — turn Location on") }

    private fun setTargetFromInput() {
        val c = parseCoords(targetInput.text.toString())
        if (c == null) { toast("Paste target as lat, lng"); return }
        target = c; fenceInside = null; saveInputs(); beep(); updateUi()
    }
    private fun checkFence() {
        val t = target ?: return; val m = me ?: return
        val d = GeoMath.haversineM(m.lat, m.lng, t.first, t.second)
        val inside = d <= fenceRadius
        if (fenceInside != null && inside != fenceInside) {
            beep(); buzz(if (inside) longArrayOf(0, 200, 100, 200) else longArrayOf(0, 400))
            toast(if (inside) "🟢 Entered ${fenceRadius.toInt()} m fence" else "⚪ Left the fence")
        }
        fenceInside = inside
    }

    /* ---------------- GNSS satellites ---------------- */
    private fun registerGnss() {
        try {
            lm.registerGnssStatusCallback(object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    var used = 0; var cn0Sum = 0.0; val constellations = mutableMapOf<String, Int>()
                    for (i in 0 until status.satelliteCount) {
                        if (status.usedInFix(i)) { used++; cn0Sum += status.getCn0DbHz(i) }
                        val name = when (status.getConstellationType(i)) {
                            GnssStatus.CONSTELLATION_GPS -> "GPS"
                            GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
                            GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
                            GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
                            GnssStatus.CONSTELLATION_QZSS -> "QZSS"
                            GnssStatus.CONSTELLATION_IRNSS -> "IRNSS"
                            GnssStatus.CONSTELLATION_SBAS -> "SBAS"
                            else -> "?"
                        }
                        constellations[name] = (constellations[name] ?: 0) + 1
                    }
                    satsUsed = used
                    sky.sats = (0 until status.satelliteCount).map { i ->
                        SkyView.Sat(status.getAzimuthDegrees(i), status.getElevationDegrees(i),
                            status.usedInFix(i), status.getCn0DbHz(i),
                            status.getConstellationType(i).toString())
                    }
                    sky.invalidate()
                    gnssText = "GNSS: ${status.satelliteCount} satellites seen, $used used in fix" +
                        (if (used > 0) ", avg CN0 %.1f dB-Hz".format(cn0Sum / used) else "") +
                        "\n  " + constellations.entries.joinToString(" · ") { "${it.key} ${it.value}" }
                    updateUi()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) { gnssText = "GNSS: unavailable (${e.message})" }
    }

    /* ---------------- sensors: compass, barometer, steps (probed) ---------------- */
    private fun registerSensors() {
        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            ?: run { pressureHpa = null }
        sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }
    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val r = FloatArray(9); val o = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(r, e.values)
                SensorManager.getOrientation(r, o)
                compassDeg = (Math.toDegrees(o[0].toDouble()) + 360) % 360
            }
            Sensor.TYPE_PRESSURE -> pressureHpa = e.values[0].toDouble()
            Sensor.TYPE_STEP_COUNTER -> {
                val total = e.values[0].toLong()
                if (stepsBase == null) stepsBase = total
                steps = total - (stepsBase ?: total)
            }
        }
        // compass updates constantly; only repaint when a fix exists to avoid churn
        if (me != null && e.sensor.type != Sensor.TYPE_ROTATION_VECTOR) updateUi()
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /* ---------------- cell towers (display only) ---------------- */
    private fun readCell() {
        if (!hasFineLocation()) { cellText = "Cell: needs location permission"; updateUi(); return }
        try {
            val tm = getSystemService(TelephonyManager::class.java)
            val cells = tm.allCellInfo ?: emptyList()
            if (cells.isEmpty()) { cellText = "Cell: none reported (Location must be ON)"; updateUi(); return }
            cellText = "Cell towers (${cells.size}):\n" + cells.take(6).joinToString("\n") { ci ->
                val kind = ci.javaClass.simpleName.replace("CellInfo", "")
                val dbm = try { ci.cellSignalStrength.dbm } catch (e: Exception) { Int.MAX_VALUE }
                val id = ci.toString()
                    .replace(Regex(".*?(mMcc=\\S+|mMccString=\\S+)"), "$1")
                    .take(110)
                "  ${if (ci.isRegistered) "★ serving" else "  neighbour"} $kind " +
                    (if (dbm != Int.MAX_VALUE) "$dbm dBm " else "") + id
            } + "\n  (Android gives no tower coordinates — no carrier triangulation.)"
        } catch (e: Exception) { cellText = "Cell: ${e.message}" }
        updateUi()
    }

    /* ---------------- Wi-Fi scan + anchors ---------------- */
    private fun scanWifi() {
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION") val started = wm.startScan()
            wifiText = if (started) "Wi-Fi: scanning… (Android allows 4 scans / 2 min)"
                       else "Wi-Fi: scan throttled by Android — showing last results"
            if (!started) readWifiResults() else updateUi()
        } catch (e: Exception) { wifiText = "Wi-Fi: ${e.message}"; updateUi() }
    }
    private fun readWifiResults() {
        if (!hasFineLocation()) { wifiText = "Wi-Fi: needs location permission"; updateUi(); return }
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION") val results = wm.scanResults ?: emptyList()
            wifiSeen.clear()
            results.forEach { wifiSeen[it.BSSID.lowercase()] = it.level to (it.SSID ?: "") }
            wifiText = "Wi-Fi (${results.size} networks, nearest first):\n" +
                results.sortedByDescending { it.level }.take(8).joinToString("\n") {
                    "  ${it.level} dBm ~${"%.1f".format(GeoMath.rssiToDistance(it.level.toDouble(), -40.0, 2.7))} m  " +
                    "${it.SSID?.take(24)}  ${it.BSSID}  ${it.frequency} MHz"
                }
        } catch (e: Exception) { wifiText = "Wi-Fi: ${e.message}" }
        updateUi()
    }
    private fun loadAnchors(): MutableMap<String, Pair<Double, Double>> {
        val map = mutableMapOf<String, Pair<Double, Double>>()
        (prefs.getString("anchors", "") ?: "").lines().forEach { line ->
            val parts = line.split("|")
            if (parts.size == 3) map[parts[0]] = parts[1].toDouble() to parts[2].toDouble()
        }
        return map
    }
    private fun saveAnchor() {
        val bssid = anchorBssid.text.toString().trim().lowercase()
        val c = parseCoords(anchorCoords.text.toString())
        if (bssid.isEmpty() || c == null) { toast("Enter anchor BSSID + its lat, lng"); return }
        val anchors = loadAnchors(); anchors[bssid] = c
        prefs.edit().putString("anchors",
            anchors.entries.joinToString("\n") { "${it.key}|${it.value.first}|${it.value.second}" }).apply()
        toast("Anchor saved (${anchors.size} total). Save 3+ around the area, then Scan Wi-Fi → Solve.")
        updateUi()
    }
    private fun solveFromWifi() {
        val saved = loadAnchors()
        val anchors = saved.mapNotNull { (bssid, pos) ->
            wifiSeen[bssid]?.let { (rssi, _) ->
                GeoMath.Anchor(pos.first, pos.second, GeoMath.rssiToDistance(rssi.toDouble(), -40.0, 2.7)) }
        }
        val sol = GeoMath.trilaterate(anchors)
        relayText = if (sol == null)
            "🧮 Trilateration: need 3+ saved anchors visible in the last Wi-Fi scan " +
            "(have ${anchors.size} visible of ${saved.size} saved). Scan Wi-Fi first."
        else "🧮 Wi-Fi trilateration: %.6f, %.6f\n  residual RMS %.1f m from %d anchors%s".format(
            sol.lat, sol.lng, sol.rms, sol.n,
            me?.let { "\n  GPS pin is ${GeoMath.fmtDist(GeoMath.haversineM(it.lat, it.lng, sol.lat, sol.lng))} from this" } ?: "")
        if (sol != null) { beep(); buzz(longArrayOf(0, 120, 80, 120)) }
        updateUi()
    }

    /* ---------------- BLE scan + beacon mode ---------------- */
    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val addr = result.device.address
            val name = try { result.device.name ?: "" } catch (e: SecurityException) { "" }
            val isBeacon = result.scanRecord?.serviceUuids?.any { it.uuid == BEACON_UUID } == true
            bleSeen[addr] = Triple(if (isBeacon) "📣 PingPoint beacon" else name,
                result.rssi, System.currentTimeMillis())
            renderBle()
        }
        override fun onScanFailed(error: Int) {
            bleText = "BLE scan failed (code $error) — Bluetooth + Location must be ON"; updateUi()
        }
    }
    private fun renderBle() {
        val fresh = bleSeen.entries.filter { System.currentTimeMillis() - it.value.third < 30000 }
            .sortedByDescending { it.value.second }
        bleText = "BLE (${fresh.size} devices, nearest first):\n" + fresh.take(8).joinToString("\n") {
            "  ${it.value.second} dBm ~${"%.1f".format(GeoMath.rssiToDistance(it.value.second.toDouble()))} m  " +
            "${it.value.first.take(26)}  ${it.key}"
        } + "\n  (RSSI distance is an estimate — walls skew it 2–3×.)"
        updateUi()
    }
    private fun toggleBleScan() {
        if (bleScanning) { stopBleScan(); bleText += "\n  (scan stopped)"; updateUi(); return }
        try {
            val bm = getSystemService(BluetoothManager::class.java)
            val scanner = bm.adapter?.bluetoothLeScanner
            if (scanner == null) { bleText = "BLE: Bluetooth is OFF"; updateUi(); return }
            bleSeen.clear()
            scanner.startScan(null, ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bleCallback)
            bleScanning = true; bleText = "BLE: scanning…"; updateUi()
            Handler(Looper.getMainLooper()).postDelayed({ if (bleScanning) { stopBleScan(); renderBle() } }, 20000)
        } catch (e: Exception) { bleText = "BLE: ${e.message}"; updateUi() }
    }
    private fun stopBleScan() {
        if (!bleScanning) return
        bleScanning = false
        try {
            getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
                ?.stopScan(bleCallback)
        } catch (e: Exception) {}
    }
    private var advertiser: BluetoothLeAdvertiser? = null
    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) {
            relayText = "📣 Beacon ON — this phone is advertising as a PingPoint beacon.\n" +
                "  Another phone running PingPoint → Scan BLE can range it by signal strength\n" +
                "  for last-50-metres finding. Tap Beacon mode again to stop."
            updateUi()
        }
        override fun onStartFailure(error: Int) {
            beaconOn = false
            relayText = "📣 Beacon failed (code $error) — Bluetooth must be ON"; updateUi()
        }
    }
    private fun toggleBeacon() {
        if (beaconOn) { stopBeacon(); relayText = "📣 Beacon OFF"; updateUi(); return }
        try {
            val bm = getSystemService(BluetoothManager::class.java)
            advertiser = bm.adapter?.bluetoothLeAdvertiser
            if (advertiser == null) { relayText = "📣 Beacon: Bluetooth OFF or advertising unsupported"; updateUi(); return }
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false).build()
            val data = AdvertiseData.Builder()
                .addServiceUuid(ParcelUuid(BEACON_UUID))
                .setIncludeDeviceName(false).build()
            advertiser?.startAdvertising(settings, data, advertiseCallback)
            beaconOn = true
        } catch (e: Exception) { relayText = "📣 Beacon: ${e.message}"; updateUi() }
    }
    private fun stopBeacon() {
        if (!beaconOn) return
        beaconOn = false
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (e: Exception) {}
    }

    /* ---------------- share / SOS / GPX ---------------- */
    private fun sharePing() {
        val m = me ?: run { toast("Ping first"); return }
        val text = "📍 My location: %.6f, %.6f (±%d m)\nhttps://www.google.com/maps?q=%f,%f"
            .format(m.lat, m.lng, m.acc.roundToInt(), m.lat, m.lng)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, "Share my ping"))
    }
    private fun sos() {
        val m = me ?: run { toast("Ping first so the SOS has your exact location"); return }
        buzz(longArrayOf(0, 300, 100, 300, 100, 300))
        val text = "SOS — I need help. My exact location: %.6f, %.6f (±%d m) " +
            "https://www.google.com/maps?q=%f,%f".format(m.lat, m.lng, m.acc.roundToInt(), m.lat, m.lng)
        startActivity(Intent(Intent.ACTION_SENDTO,
            android.net.Uri.parse("sms:?&body=" + android.net.Uri.encode(text))))
    }
    private fun shareGpx() {
        if (trail.size < 2) { toast("Track a trail first (▶ Track, walk, stop)"); return }
        val gpx = GeoMath.gpxExport(trail, "PingPoint track")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/gpx+xml"
            putExtra(Intent.EXTRA_TEXT, gpx)
            putExtra(Intent.EXTRA_SUBJECT, "pingpoint-track.gpx")
        }, "Export GPX trail"))
    }

    private fun shareOtherGpx() {
        if (otherTrail.size < 2) { toast("Watch their phone first — trail needs 2+ points"); return }
        val gpx = GeoMath.gpxExport(otherTrail, "$otherLabel track")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/gpx+xml"
            putExtra(Intent.EXTRA_TEXT, gpx)
            putExtra(Intent.EXTRA_SUBJECT, "pingpoint-their-track.gpx")
        }, "Export their GPX trail"))
    }
    private fun clearOtherTrail() {
        otherTrail.clear(); otherWasMoving = false; otherArrivalInside = null
        otherAlertAnchor = null
    }
    private fun otherReference(): Pair<Double, Double>? =
        me?.let { it.lat to it.lng } ?: target
    private fun recordOtherPoint(point: RelayCrypto.Point) {
        otherLabel = point.label.ifBlank { "Their phone" }
        val fix = GeoMath.Fix(point.lat, point.lng, point.acc.toDouble(), point.ts,
            point.alt, point.spd?.toFloat(), point.hdg, point.battery, point.seq)
        if (!GeoMath.appendTrackPoint(otherTrail, fix)) return
        if (otherAlertAnchor == null) otherAlertAnchor = fix
        val ref = otherReference()
        val stats = GeoMath.trackStats(otherTrail, ref?.first, ref?.second)
        if (otherAlerts && otherTrail.size > 1) {
            val now = System.currentTimeMillis()
            val anchor = otherAlertAnchor
            when {
                stats.moving && !otherWasMoving && now - otherLastAlertAt > 60000 -> {
                    otherLastAlertAt = now; otherAlertAnchor = fix
                    beep(); buzz(longArrayOf(0, 200, 100, 200))
                    toast("🏃 $otherLabel started moving at %.1f mph"
                        .format((stats.currentSpeedMps ?: 0.0) * 2.23694))
                }
                anchor != null && GeoMath.haversineM(anchor.lat, anchor.lng, fix.lat, fix.lng) >= 100 &&
                    now - otherLastAlertAt > 60000 -> {
                    otherLastAlertAt = now; otherAlertAnchor = fix
                    beep(); buzz(longArrayOf(0, 200, 100, 200))
                    toast("📍 $otherLabel moved at least 100 metres")
                }
            }
            val distRef = stats.distanceToReferenceM
            if (ref != null && distRef != null) {
                val radius = arrivalRadiusInput.text.toString().toDoubleOrNull()
                    ?.coerceIn(25.0, 5000.0) ?: 100.0
                val inside = distRef <= radius
                if (inside && otherArrivalInside != true) {
                    beep(); buzz(longArrayOf(0, 300, 100, 300))
                    toast("✅ $otherLabel is within ${radius.roundToInt()} m of " +
                        if (me != null) "you" else "your target")
                }
                otherArrivalInside = inside
            }
        }
        otherWasMoving = stats.moving
    }

    /* ---------------- encrypted relay v2 ---------------- */
    private fun startLiveShare() {
        saveInputs()
        val server = serverInput.text.toString().trim().trimEnd('/')
        if (!server.startsWith("https://")) { toast("Relay URL must start with https://"); return }
        if (!hasFineLocation()) { ensurePermissions(force = true); return }
        val code = RelayCrypto.generateCode()
        lastShareCode = code
        val ttlSec = listOf(900, 3600, 14400, 43200)[durationSpinner.selectedItemPosition]
        val precision = listOf("exact", "100m", "1km")[precisionSpinner.selectedItemPosition]
        val writeToken = RelayCrypto.b64url(RelayCrypto.random(32))
        val deleteToken = RelayCrypto.b64url(RelayCrypto.random(32))
        val intent = Intent(this, ShareService::class.java)
            .putExtra("server", server).putExtra("code", code)
            .putExtra("writeToken", writeToken).putExtra("deleteToken", deleteToken)
            .putExtra("label", relayLabelInput.text.toString().trim().ifEmpty { "My phone" })
            .putExtra("precision", precision).putExtra("ttlSec", ttlSec)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        relayText = "🔐 Sharing starting (encrypted) — your code:\n" +
            "  $code\n" +
            "  Give it only to who should watch. Expires in ${ttlSec / 60} min, precision $precision.\n" +
            "  Watch the notification: Stop + erase ends it instantly."
        beep(); buzz(longArrayOf(0, 120, 80, 120)); updateUi()
    }
    private fun stopLiveShare() {
        startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP))
        relayText = "⏹ Sharing stopped, pin erase sent. The code no longer works."
        updateUi()
    }
    private fun toggleWatch() {
        if (watching) {
            watching = false
            relayText = "⏹ Stopped watching. Their trail is kept for GPX export until you clear it."
            updateUi(); return
        }
        saveInputs()
        val server = serverInput.text.toString().trim().trimEnd('/')
        val code = RelayCrypto.normalizeCode(joinCodeInput.text.toString())
        if (!server.startsWith("https://")) { toast("Relay URL must start with https://"); return }
        if (code == null) { toast("That code is not valid — check for typos"); return }
        watching = true; watchLastSeq = 0
        clearOtherTrail(); otherPin = null
        relayText = "👀 Deriving keys from code (a second)…"; updateUi()
        Thread {
            try {
                val derived = RelayCrypto.deriveFromCode(code)
                while (watching) {
                    try {
                        val conn = URL("$server/v2/rooms/${derived.lookupId}/point")
                            .openConnection() as HttpURLConnection
                        conn.setRequestProperty("authorization", "Bearer ${derived.readToken}")
                        if (watchLastSeq > 0) conn.setRequestProperty("if-none-match", watchLastSeq.toString())
                        conn.connectTimeout = 10000; conn.readTimeout = 10000
                        val status = conn.responseCode
                        if (status == 200) {
                            val j = JSONObject(conn.inputStream.bufferedReader().readText())
                            val wire = RelayCrypto.Wire(j.getLong("seq"), j.getString("salt"),
                                j.getLong("sentAtBucket"), j.getString("ct"))
                            val point = RelayCrypto.decryptPoint(derived, wire)
                            if (point.seq > watchLastSeq) {
                                watchLastSeq = point.seq
                                runOnUiThread {
                                    otherPin = point.lat to point.lng
                                    recordOtherPoint(point)
                                    if (followOther) {
                                        target = point.lat to point.lng
                                        targetInput.setText("%.6f, %.6f".format(point.lat, point.lng))
                                    }
                                    relayText = "👀 ${point.label}: %.6f, %.6f ±%d m (%s)\n".format(
                                        point.lat, point.lng, point.acc, point.precision) +
                                        (point.spd?.let { "  Speed %.1f mph".format(it * 2.23694) } ?: "") +
                                        (point.hdg?.let { " · heading ${GeoMath.compass(it)} (${it.roundToInt()}°)" } ?: "") +
                                        (point.battery?.let { " · 🔋 $it%" } ?: "") +
                                        if (followOther) "\n  Following them — guide + radar point at their pin."
                                        else "\n  Follow is OFF — your target was left unchanged."
                                    beep(); updateUi()
                                }
                            }
                        } else if (status == 410) {
                            val errBody = try { conn.errorStream?.bufferedReader()?.readText() ?: "" } catch (e: Exception) { "" }
                            if (!errBody.contains("\"ended\"")) {
                                runOnUiThread {
                                    relayText = "👀 Pin went stale — sharer may have lost GPS. Still watching…"
                                    updateUi()
                                }
                            } else {
                            watching = false
                            runOnUiThread {
                                relayText = "Sharing ended — the pin was erased or expired."
                                updateUi()
                            }
                            }
                        } else if (status == 404) {
                            runOnUiThread {
                                relayText = "👀 No live point yet — wrong code, or they have not started."
                                updateUi()
                            }
                        }
                        conn.disconnect()
                    } catch (e: Exception) {
                        runOnUiThread {
                            relayText = "👀 Relay unreachable: ${e.message}"
                            updateUi()
                        }
                    }
                    var slept = 0
                    while (watching && slept < 5000) { Thread.sleep(500); slept += 500 }
                }
            } catch (e: Exception) {
                watching = false
                runOnUiThread { relayText = "👀 ${e.message}"; updateUi() }
            }
        }.start()
    }


    private fun shareCode() {
        val code = lastShareCode ?: run { toast("Start sharing first — then share the code"); return }
        val server = serverInput.text.toString().trim()
        val text = "Watch my live location on PingPoint (end-to-end encrypted).\n" +
            "Relay URL: $server\nCode: $code\n" +
            "Open PingPoint, paste the relay URL, enter the code, tap Watch. " +
            "Anyone with this code can watch until it expires."
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, "Share my PingPoint code"))
    }
    /* Wi-Fi fingerprint: remember which routers are visible at a place and how
       strong, then recognize the place later from a fresh scan. On-phone only. */
    private fun saveFingerprint() {
        val name = fingerprintInput.text.toString().trim()
        if (name.isEmpty()) { toast("Name the place first"); return }
        if (wifiSeen.isEmpty()) { toast("Scan Wi-Fi first"); return }
        val lines = (prefs.getString("fingerprints", "") ?: "").lines()
            .filter { it.isNotBlank() && !it.startsWith("$name|") }.toMutableList()
        wifiSeen.entries.sortedByDescending { it.value.first }.take(20).forEach {
            lines.add("$name|${it.key}|${it.value.first}")
        }
        prefs.edit().putString("fingerprints", lines.joinToString("\n")).apply()
        relayText = "💾 Fingerprinted \"$name\" from ${minOf(20, wifiSeen.size)} routers."
        beep(); updateUi()
    }
    private fun recognizePlace() {
        if (wifiSeen.isEmpty()) { toast("Scan Wi-Fi first"); return }
        val saved = mutableMapOf<String, MutableMap<String, Int>>()
        (prefs.getString("fingerprints", "") ?: "").lines().forEach { line ->
            val parts = line.split("|")
            if (parts.size == 3) saved.getOrPut(parts[0]) { mutableMapOf() }[parts[1]] =
                parts[2].toIntOrNull() ?: -100
        }
        if (saved.isEmpty()) { toast("No fingerprints saved yet"); return }
        val scored = saved.map { (name, routers) ->
            var score = 0.0; var matched = 0
            routers.forEach { (bssid, rssi) ->
                wifiSeen[bssid]?.let { (nowRssi, _) ->
                    matched++
                    score += maxOf(0.0, 1.0 - kotlin.math.abs(nowRssi - rssi) / 40.0)
                }
            }
            Triple(name, if (routers.isEmpty()) 0.0 else score / routers.size, matched)
        }.sortedByDescending { it.second }
        relayText = "📍 Place recognition:\n" + scored.take(4).joinToString("\n") {
            "  ${it.first}: ${(it.second * 100).toInt()}% match (${it.third} routers seen)"
        } + if (scored.first().second > 0.5) "\n  → You are most likely at ${scored.first().first}."
            else "\n  → No strong match — somewhere new?"
        beep(); updateUi()
    }

    /* ---------------- status readout ---------------- */
    private fun updateUi() {
        if (!::status.isInitialized) return
        val sb = StringBuilder()
        val m = me
        if (m == null) {
            sb.append("No pin yet — tap 📡 Ping, tap Allow.\n")
        } else {
            val ageS = if (m.at > 0) (System.currentTimeMillis() - m.at) / 1000 else 0
            sb.append("📍 %.6f, %.6f  ±%d m (95%% ±%d m)%s\n".format(
                m.lat, m.lng, m.acc.roundToInt(), (m.acc * 2).roundToInt(),
                if (pinging) "  · pinging ${pingFixes.size} fixes…" else ""))
            sb.append("   ${GeoMath.toDMS(m.lat, m.lng)} · UTM ${GeoMath.toUTM(m.lat, m.lng)}\n")
            val (score, grade) = GeoMath.fixGrade(m.acc, ageS.toDouble(), satsUsed)
            sb.append("   fix grade $grade ($score/100) · provider $rawProvider · age ${ageS}s")
            if (ageS > 15 && (rawSpeed ?: 0f) > 0.5f) {
                GeoMath.deadReckon(m.lat, m.lng, rawSpeed!!.toDouble(),
                    compassDeg ?: rawBearing?.toDouble(), ageS.toDouble(), m.acc)?.let { dr ->
                    sb.append("\n   🧭 dead reckoning ~%.6f, %.6f ±%d m (projection, GPS stale)"
                        .format(dr.first, dr.second, dr.third))
                }
            }
            rawAlt?.let { sb.append(" · alt %.0f m".format(it)) }
            rawSpeed?.let { sb.append(" · %.1f mph".format(it * 2.23694)) }
            sb.append("\n")
        }
        compassDeg?.let { sb.append("🧭 Compass %.0f° %s".format(it, GeoMath.compass(it))) }
            ?: sb.append("🧭 Compass: —")
        rawBearing?.let { sb.append(" · GPS heading %.0f°".format(it)) }
        sb.append("\n")
        pressureHpa?.let {
            val altM = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, it.toFloat())
            sb.append("🌡 Pressure %.1f hPa · barometric alt %.0f m\n".format(it, altM))
        }
        steps?.let { sb.append("👣 Steps this session: $it\n") }
        if (tracking || trail.isNotEmpty()) {
            var dist = 0.0
            for (i in 1 until trail.size)
                dist += GeoMath.haversineM(trail[i-1].lat, trail[i-1].lng, trail[i].lat, trail[i].lng)
            sb.append("${if (tracking) "🔴 Tracking" else "Trail"}: ${trail.size} points · ${GeoMath.fmtDist(dist)}\n")
        }
        target?.let { t ->
            if (m != null) {
                val d = GeoMath.haversineM(m.lat, m.lng, t.first, t.second)
                val b = GeoMath.bearingDeg(m.lat, m.lng, t.first, t.second)
                sb.append("🎯 Target: ${GeoMath.fmtDist(d)} · head ${GeoMath.compass(b)} (${b.roundToInt()}°)")
                compassDeg?.let { c ->
                    var turn = ((b - c + 540) % 360) - 180
                    sb.append(" · turn ${if (turn >= 0) "right" else "left"} ${abs(turn).roundToInt()}°")
                }
                sb.append("\n   fence ${fenceRadius.toInt()} m: ${if (d <= fenceRadius) "🟢 INSIDE" else "⚪ outside"}\n")
            } else sb.append("🎯 Target set — ping to get distance + direction\n")
        }
        if (otherTrail.isNotEmpty()) {
            val ref = otherReference()
            val st = GeoMath.trackStats(otherTrail, ref?.first, ref?.second)
            val last = otherTrail.last()
            val ageSec = max(0L, (System.currentTimeMillis() - last.at) / 1000)
            sb.append("🧭 $otherLabel trail: ${st.points} points · ${GeoMath.fmtDist(st.distanceM)} travelled · " +
                "${GeoMath.fmtDuration(st.durationSec)}\n")
            sb.append("   ${if (st.moving) "🏃 Moving" else "🧍 Still / slow"}")
            st.currentSpeedMps?.let { sb.append(" · %.1f mph".format(it * 2.23694)) }
            st.headingDeg?.let { sb.append(" heading ${GeoMath.compass(it)} (${it.roundToInt()}°)") }
            sb.append(" · max %.1f mph".format(st.maxSpeedMps * 2.23694))
            last.battery?.let { sb.append(" · 🔋 $it%") }
            sb.append("\n   last point ${ageSec}s old")
            if (st.excludedJumps > 0) sb.append(" · ${st.excludedJumps} GPS jump(s) ignored")
            st.distanceToReferenceM?.let { d ->
                sb.append("\n   📍 ${GeoMath.fmtDist(d)} from ${if (me != null) "you" else "your target"}")
                when {
                    (st.closingSpeedMps ?: 0.0) > 0.5 -> sb.append(" · getting closer")
                    (st.closingSpeedMps ?: 0.0) < -0.5 -> sb.append(" · moving away")
                }
                st.etaSec?.let { sb.append(" · ETA about ${GeoMath.fmtDuration(it)}") }
            } ?: sb.append("\n   Ping this phone to see distance + ETA to you")
            sb.append("\n")
        }
        sb.append("\n").append(gnssText).append("\n\n")
        sb.append(cellText).append("\n\n")
        sb.append(wifiText).append("\n\n")
        sb.append(bleText)
        if (relayText.isNotEmpty()) sb.append("\n\n").append(relayText)
        status.text = sb.toString()
        if (::radar.isInitialized) {
            radar.me = me; radar.target = target; radar.other = otherPin
            radar.trail = trail; radar.otherTrail = otherTrail; radar.compassDeg = compassDeg
            radar.invalidate()
        }
    }

    companion object {
        // Fixed PingPoint beacon service UUID (randomly generated for this app).
        val BEACON_UUID: UUID = UUID.fromString("7d3a9c10-4b2e-4f8a-9c1d-5e6f7a8b9c0d")
        const val INSTRUCTIONS = """🚀 QUICK START
1. Tap Permissions, allow Location (Precise). Turn phone Location ON.
2. Go outside if you can. Tap 📡 Ping. Wait for the beeps — your pin,
   accuracy ±m, and fix grade A–F appear at the top. Radar shows you in
   the centre; sky plot shows the satellites.

🎯 GUIDE TO A PLACE
• Type coordinates (34.7304, -86.5861) in Target, tap Set target — or
  tap Use current pin / a saved place. Distance, bearing, and turn
  directions update live. Set a geofence radius to get enter/exit alerts.

🔐 SHARE YOUR LIVE LOCATION (encrypted)
One-time setup: deploy the relay from Termux (bash deploy-relay.sh with
relay-worker.js beside it), then paste the https://pingpoint-relay.…
workers.dev URL into the relay URL field below.
1. Pick duration + precision (exact / ~100 m / ~1 km).
2. Tap 🔐 Create code + share. Give the XXXX-XXXX-XXXX code ONLY to who
   should watch — anyone with it can watch until it expires.
3. Tap 🔗 Share my code to send it. A notification stays visible the
   whole time you share. ⏹ Stop + erase ends it and deletes the pin.

👀 TRACK A PHONE (with their permission)
They tap 🔐 Create code + share on their phone and send you the code.
Enter the same relay URL + code, tap 👀 Watch code. PingPoint follows
their pin every few seconds, draws their orange trail on the radar,
and shows distance travelled, speed, heading, battery, distance from
you and ETA. Follow ON makes them your guide target. Movement and
arrival alerts beep/buzz; set the arrival radius first. Their trail
stays on this phone only and can be exported as GPX or cleared.
"Pin went stale" = they lost GPS; "Sharing ended" = they stopped or
it expired. There is no silent or number-only tracking mode.

📡 RADIOS — TRIANGULATION TOOLS
• Cell: serving + neighbour towers and signal. Android gives no tower
  coordinates, so this is signal info, not carrier triangulation.
• Wi-Fi: scan routers with estimated distances. Save routers at known
  spots as anchors, then Solve from anchors = indoor position.
• Fingerprint place: name a place, scan Wi-Fi, save. Later Recognize
  place matches the routers around you — works indoors, on-phone only.
• BLE: scan nearby Bluetooth with distance estimates. Beacon mode makes
  THIS phone findable by another PingPoint for the last ~50 metres.

🧭 TRACKING + SOS
▶ Track records a Kalman-smoothed trail (distance, speed, GPX export).
🆘 SOS opens Messages with your exact coordinates + Maps link pre-filled
— you still tap Send. Nothing is ever sent silently.

🔒 PRIVACY, HONESTLY
• A phone number alone can NEVER give a pin. Only the carrier can
  tower-triangulate a number. PingPoint's pin comes from the phone
  itself, only when its owner allows/shares.
• Shared points are encrypted on the phone (AES-256-GCM) before sending;
  the relay server cannot read your location, label, or number. It can
  see that two devices shared, when, and for how long.
• Sharing is always visible (notification + this screen). No silent
  mode exists. Stop + erase kills the code instantly.

🛠 TROUBLESHOOTING
• No pin / grade F: go outside, Location ON, wait 30–60 s first fix.
• Relay error: URL must start https:// and end .workers.dev, no path.
• Code rejected: check for typos — O counts as 0, I/L count as 1.
• Watch shows nothing: sharer must tap Create code + share first and
  have a GPS fix; both phones need the same relay URL.
• Wi-Fi scan empty: Android limits scans (4 per 2 min) — wait, retry.
• Update refused: uninstall the old PingPoint once, then install."""
    }
}
