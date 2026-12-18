# PingPoint v2.0 — Unified Package Plan

One repo, three components, one version number. Kodi creates the repo and
pastes the workflow file (GitHub App limits); Merlin pushes everything else.
Cloudflare token never leaves Kodi's phone.

## 1. Repo layout (single repo: `torreskodi02-gif/pingpoint`)

```
pingpoint/
├── README.md                  ← front door (outline §4)
├── CHANGELOG.md               ← one entry per release, all components
├── VERSION                    ← single source of truth, e.g. "2.0.0"
├── web/
│   └── pingpoint.html         ← 8-section web app (relay crypto inlined)
├── native/                    ← Android app, appId app.pingpoint
│   ├── app/…                  ← Kotlin sources, manifest, keystore.b64
│   ├── tests/                 ← GeoMathTest.kt, RelayCryptoTest.kt
│   ├── build.gradle, settings.gradle, gradle.properties
│   └── build-local.sh         ← manual pipeline (kotlinc→aapt2→d8→sign)
├── relay/                     ← E2E encrypted Cloudflare Worker
│   ├── relay-worker.js        ← RoomHub, per-room Durable Object
│   ├── relay-crypto.js        ← JS crypto (source for web inline copy)
│   ├── vectors.json           ← JS/Kotlin shared test vectors
│   ├── test-relay.mjs         ← Node end-to-end tests
│   ├── deploy-relay.sh        ← Termux deploy, uses ~/.cf-token
│   ├── wrangler.toml
│   └── README-relay.md
├── docs/
│   ├── RELAY-E2E-DESIGN.md
│   ├── NATIVE-ADVANCED.md
│   └── PACKAGE-v2.md          ← this file
└── .github/workflows/
    └── build-apk.yml          ← Kodi pastes this once (see §5)
```

Rules:
- **Retire, don't carry:** `live-map.html`, `location-worker.js` (v1 plaintext
  relay, never deployed), `pingpoint-v*-backup.html`, `pingpoint.apk.idsig`.
  Git history is the backup once the repo exists.
- **Crypto single-source:** `relay/relay-crypto.js` is canonical; the copy
  inlined in `web/pingpoint.html` is regenerated from it, never hand-edited.
  `RelayCrypto.kt` must pass `relay/vectors.json` — CI enforces (§5).
- **No secrets in repo:** keystore is the public-password sideload key
  (same pattern as Merlin Battery); Cloudflare token stays in `~/.cf-token`.

## 2. Versioning — one number for everything

- `VERSION` file at repo root is the only place the version is typed.
  Web header, APK `versionName`, relay `/health` all read/report it.
- Scheme: `MAJOR.MINOR.PATCH`, bumped once per release for the whole package.
  - **2.0.0** = first unified release (web + native v1.1.0 features + relay).
  - MINOR = new feature in any component. PATCH = fixes only.
  - MAJOR = breaking relay protocol change (old clients can't talk to new
    relay). Protocol version inside payloads (`"v":2`) bumps only then.
- APK `versionCode` = `10000 + CI run number` (existing house pattern;
  never decreases, updates always install over the stable key).
- Git tag per release: `v2.0.0`. GitHub Release carries the bundle (§3).

## 3. Release bundle (attached to each GitHub Release)

| File | What | Who uses it |
|---|---|---|
| `pingpoint.apk` | Signed native app | Kodi installs on the One Action |
| `pingpoint.html` | Web app, single file | Anyone, any browser, no install |
| `deploy-relay.sh` + `relay-worker.js` | Relay deploy pair | Kodi, in Termux, only when relay changes |
| `SHA256SUMS.txt` | Hashes of the above | Verify downloads |

Release notes = the `CHANGELOG.md` entry: what changed per component,
what was tested, what was **not** tested (phone test status stated plainly).

## 4. README outline (root)

1. **What PingPoint is** — ping / guide / share a phone's location, advanced
   math (weighted multi-fix, Kalman, trilateration), E2E encrypted live relay.
2. **The honest limit** — a number alone gives no pin; only the carrier can
   tower-triangulate; the phone itself must agree and allow. No silent tracking.
3. **Quick start** — install APK *or* open `pingpoint.html`; tap Ping, tap Allow.
4. **Live sharing** — deploy relay (link to `relay/README-relay.md`), paste URL,
   share link/code, Stop + erase. What the server can/cannot see.
5. **Features by component** — web 8 sections / native sensors+beacon /
   relay crypto, one short table.
6. **Build it yourself** — `native/build-local.sh`, `node relay/test-relay.mjs`,
   Kotlin tests; CI badge.
7. **Privacy model** — consent rules, metadata honesty, tile disclosure.
8. **Version + changelog link.**

