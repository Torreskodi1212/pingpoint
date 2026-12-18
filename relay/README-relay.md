# PingPoint Relay v2 — end-to-end encrypted

Built 2026-12-18. Design: `../RELAY-E2E-DESIGN.md`. **Not deployed yet** —
deploy is Kodi's step (his Cloudflare token stays on his phone).

## What the server can and cannot see
- **Cannot see:** latitude/longitude, label, phone number, name, the code/secret,
  or any key that decrypts a point. Points are AES-256-GCM encrypted on the
  sharer's phone; the server stores one fixed-size (384-byte padded) ciphertext.
- **Can see:** that two devices shared in a room, when, for how long, IP
  addresses, read counts. No accounts, no history, latest point only.
- Rooms exist only because the located phone created one. There is no way to
  request, trigger, or sharpen someone else's location. Viewers cannot fake
  or delete the pin (separate write/delete tokens never leave the sharer).

## Pieces
- `relay-worker.js` — Cloudflare Worker, one Durable Object per room
  (`RoomHub`), alarm self-deletion, tombstone after stop/erase, monotonic
  sequence replay rejection, ETag polling, per-room rate limits, failed-auth
  lockout, 24 h hard cap. Grep it: no coordinates, no phone numbers.
- `relay-crypto.js` — browser/Node crypto (also inlined into `pingpoint.html`).
- `../native/.../RelayCrypto.kt` — byte-identical Kotlin version.
- `vectors.json` — shared test vectors; JS and Kotlin both pass them exactly.
- `test-relay.mjs` — full end-to-end test with a mock Durable Object:
  create → publish → read/decrypt → replay 409 → viewer-write/delete rejected →
  extend cap → stop/erase 410 → tombstone → expiry. All passing 2026-12-18.
- `deploy-relay.sh` — Termux deploy using `~/.cf-token`, same pattern as
  Quantum Signal's cloudflare.sh. Creates a **separate** worker
  `pingpoint-relay`; Quantum Signal is untouched.
- `wrangler.toml` — if deploying with wrangler instead of the script.

## Pairing
- **Link mode (web):** 256-bit secret in the URL fragment (`#join=v2.…`) —
  fragments never reach any server. Anyone with the link can watch until expiry.
- **Code mode (web + native):** `XXXX-XXXX-XXXX`, 55 bits + checksum,
  PBKDF2-HMAC-SHA256 600k iterations → HKDF subkeys (lookup / enc / read-auth).
  The code itself is never transmitted.

## Deploy (Kodi, in Termux)
1. Download `deploy-relay.sh` + `relay-worker.js` into the same folder.
2. `bash deploy-relay.sh`
3. It prints `https://pingpoint-relay.<subdomain>.workers.dev` and checks `/health`.
4. Paste that URL into PingPoint section 4 (web) or the relay URL field (app).
5. Two-phone test: phone A Start sharing → give code/link to phone B → Watch.
   Then Stop + erase on A; B should see "Sharing ended" within one poll.

## Known limits / next
- Map tiles (OpenStreetMap) see roughly the viewed area; Leaflet CDN is now
  SRI-pinned. Tile proxy is the remaining privacy upgrade if wanted.
- No forward secrecy vs later secret compromise; short sessions + fresh
  secret per session + latest-point-only are the mitigations.
- Native share defaults: code mode, exact precision, 1 h (web has pickers).
- Not yet live-tested: no deploy, no two-phone test as of 2026-12-18.
