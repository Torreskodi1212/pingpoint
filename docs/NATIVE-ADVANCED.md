# PingPoint Native — Advanced Spec

Target: Motorola One Action, Android 11 (API 30); targetSdk 30–34.
House style: native Kotlin, programmatic Views, no Compose/WebView, zero/low dependencies.
Consent-based only: the phone being located runs PingPoint (or taps a link) and can always see/stop sharing.

## Decision up front

- **v1 native = framework APIs only, zero dependencies.** `LocationManager` + `GnssStatus` +
  `TelephonyManager` + `WifiManager` + BLE + `SensorManager` cover almost everything below.
- **One optional dependency later:** `com.google.android.gms:play-services-location` buys the
  Fused provider (best indoor fix + battery) and the Geofencing API. Nothing else needs GMS.
  Put location behind a small internal interface so Fused can slot in without a rewrite.
- **Device reality check:** One Action listings show accelerometer, gyroscope, compass,
  light, proximity — **no barometer, no step counter/detector listed**. Probe at runtime
  (`SensorManager.getDefaultSensor(...) != null`) and design fallbacks; never assume.
  GNSS is GPS + GLONASS + Galileo class hardware.

## What native unlocks vs the web version

| Capability | Web (pingpoint.html) | Native |
|---|---|---|
| Position | Browser geolocation, opaque source | Per-provider fixes (GPS/network/passive/fused), quality + accuracy fields |
| Satellites | Nothing | Count, constellation, CN0, azimuth/elevation, used-in-fix, TTFF, raw measurements |
| Cell towers | Nothing | Serving + neighbor cells: identity, PCI/TAC, RSRP/RSRQ/SINR, timing advance |
| Wi-Fi | Nothing | Scan list with BSSID/RSSI/frequency; Wi-Fi RTT ranging where supported |
| BLE | Nothing (no Web Bluetooth on Android Chrome for this) | Scan + advertise; RSSI ranging to beacons / another PingPoint phone |
| Compass/sensors | DeviceOrientation (flaky, permission-gated) | Rotation vector, magnetometer, gyro, accel, step/dead-reckoning |
| Background | Dies when tab/app closes | Foreground service with visible notification; geofences; boot/expiry handling |
| Guide-to-target | Distance/bearing from last ping | Live heading arrow (true north), proximity haptics/beeps, arrival detection |

## 1. Location engines