## 5. GitHub Actions plan (`.github/workflows/build-apk.yml`)

Kodi pastes this file once via GitHub web/mobile editor; after that every
push to `main` runs it. Adapted from the known-good Merlin Battery workflow
(no `setup-android`, no Gradle wrapper, Gradle 7.5 via setup-gradle,
`VC=$((10000 + GITHUB_RUN_NUMBER))` shell arithmetic).

Jobs, in order — **tests gate the APK**:
1. **test-relay** (ubuntu, Node 20): `node relay/test-relay.mjs`.
   Fails the build if crypto/relay regresses.
2. **test-kotlin**: compile + run `GeoMathTest` and `RelayCryptoTest`
   (vectors check) with kotlinc. Fails if Kotlin crypto drifts from JS.
3. **build-apk** (needs 1+2): JDK 17 → install SDK packages
   (`platforms;android-33`, `build-tools;33.0.2`) → `gradle :app:assembleRelease`
   with `native/` as working dir → rename to `pingpoint.apk`.
4. **publish**: upload artifact; on tag `v*`, create GitHub Release with the
   §3 bundle + `SHA256SUMS.txt` (softprops/action-gh-release).

Not in CI: relay deploy (token stays on Kodi's phone — deliberate), web
hosting (single file, attached to releases; GitHub Pages optional later).

## 6. Deploy order (first unified release)

1. Kodi creates empty repo `pingpoint` on GitHub (2 minutes, his account).
2. Merlin pushes the §1 layout (everything except `.github/workflows/`).
3. Kodi pastes `build-apk.yml` into `.github/workflows/` via web editor.
4. CI runs: relay tests → Kotlin tests → APK → artifact. Merlin verifies
   the run + APK badging/signature before claiming anything.
5. Kodi installs the CI APK (or the local one — same key, updates cleanly).
6. Kodi deploys relay in Termux: `bash deploy-relay.sh` (needs
   `relay-worker.js` beside it). Script prints the workers.dev URL.
7. Paste URL into app + web section 4. Two-phone test (§7).
8. Tag `v2.0.0`, publish release bundle, update `CHANGELOG.md` + memory.

Later releases: bump `VERSION`, push, CI builds, tag. Relay redeploy only
when `relay-worker.js` changed (script is idempotent — update path built in).

## 7. Kodi's first-run checklist (exact steps)

**A. Install + ping (5 min)**
1. Download `pingpoint.apk`, tap it, allow install if Android asks.
2. Open PingPoint → allow **Location** when asked (fine/precise).
3. Tap **📡 Ping** → tap **Allow** → wait ~12 s. Expect: coordinates,
   ± accuracy, satellite count, beeps. Screenshot the readout for Merlin.
4. Tap **📶 Refresh cell**, **🛜 Scan Wi-Fi**, **🔵 Scan BLE** once each —
   confirms the radio panels work on the One Action.

**B. Deploy the relay (5 min, Termux)**
5. Download `deploy-relay.sh` + `relay-worker.js` into the same folder.
6. In Termux: `cd` to that folder → `bash deploy-relay.sh`.
7. It should end with "It's live" + `https://pingpoint-relay.…workers.dev`.
   Any error: paste the exact text to Merlin, don't retry blindly.

**C. Two-phone encrypted test (5 min)**
8. On the One Action: paste the relay URL into the app → **🔐 Create code + share**
   → allow location → note the `XXXX-XXXX-XXXX` code + notification showing.
9. On a second phone/browser: open `pingpoint.html`, section 4, paste the
   same relay URL + code → **Watch**. Expect the pin within ~15 s.
10. Walk 50 m. Pin should follow; viewer reads count rises on the sharer.
11. Tap **Stop + erase** (notification or app). Viewer must show
    "Sharing ended" within one poll (~15 s). Code must no longer work.
12. Report back: ping screenshot, relay URL, and pass/fail on steps 9–11.

**Done means:** A4 panels populated, B7 health OK, C11 erase confirmed.
Anything less is reported as exactly which step failed.

## 8. Top recommendations

1. **Single repo, single version** — kills the "which build is this?" problem
   that bit Merlin Launcher; `VERSION` file + tag + release bundle.
2. **Tests gate the APK in CI** — relay E2E + Kotlin vectors run before any
   build publishes; crypto drift between JS/Kotlin becomes impossible to ship.
3. **Relay deploy stays manual + on-phone** — token never enters CI or chat;
   idempotent script makes redeploys one command.
4. **Delete the v1/backups at repo creation** — one canonical copy of each
   thing; git history replaces backup files.
5. **First-run checklist is the acceptance test** — v2.0.0 isn't "done"
   until step C11 (erase confirmed on a second device) passes on real phones.
