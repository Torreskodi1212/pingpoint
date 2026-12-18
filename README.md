# 📍 PingPoint Advanced

Ping a phone to a specific location — the real version. A phone number alone
can never produce a pin and only the carrier can tower-triangulate a number,
so PingPoint does what actually works: the phone itself reports its location,
with its owner's tap, fused from GPS + network + satellites + cell + Wi-Fi +
BLE, and shared end-to-end encrypted so even the relay server cannot read it.

## ⬇️ Download the app
**[pingpoint.apk](https://github.com/Torreskodi1212/pingpoint/releases/download/latest/pingpoint.apk)**
— built by GitHub Actions on every push, published to the `latest` release.
Android 8+ (built/tested for Motorola One Action, Android 11).
If an update is refused, uninstall the old PingPoint once, then install.

The app has full built-in instructions (📖 button at the top, open on first run).

## Pieces
- `web/pingpoint.html` — web app: command center, ping, guide, share/request,
  Track-a-phone encrypted relay (follow their pin, trail, speed, ETA,
  movement/arrival alerts, GPX/CSV), Kalman tracking, trilateration,
  geofence, SOS.
- `native/` — Android app (Kotlin, zero dependencies): radar with their
  orange trail, GNSS sky plot, cell/Wi-Fi/BLE panels, beacon mode, place
  fingerprints, background encrypted sharing with visible notification,
  watched-phone stats/alerts/GPX.
- `relay/` — end-to-end encrypted Cloudflare Worker relay + Termux deploy
  script. Server stores one fixed-size ciphertext per room; it cannot read
  location, label, or number. Deploy: `bash relay/deploy-relay.sh`.

## Privacy, honestly
Sharing is always visible and consent-based; no silent mode exists. Anyone
with the share link/code can watch until it expires — sessions are short,
precision is choosable, Stop + erase kills the pin instantly.

## Build
GitHub Actions (`.github/workflows/build-apk.yml`) runs relay + web tests,
then builds and publishes the APK. Local: `native/build-local.sh`.
Release gate: `bash run-all-tests.sh`.