### Framework: `android.location.LocationManager` (zero deps)
- Providers: `GPS_PROVIDER` (GNSS only, best outdoors, slow cold start, heavy battery),
  `NETWORK_PROVIDER` (Wi-Fi/cell database fix, fast, good indoors, needs data + Google
  network location on GMS devices), `PASSIVE_PROVIDER` (fixes other apps requested — free,
  irregular), `FUSED_PROVIDER` (**API 31+ only**, not on Kodi's Android 11).
- One-shot ping: `getCurrentLocation(provider, CancellationSignal, Executor, Consumer<Location>)`
  (API 30+ — exactly Kodi's floor). Run GPS + network in parallel, take best by accuracy/age.
- Streaming: `requestLocationUpdates(provider, minTimeMs, minDistanceM, LocationListener, Looper)`;
  API 31+ adds `android.location.LocationRequest.Builder(intervalMs).setQuality(QUALITY_HIGH_ACCURACY /
  QUALITY_BALANCED_POWER_ACCURACY / QUALITY_LOW_POWER).setMinUpdateIntervalMillis(...)
  .setMinUpdateDistanceMeters(...).setMaxUpdateDelayMillis(...)` (batching) `.setDurationMillis(...)
  .setMaxUpdates(...)`, used with `requestLocationUpdates(provider, request, Executor, listener)`.
- State: `isLocationEnabled()` (API 28+), `isProviderEnabled(provider)`,
  `getLastKnownLocation(provider)` (may be stale/null — check `elapsedRealtimeNanos` age),
  broadcasts `LocationManager.MODE_CHANGED_ACTION` / `PROVIDERS_CHANGED_ACTION`.
- `Location` fields beyond lat/lng: `accuracy`, `altitude`, `speed`, `bearing`,
  `verticalAccuracyMeters` / `speedAccuracyMetersPerSecond` / `bearingAccuracyDegrees` (API 26+),
  `elapsedRealtimeNanos` (+ `elapsedRealtimeUncertaintyNanos`, API 29+), `provider`,
  `isMock` (API 31+; `isFromMockProvider` before — spoofing flag, not proof either way).

### Play services: `FusedLocationProviderClient` (one dependency)
- `LocationServices.getFusedLocationProviderClient(context)`; needs GMS on device (One Action has it).
- `getCurrentLocation(priority, CancellationToken)` / newer `CurrentLocationRequest`;
  `requestLocationUpdates(LocationRequest, LocationCallback, Looper)`;
  `getLastLocation()`, `getLocationAvailability()`, `flushLocations()` (deliver batched fixes now).
- GMS `LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY | PRIORITY_BALANCED_POWER_ACCURACY |
  PRIORITY_LOW_POWER | PRIORITY_PASSIVE, intervalMs)` + `setMinUpdateIntervalMillis`,
  `setMinUpdateDistanceMeters`, `setMaxUpdateDelayMillis`, `setWaitForAccurateLocation(true)`
  (hold first callback until accuracy is decent — ideal for Ping), `setDurationMillis`, `setMaxUpdates`.
- `SettingsClient.checkLocationSettings(LocationSettingsRequest)` → resolution dialog when
  device Location is off / Wi-Fi scanning off, instead of a dead-end error.
- Why bother: sensor-fusion indoor fixes and battery management the framework providers
  don't do on Android 11. Why skip in v1: dependency + GMS requirement; framework is enough
  to prove the app on Kodi's phone.

### Ping algorithm (both engines)
Collect fixes ~12 s at 1 Hz, accuracy-weighted average (existing web math), reject fixes with
accuracy > 100 m or age > 5 s, report honest radius from fix spread. Native adds: seed with
network fix instantly, refine with GPS, show per-fix provider + accuracy so the user sees
the pin tighten and why.

## 2. GNSS / satellites — `GnssStatus`
- `LocationManager.registerGnssStatusCallback(Executor, GnssStatus.Callback)` (API 30+;
  Handler overload API 24+), `unregisterGnssStatusCallback`. Requires `ACCESS_FINE_LOCATION`
  and an active location request or the engine sleeps.
- Callback: `onStarted()`, `onStopped()`, `onFirstFix(ttffMillis)`,
  `onSatelliteStatusChanged(GnssStatus)`.
- Per satellite `i < getSatelliteCount()`: `getConstellationType(i)` (`CONSTELLATION_GPS /
  GLONASS / GALILEO / QZSS / BEIDOU / IRNSS / SBAS / UNKNOWN`), `getSvid(i)`, `getCn0DbHz(i)`
  (signal quality; roughly <20 weak, 25–35 usable, >38 excellent), `getAzimuthDegrees(i)`,
  `getElevationDegrees(i)`, `usedInFix(i)`, `hasEphemerisData(i)`, `hasAlmanacData(i)`,
  `hasCarrierFrequencyHz(i)` / `getCarrierFrequencyHz(i)` (L1 1575.42 MHz vs L5 1176.45 MHz —
  dual-frequency check), `hasBasebandCn0DbHz(i)` / `getBasebandCn0DbHz(i)` (API 30+).
- UI: sky-plot custom View (azimuth/elevation polar plot, color by constellation, ring =
  used in fix), counts seen/used per constellation, mean CN0 of used sats, TTFF readout.
  This is the visible "triangulation" — geometry quality (low-elevation/clustered sats =
  worse fix) explained in plain words.
- Later/raw: `registerGnssMeasurementsCallback(Executor, GnssMeasurementsEvent.Callback)`
  (API 24+/30+) → `GnssMeasurement` pseudorange rate, accumulated delta range (carrier phase),
  multipath indicator, AGC; `GnssClock`; `addNmeaListener(OnNmeaMessageListener)`;
  `registerGnssNavigationMessageCallback(...)`. Enables own weighted-least-squares position
  solve — a research project (needs ephemeris decode), not a v1 feature. Log-only mode is cheap.

## 3. Cell towers — `TelephonyManager`
- `getAllCellInfo(): List<CellInfo>?` — serving (registered) + neighbor cells, **cached** on
  Android 10+ (does not force a modem refresh); `requestCellInfoUpdate(Executor, CellInfoCallback)`
  (API 29+) asks for a fresh snapshot, rate-limited, not guaranteed. Check `CellInfo.timeStamp`
  for recency. Continuous: `PhoneStateListener` (`LISTEN_CELL_INFO`, `LISTEN_SIGNAL_STRENGTHS`)
  on Android 11; `TelephonyCallback.CellInfoListener` / `SignalStrengthsListener` API 31+.
- `getSignalStrength()` (API 28+) → `SignalStrength.getLevel()` 0–4, `getCellSignalStrengths()`.
- Per-technology identity + signal (all fields can be `Int.MAX_VALUE`/null = unavailable):
  - LTE: `CellInfoLte.cellIdentity` → `mccString`, `mncString`, `ci` (ECGI), `pci` (0–503,
    **not unique**), `tac`, `earfcn`, `bandwidth` (API 28+); `cellSignalStrength` → `rsrp`,
    `rsrq`, `rssnr` (SINR), `cqi`, `timingAdvance`, `dbm`, `asuLevel`, `level`.
  - NR (5G, API 29+): `CellInfoNr` → `nci`, `pci`, `tac`, `nrarfcn`, `mccString/mncString`;
    `CellSignalStrengthNr` → `ssRsrp`, `ssRsrq`, `ssSinr`, `csiRsrp/Rsrq/Sinr`, `dbm`.
  - GSM: `lac`, `cid`, `bsic`, `arfcn`, `dbm`. WCDMA: `lac`, `cid`, `psc`, `uarfcn`, `dbm`.
  - CDMA: `basestationId`, `networkId`, `systemId`, and uniquely `latitude`/`longitude` of the
    base station (legacy; irrelevant on modern LTE/NR).
  - Common: `CellInfo.isRegistered`, `cellConnectionStatus` (API 28+).
- **Timing advance is the closest thing to real tower ranging:** LTE TA step ≈ 78 m of
  one-way distance to the serving tower (0–1282, often unavailable). TA + known tower
  position = a ring on the map; rings from handovers over time narrow it down.
- **No tower coordinates from Android.** Position lookup needs an external database
  (e.g. OpenCelliD, offline CSV/SQLite extract for the area) keyed by MCC/MNC/TAC/CI —
  coverage is crowdsourced and patchy; PCI alone identifies nothing. Optional later module,
  clearly labeled estimate. RSSI→distance via path-loss is ±hundreds of meters outdoors.
- Permissions/limits: `ACCESS_FINE_LOCATION` runtime required for `getAllCellInfo` /
  `requestCellInfoUpdate` when targeting Android 10+; device Location toggle must be on or
  results are empty; `READ_PHONE_STATE` additionally for callback listeners and operator
  info (`networkOperator`, `simOperator`, `dataNetworkType`). Dual-SIM:
  `createForSubscriptionId(id)`. Only ever **this** phone's cells — see Honest limits.

## 4. Wi-Fi — `WifiManager`
- `startScan()` (deprecated API 28 but functional) → broadcast
  `WifiManager.SCAN_RESULTS_AVAILABLE_ACTION` (`EXTRA_RESULTS_UPDATED`) → `getScanResults()`:
  `ScanResult.SSID`, `BSSID`, `level` (RSSI dBm), `frequency`, `channelWidth`, `centerFreq0/1`,
  `capabilities`, `timestamp` (µs since boot), `is80211mcResponder` (API 23+).
  Connected AP: `connectionInfo` (`WifiInfo`: ssid/bssid/rssi/linkSpeed/frequency; SSID
  redacted to `<unknown ssid>` without fine location; API 31+ prefers
  `NetworkCapabilities.transportInfo`).
- **Throttling (Android 9+, applies on Kodi's 11): foreground app 4 scans / 2 min;
  all background apps combined 1 scan / 30 min.** `startScan()` returns false when throttled;
  cached results remain readable. Developer-options toggle exists for testing only.
  Design: scan on Ping tap and at most every 30 s in foreground; never promise live Wi-Fi radar.
- Permissions: `ACCESS_WIFI_STATE` + `CHANGE_WIFI_STATE` (normal, manifest only);
  `ACCESS_FINE_LOCATION` runtime (Android 10+) **and** device Location on, or results are
  empty. Android 13+ adds `NEARBY_WIFI_DEVICES` runtime — but PingPoint derives location
  from scans, so it cannot claim `neverForLocation`; keep fine location.
- Uses: (a) explain the network fix ("14 APs visible, strongest −52 dBm"); (b) RSSI
  hot/cold to a chosen BSSID (log-distance estimate, walls wreck it — label ±); (c) place
  fingerprinting: store BSSID+RSSI vector at Home/Work, match later for indoor
  "you're at Home" without GPS; (d) **Wi-Fi RTT**: `WifiRttManager.startRanging(
  RangingRequest.Builder().addAccessPoint(scanResult)…, Executor, RangingResultCallback)` →
  `RangingResult.distanceMm`, `distanceStdDevMm`, `rssi` — true time-of-flight ranging,
  ~1–2 m, but needs `FEATURE_WIFI_RTT` on the phone **and** 802.11mc responder APs (rare in
  homes). Probe `packageManager.hasSystemFeature(FEATURE_WIFI_RTT)` + `wifiRttManager.isAvailable`;
  treat as bonus, never core. `ACCESS_FINE_LOCATION` + `CHANGE_WIFI_STATE` required.

## 5. BLE — scan, range, and beacon mode
- Scan: `BluetoothManager.adapter.bluetoothLeScanner.startScan(filters, settings, callback)`;
  `ScanSettings.Builder().setScanMode(SCAN_MODE_LOW_LATENCY | BALANCED | LOW_POWER)
  .setCallbackType(CALLBACK_TYPE_ALL_MATCHES).setMatchMode(MATCH_MODE_AGGRESSIVE)
  .setReportDelay(ms)` (batching); `ScanFilter.Builder().setServiceUuid(...).setDeviceAddress(...)`.
  `ScanResult`: `rssi`, `txPower` (advertised, may be absent), `device`, `scanRecord`
  (service UUIDs, manufacturer data, device name), `timestampNanos`.
- Distance: `d = 10^((txPowerAt1m − rssi) / (10·n))`, n≈2 free space, 2.5–4 indoors;
  median/Kalman-smooth RSSI; expect 2–3× error indoors, body blocking matters. Hot/cold
  guidance is honest; a meters readout must show a range, not false precision.
- **Beacon mode (the advanced trick):** `BluetoothLeAdvertiser.startAdvertising(
  AdvertiseSettings, AdvertiseData, AdvertiseCallback)` — a sharing phone advertises a
  rotating session ID; the seeker's PingPoint ranges it by RSSI for last-50-meters finding
  (parked car, person in a crowd/building) where GPS is useless. Explicit start/stop,
  visible notification, ID rotates so strangers can't track it long-term.
- Permissions: Android 11 target — `BLUETOOTH` + `BLUETOOTH_ADMIN` (normal) +
  `ACCESS_FINE_LOCATION` runtime to scan; background scan on Android 10–11 also needs
  `ACCESS_BACKGROUND_LOCATION`. Android 12+ target — runtime `BLUETOOTH_SCAN` /
  `BLUETOOTH_CONNECT` / `BLUETOOTH_ADVERTISE`; legacy permissions capped
  `android:maxSdkVersion="30"`. PingPoint derives location from scans, so **no**
  `neverForLocation` flag on `BLUETOOTH_SCAN` (fine location still declared).
  Check `FEATURE_BLUETOOTH_LE`, adapter enabled (`ACTION_REQUEST_ENABLE`).
- Limits: MAC randomization on other devices; scan duty-cycle/battery; OEM background
  scan restrictions; results stop if Bluetooth or (on ≤11) Location is off.

## 6. Sensors — compass, altitude, dead reckoning
- `SensorManager.getDefaultSensor(type)`, `registerListener(listener, sensor, delayUs,
  maxReportLatencyUs)` (batching), `unregisterListener`. Delays: `SENSOR_DELAY_UI` (compass),
  `SENSOR_DELAY_GAME` (dead reckoning). No runtime permission for accel/gyro/magnetometer.
- **Heading:** `TYPE_ROTATION_VECTOR` (accel+gyro+magnetometer fusion) →
  `SensorManager.getRotationMatrixFromVector(R, values)`, `remapCoordinateSystem(...)` for
  screen orientation, `getOrientation(R, angles)` → azimuth. Correct magnetic→true north with
  `GeomagneticField(lat, lng, altitudeM, timeMs).declination`. Fallback
  `TYPE_GEOMAGNETIC_ROTATION_VECTOR` (no gyro, lower power, noisier) or raw
  `TYPE_MAGNETIC_FIELD` + `TYPE_ACCELEROMETER` via `getRotationMatrix(R, I, gravity, geomagnetic)`.
  Watch `onAccuracyChanged` (`SENSOR_STATUS_ACCURACY_LOW` → "wave phone in figure-8" prompt).
  `TYPE_ORIENTATION` is deprecated — don't use. Live heading is what makes guide-to-target
  feel native: arrow rotates as Kodi turns, bearing-to-target minus heading = turn instruction.
- **Altitude:** `TYPE_PRESSURE` (hPa) → `SensorManager.getAltitude(SEA_LEVEL_PRESSURE, hPa)`;
  absolute altitude needs current sea-level pressure (weather), relative change (floors,
  ~0.12 hPa/m near ground) is reliable. **One Action: no barometer listed** → probe, hide
  feature if absent, fall back to GPS `altitude` + `verticalAccuracyMeters` (coarse, ±10 m+).
- **Steps / dead reckoning (PDR):** `TYPE_STEP_COUNTER` (cumulative since reboot) /
  `TYPE_STEP_DETECTOR` need `ACTIVITY_RECOGNITION` runtime (API 29+) and hardware support —
  **not listed on One Action**, so fallback = own step detection on `TYPE_LINEAR_ACCELERATION`
  magnitude peaks (works in hand/pocket, tune threshold, count only while guiding/sharing).
  PDR loop: heading (rotation vector) + step length (calibrate: height×~0.415, refined
  against GPS distance) → propagate position between GPS fixes; complementary/Kalman filter
  weighted by GPS accuracy. Drift is guaranteed (heading error compounds) — PDR bridges
  30–120 s GPS gaps (indoors, underpass), it does not replace GPS. Extras:
  `TYPE_SIGNIFICANT_MOTION` (trigger sensor, wake-up, `requestTriggerSensor`) to restart
  location when a stationary sharer moves; `TYPE_GRAVITY`, `TYPE_GYROSCOPE` for smoothing.

## 7. Background sharing — foreground service
- The only reliable continuous mode: `Service` + `startForeground(id, notification,
  ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)` (type param API 29+), manifest
  `android:foregroundServiceType="location"`, `android:exported="false"`.
- Permissions: `FOREGROUND_SERVICE` (normal, API 28+); `FOREGROUND_SERVICE_LOCATION`
  (normal, required when targetSdk 34); `POST_NOTIFICATIONS` runtime (API 33+) so the
  notification is actually visible; location runtime permission granted **before**
  `startForeground()` or Android 14 throws `SecurityException` /
  `MissingForegroundServiceTypeException` (target 34, no type declared).
- Start rules: start from a visible user tap (`ContextCompat.startForegroundService` /
  `startForegroundService`, service must call `startForeground` within ~5 s). Android 12+
  blocks most background FGS starts; a location FGS started in background on Android 11+
  gets no location access without `ACCESS_BACKGROUND_LOCATION` ("Allow all the time").
  Simplest compliant flow: user taps **Start sharing** in-app → FGS runs with while-in-use
  location → keeps working screen-off/app-swiped (notification remains) until Stop/expiry.
  Only request background location if a feature truly needs unattended start (geofences,
  boot restart) — separate, later, explained ask (see §9).
- Notification = consent surface: ongoing, shows sharing state + last fix age + accuracy,
  **Stop** action (`PendingIntent` to service), tap opens app. Auto-expire (15 min / 1 h /
  until stopped, user-chosen), heartbeat upload with offline queue (SQLite) + backoff,
  erase-on-stop call to relay. `PARTIAL_WAKE_LOCK` (`WAKE_LOCK` permission) only around
  upload bursts; check `PowerManager.isIgnoringBatteryOptimizations` and only then offer
  the exemption settings intent — never demand it. Doze/App Standby still apply to network.
- Not for continuous: `WorkManager` (deferred/periodic ≥15 min — fine for queued uploads),
  exact alarms (`SCHEDULE_EXACT_ALARM` API 31+ special access — avoid; FGS timer suffices),
  `RECEIVE_BOOT_COMPLETED` auto-restart (only with explicit persistent-sharing opt-in;
  recommend against in v1).

## 8. Geofencing
- GMS: `LocationServices.getGeofencingClient(context)`, `Geofence.Builder().setRequestId(id)
  .setCircularRegion(lat, lng, radiusM).setExpirationDuration(ms)
  .setTransitionTypes(GEOFENCE_TRANSITION_ENTER | EXIT | DWELL).setLoiteringDelay(ms)
  .setNotificationResponsiveness(ms)`, `GeofencingRequest.Builder().setInitialTrigger(...)
  .addGeofences(list)`, `addGeofences(request, PendingIntent)` → `BroadcastReceiver` reads
  `GeofencingEvent.fromIntent(intent)` (`geofenceTransition`, `triggeringGeofences`,
  `triggeringLocation`). `removeGeofences(pendingIntent / ids)`.
- Limits: **100 geofences per app per device user**; radius ≥100–150 m recommended
  (Wi-Fi fix accuracy 20–50 m); latency typically <2 min, 2–3 min under background limits,
  up to ~6 min stationary; mostly network-location driven, so small radii fire late/never.
  Needs `ACCESS_FINE_LOCATION` + `ACCESS_BACKGROUND_LOCATION` (target API 29+).
- Zero-dep alternative for guide/arrival: manual haversine check on each FGS fix with
  hysteresis (enter <25 m, exit >40 m) + dwell timer — works at small radius, costs
  battery only while already sharing/guiding. Use manual in v1; GMS geofences later for
  low-power "tell me when they leave/arrive" without a running service.

## 9. Permissions matrix + runtime flow

| Feature | Manifest | Runtime ask | Notes |
|---|---|---|---|
| Ping / guide / GNSS / cell / Wi-Fi scan | `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Fine (+coarse together, API 31+) | Coarse-only grant (API 31+ approximate) → degraded mode message |
| Background location / geofence / boot | `ACCESS_BACKGROUND_LOCATION` | Separate later ask | Android 11+: sends user to Settings "Allow all the time"; never bundle with first ask |
| Cell callbacks / operator | `READ_PHONE_STATE` | Runtime | Only when cell screen opened |
| Wi-Fi scan | `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | — (normal) | + fine location + Location toggle on |
| Wi-Fi devices (API 33+) | `NEARBY_WIFI_DEVICES` | Runtime if declared | Cannot use `neverForLocation`; fine location covers it |
| BLE scan/advertise ≤11 | `BLUETOOTH`, `BLUETOOTH_ADMIN` (maxSdk 30) | Fine location | Background scan ≤11 also background location |
| BLE scan/connect/advertise 12+ | `BLUETOOTH_SCAN/CONNECT/ADVERTISE` | Runtime (Nearby devices) | No `neverForLocation` — we derive location |
| Step counter | `ACTIVITY_RECOGNITION` | Runtime (API 29+) | Only if sensor exists |
| FGS sharing | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` (34) | — (normal) | + `POST_NOTIFICATIONS` runtime API 33+ |
| Relay upload / map tiles | `INTERNET`, `ACCESS_NETWORK_STATE` | — | Tiles/relay see rough area; disclose |
| Proximity buzz | `VIBRATE` | — | |
| Wake lock bursts | `WAKE_LOCK` | — | Sparingly |

Flow: explain-then-ask per feature, in context (Ping tap → fine location; Share tap →
notifications; Cell tab → phone state). Handle: denied (`shouldShowRequestPermissionRationale`
→ rationale + retry), permanently denied (deep-link `ACTION_APPLICATION_DETAILS_SETTINGS`),
one-time grant (API 30+), approximate-only grant (API 31+), Location toggle off
(`ACTION_LOCATION_SOURCE_SETTINGS` or GMS settings resolution). Never ask background
location on first launch. `requestPermissions(...)` / `onRequestPermissionsResult` —
no AndroidX needed, matching house style.

## 10. Battery tradeoffs (design modes, verify with batterystats)

| Mode | Engine settings | Cost driver | Use |
|---|---|---|---|
| Ping burst | GPS+network 1 Hz, 12 s, then off | GNSS ~seconds | Default ping |
| Guide | High accuracy 1–2 s, compass UI rate | GNSS continuous | Walking to target |
| Live share moving | Adaptive: 5–10 s / 10–25 m, batch uploads | GNSS + radio uploads | Sharing session |
| Live share stationary | Passive + significant-motion wake, 60 s heartbeat | Near zero | Parked/at home |
| Watch (viewer) | No location at all; poll relay | Network only | Seeker phone |
| Geofence only | GMS network location, no service | Minimal | Arrive/leave alerts |
| BLE beacon/scan | Low-latency scan bursts, advertise low-power | Radio, moderate | Last-50-meters |

Rules: min-distance filters on, batching (`setMaxUpdateDelayMillis`) when not guiding,
stop GNSS when accuracy target met, duty-cycle by speed (stationary → passive), unregister
every listener in `onPause`/service stop. Measure on device:
`adb shell dumpsys batterystats`, `dumpsys location`, BatteryManager charge counter —
don't quote battery %/hr until measured on the One Action.

## 11. Honest limits (say these in-app, plainly)
- **No carrier tower triangulation of another number.** Cell APIs read only this phone's
  modem. Locating another phone requires that phone running/sharing (PingPoint, Find Hub,
  carrier/law-enforcement process). A number is a label/lookup key, never a location source.
- **No silent tracking.** Android enforces it: runtime permission, Location toggle,
  visible FGS notification, background-location Settings gate, scan throttling. PingPoint
  doesn't try to route around any of it; sharing is visible, expiring, stoppable, erasable.
- GPS accuracy is physics: ~3–10 m open sky, 10–50 m+ urban/indoor, altitude worse.
  CN0/sky-plot explains *why* a fix is bad; it doesn't fix multipath.
- Cell/Wi-Fi/BLE RSSI distances are estimates with wide error bars; tower/AP positions
  need external data that may be missing or stale. Label every derived number.
- Background delivery is best-effort: Doze, OEM battery killers, no-signal areas, and
  relay availability all create gaps — show fix age, never fake freshness.
- Mock-location/spoofing can be flagged (`isMock`) not proven; a determined sharer can lie.
  This is a consent tool, not evidence.

## 12. Prioritized build list

### v1 native (framework only, zero deps)
1. Ping: parallel GPS+network `getCurrentLocation` + 1 Hz stream, weighted combine,
   per-fix provider/accuracy list, beep/haptic, copy/share link (parity with web v2).
2. GNSS panel: `GnssStatus` counts/used/CN0/TTFF + sky-plot View + constellation legend.
3. Guide: rotation-vector true-north heading, target distance/bearing/turn arrow,
   proximity beeps + vibration, arrival hysteresis.
4. Live share/watch via FGS (visible notification, Stop action, expiry) to existing
   relay design; adaptive intervals; offline upload queue.
5. Cell panel: serving + neighbors (LTE/NR/GSM/WCDMA identity, RSRP/RSRQ/SINR, TA ring
   readout), signal history sparkline. Read-only, clearly labeled.
6. Wi-Fi panel: throttling-aware scan list, strongest APs, hot/cold to chosen BSSID.
7. Permission flow per §9; sensor/hardware probe screen (what this phone actually has).

### v2
8. Optional GMS module: Fused provider (`waitForAccurateLocation`) + settings resolution;
   GMS geofences for arrive/leave alerts (background-location ask, explained).
9. BLE beacon mode + seeker ranging (rotating session ID) for last-50-meters.
10. Dead reckoning bridge (accel step detection + heading + Kalman vs GPS) for GPS gaps.
11. Place fingerprints (Wi-Fi/BLE vector at saved places → indoor place recognition).
12. Track recording/export (GPX), saved targets, share-session history with erase.

### Later / research
13. Offline tower database (OpenCelliD extract) → cell-position estimate + TA rings on map.
14. Wi-Fi RTT ranging where AP + phone support it; Wi-Fi Aware (NAN) ranging.
15. Raw GNSS logging (`GnssMeasurementsEvent`, NMEA) + own position solve experiment.
16. Barometric floor detection on phones that have `TYPE_PRESSURE`; step-counter PDR where present.
17. Activity-recognition transitions (GMS) to auto-tune share intervals.

## Verification checklist (on the One Action, before claiming anything)
- Sensor dump: which of pressure/step-counter/rotation-vector actually exist; GNSS
  constellations + dual-frequency carrier check; `FEATURE_WIFI_RTT` / BLE advertiser support.
- Ping outdoors vs indoors: TTFF, final accuracy, fix count, battery per ping.
- FGS share screen-off 30 min: fix cadence, gaps, notification Stop works, expiry fires.
- Permission matrix walk: deny each ask once, approximate-only, Location toggle off,
  background-location Settings path — app degrades with a message, never crashes.
- Wi-Fi throttle: 5th scan in 2 min returns false and UI says so; BLE beacon range test
  at 5/10/25/50 m line-of-sight and through a wall.

## Sources
- Wi-Fi scan throttling/permissions: https://developer.android.com/develop/connectivity/wifi/wifi-scan
- Android 10 privacy (fine location for telephony/Wi-Fi/BT): https://developer.android.com/about/versions/10/privacy/changes
- Bluetooth permissions by target SDK: https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- FGS types required (target 34): https://developer.android.com/about/versions/14/changes/fgs-types-required
- Geofencing (100/app, background location, radius): https://developer.android.google.cn/develop/sensors-and-location/location/geofencing?hl=en
- GnssStatus API: https://developer.android.com/reference/kotlin/android/location/GnssStatus.html
- LocationManager API: https://developer.android.com/reference/android/location/LocationManager.html
- One Action sensor listing (accel/gyro/compass, no barometer/step): https://www.phonearena.com/phones/compare/Sony-Xperia-XZ3,Motorola-One-Action/phones/10947,11193
