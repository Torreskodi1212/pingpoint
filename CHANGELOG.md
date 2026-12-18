# PingPoint changelog

## 2.0.1 — 2026-12-18
- In-app Instructions (native: bordered toggle card at top, open on first run;
  web: instructions card) covering quick start, guide, encrypted share/watch,
  radios, tracking/SOS, privacy limits, troubleshooting.

## 2.0.0 — 2026-12-18 (unified)
- One version across web, native APK, and relay.
- Command center (web): pin grade, dead reckoning, target/tracking/relay/
  anchors/geofence at a glance; tiles can load through your relay (tile proxy
  with shared cache) instead of direct from OpenStreetMap.
- Native: radar view (you/target/trail/them, no tiles leave the phone),
  GNSS sky plot, fix grade, dead reckoning, Wi-Fi place fingerprints,
  relay duration/precision pickers, share-my-code.
- Relay: tile proxy endpoint added; health reports features.
- Release bundle zip with SHA256SUMS; run-all-tests.sh gates everything.
- Not yet: relay deployed, APK installed/tested on Kodi's Motorola,
  two-phone encrypted test. Those are the acceptance steps.

## 1.1.0 — 2026-12-18
- End-to-end encrypted relay (rooms, link/code pairing, stop+erase,
  replay rejection, 24 h cap) in web + native; JS/Kotlin crypto identical.

## 1.0.0 — 2026-12-18
- Web 8-section app + native Android app: ping, guide, tracking, Kalman,
  trilateration, geofence, GNSS/cell/Wi-Fi/BLE, beacon mode, SOS.
