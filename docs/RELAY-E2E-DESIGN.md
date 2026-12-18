# PingPoint Relay v2 — End-to-End Encrypted Design

Status: **design only.** Nothing here is deployed, and `location-worker.js` is
unchanged. This document specifies the upgrade to implement before the relay is
deployed for the first time.

Goal: two phones share/watch live location through a Cloudflare Worker relay
such that **the server never sees latitude/longitude, a phone number, a name, or
any key that can decrypt a location** — while staying on the Cloudflare free
tier and working identically in browser WebCrypto today and native Kotlin later.

---

## 1. What is wrong with the current draft (v1)

Read from `location-worker.js` and section 4 of `pingpoint.html` as they stand:

| # | Problem | Consequence |
|---|---------|-------------|
| 1 | `POST /location {phone, pin, lat, lng, acc}` — plaintext coordinates | Server (and anyone who compromises/logs it) sees exact live location |
| 2 | Phone number is the lookup key | Server builds a number → location map; number is a permanent, guessable identifier |
| 3 | PIN sent in plaintext on every request, and in the **URL** on `GET` | PIN lands in logs, browser history, proxies; anyone with it has full access |
| 4 | Stored verifier is unsalted fast `SHA-256(phone:pin)` | A leaked DB + a 4-digit PIN = cracked instantly offline |
| 5 | One credential for read + write + delete | A viewer can overwrite the pin with a fake location or delete it |
| 6 | First poster claims the number ("set on first post") | Anyone can squat a number before its owner |
| 7 | No sequence number / timestamp check | Old points can be replayed; viewer can't tell fresh from stale except server `ts` |
| 8 | Fixed 24 h expiry, no session concept | Sharing outlives the reason it was started |
| 9 | All rooms in one Durable Object (`idFromName('main')`), in-memory IP rate map | Single hot spot; rate limits reset on eviction; one room's abuse affects all |
| 10 | Client loads Leaflet from a public CDN (`unpkg.com`) with no SRI | A compromised CDN script runs on the page that holds the keys and can steal them — this alone would defeat E2E |
| 11 | Map tiles from OpenStreetMap | Tile provider sees which map area the viewer is looking at ≈ the sharer's location |

The good parts to keep: latest-point-only storage, PIN required at all, rate
limiting, body-size cap, security headers, `no-store`, separate worker from
Quantum Signal, visible sharing + stop/erase in the client.

Because v1 was **never deployed**, there is no production data to migrate. The
"migration" in §11 is a code replacement done before first deploy, which is
the cheapest moment to make this change.

---

## 2. Design principles

1. **Sharer-initiated only.** A room exists only because the phone being
   located created it, on that phone, with a chosen duration. There is no
   endpoint by which a viewer can request, trigger, speed up, or sharpen
   someone else's location.
2. **Server is a blind mailbox.** It stores one ciphertext per room, token
   hashes, and expiry times. It cannot decrypt, and it holds nothing that
   identifies a person (no number, no name, no account).
3. **Capability separation.** Read, write, and delete are different secrets.
   The viewer gets read + decrypt only. Only the sharer's phone can write,
   extend, or erase.
4. **Short-lived by default.** Sessions expire in minutes-to-hours, hard cap
   24 h, no indefinite sharing, no history/trail stored anywhere server-side.
5. **Honest metadata.** §9 lists exactly what the server still sees. We do not
   claim anonymity we don't provide.
6. **No home-grown primitives.** AES-GCM, HKDF, PBKDF2, SHA-256, HMAC — all
   available in WebCrypto and in Kotlin/JCA with identical outputs, pinned down
   by shared test vectors (§12).

---

## 3. Pairing: rooms instead of phone numbers

### 3.1 The secrets

When the sharer taps **Start sharing**, their phone generates, locally:

- **`viewerSecret`** — the secret the viewer needs (decrypt + read). Two forms:
  - **QR / link form (recommended):** 32 random bytes from
    `crypto.getRandomValues` (256-bit).
  - **Typed-code form:** 11 Crockford-base32 characters (55 bits of entropy,
    alphabet excludes `I L O U`) + 1 checksum character, displayed grouped:
    `XXXX-XXXX-XXXX`. The checksum catches typos before any network call.
- **`writeToken`** — 32 random bytes, **never leaves the sharer's phone**.
- **`deleteToken`** — 32 random bytes, **never leaves the sharer's phone**.
  (Separate from `writeToken` so a future "let a second device of mine also
  publish" feature doesn't hand out erase rights.)

No phone number is asked for, stored, or transmitted at any point. The label
("Kodi", "My phone") lives *inside* the encrypted payload (§5).

### 3.2 Key derivation (exact spec, both platforms)

Input keying material (IKM):

- QR/link form: `IKM = viewerSecret` (32 bytes).
- Typed-code form: `IKM = PBKDF2-HMAC-SHA256(password = normalized code,
  salt = "pingpoint-v2-code", iterations = 600,000, output = 32 bytes)`.
  Normalization: uppercase, strip `-` and spaces, map `O→0, I/L→1` before
  checksum validation. 600k iterations is the current OWASP recommendation for
  PBKDF2-HMAC-SHA256; it costs ~0.3–1 s once per join on a phone, which is
  acceptable for a join action and makes offline guessing of a 55-bit code
  infeasible even if an attacker obtains a ciphertext. (The fixed salt means a
  precomputed table would be reusable across rooms, but precomputing a 55-bit
  space at 600k iterations per guess is not a realistic attack; a per-room salt
  is impossible here because the joining phone must derive the lookup ID
  *before* it can ask the server anything.)
- Optional extra passphrase (advanced setting, off by default): if the sharer
  sets one, the viewer must type it too; it is appended to the PBKDF2 password
  (`code + "\n" + passphrase`) or, for QR form, run through the same PBKDF2.
  A PIN/passphrase is **never sufficient alone** — a 6-digit PIN is ~20 bits
  and would fall to offline attack in minutes; it only ever adds to the code.

Then, domain-separated subkeys via HKDF-SHA256
(`salt = "pingpoint-v2"`, distinct `info` per purpose):

```
lookupId  = HKDF(IKM, info="lookup",    16 bytes)   → base64url, sent to server
encKey    = HKDF(IKM, info="enc",       32 bytes)   → AES-256-GCM key, never sent
readToken = HKDF(IKM, info="read-auth", 32 bytes)   → sent as Bearer token
```

HKDF outputs for different `info` values are independent: the server seeing
`lookupId` and `readToken` learns nothing about `encKey`. The server stores
only `SHA-256(lookupId)` as the room key and `SHA-256(readToken)`,
`SHA-256(writeToken)`, `SHA-256(deleteToken)` as verifiers, compared in
constant time (`crypto.subtle.timingSafeEqual` on Workers).

### 3.3 How the viewer joins

- **QR code** shown on the sharer's phone encodes a URL whose **fragment**
  carries the secret:
  `https://<host>/pingpoint.html#join=v2.<base64url(viewerSecret)>`
  URL fragments are never sent in HTTP requests, so the secret does not reach
  the relay, the tile server, or any log. In the native app the same payload
  becomes a deep link (`pingpoint://join/v2/<secret>`).
- **Share link** is the same URL via the OS share sheet. The UI must say
  plainly: *"Anyone with this link can watch until it expires. Send it only to
  who you mean to."* Link forwarding is the main residual risk (§10); the
  mitigations are short expiry, revoke/rotate (§7), and optional per-viewer
  approval (§8.3).
- **Typed code:** viewer types `XXXX-XXXX-XXXX`; their phone derives IKM →
  `lookupId`/`encKey`/`readToken` locally and starts polling. The code itself
  is never transmitted.
- There is deliberately **no** "enter their phone number" path and no
  directory to search. If you don't have the link/code, the room is
  indistinguishable from nonexistent (128-bit lookup ID).

---

## 4. Session parameters chosen by the sharer

At share-start, the sharer's phone picks (and the server enforces the caps):

| Parameter | Choices | Default | Hard cap |
|-----------|---------|---------|----------|
| Session TTL | 15 min / 1 h / 4 h / 12 h | 1 h | 24 h total including extensions |
| Update interval | 10 s / 15 s / 30 s / 60 s | 15 s | min 10 s (rate limit, §8) |
| Precision | Exact / ~100 m / ~1 km | Exact | — (see below) |
| Point TTL (staleness) | derived: max(2× interval, 60 s), ≤ 5 min | — | 5 min |

- **Precision reduction** happens on the sharer's phone *before* encryption:
  coordinates are snapped to a ~100 m or ~1 km grid and accuracy is reported
  as that grid size. The viewer UI shows "approximate area" instead of a pin.
  This is a real anti-stalking control: "I'm in this neighbourhood" without a
  doorstep.
- **Extension** requires the sharer to tap "Extend" on their own phone
  (`writeToken`), in ≤ session-TTL increments, never past 24 h from creation.
  After that, a brand-new room/code is required — re-consent, not a silent
  rollover.
- **Fixed cadence:** the sharer publishes on the interval whether or not it
  moved (re-encrypting the same coordinates with a new sequence number), so
  update timing doesn't leak "started/stopped moving" to the server.

---

## 5. Encrypted point format

Plaintext (JSON, UTF-8), padded with trailing spaces to a fixed **384 bytes**
so ciphertext length reveals nothing (label length, presence of speed, etc.):

```json
{ "v":2, "lat":34.7304, "lng":-86.5861, "acc":8, "alt":null, "spd":null,
  "hdg":null, "label":"Kodi", "ts":1766000000000, "seq":42,
  "precision":"exact", "battery":null }
```

Encryption: **AES-256-GCM**, `encKey` from §3.2.

- **Nonce:** 12 bytes = 4-byte per-room random salt (generated at room
  creation, sent in the clear with each point — it is not secret) ‖ 8-byte
  big-endian `seq`. Sequence-derived nonces guarantee uniqueness under the key
  without relying on RNG quality per message; `seq` is monotonic (§6), so a
  nonce can never repeat within a room, and each room has a fresh key anyway.
- **AAD (additional authenticated data):**
  `"pingpoint-v2" ‖ SHA-256(lookupId) ‖ seq (8-byte BE) ‖ sentAtBucket`
  where `sentAtBucket` is the sender's clock floored to the minute. This binds
  the ciphertext to this room and this sequence slot: a ciphertext copied to
  another room, or replayed into a later slot, fails authentication on the
  viewer's phone even if the server (or an attacker) tries it.
- Wire body for publishing (all base64url, no padding):
  `{ "v":2, "seq":42, "salt":"…", "sentAtBucket":29433334, "ct":"…" }`
  Total ≈ 550 bytes — well under a 2 KB body cap.
- The server validates only shape: version, integer `seq`, lengths, TTL. It
  **cannot** validate coordinates (it can't see them) — that check moves to
  the viewer after decryption (lat/lng range, accuracy sanity), which must
  treat decrypted-but-absurd values as a corrupt/malicious point and say so.

What this does **not** provide: forward secrecy against later compromise of
`viewerSecret`. Whoever obtains the secret can decrypt any ciphertext they
also obtain. Mitigations are structural: server keeps only the latest point,
deletes on stop/expiry (§7), and each session uses a fresh secret. A ratchet /
ephemeral-ECDH design was considered and rejected for v2: the viewer often
joins after sharing starts, both sides would need an authenticated key
exchange through an untrusted relay, and the QR secret already authenticates
the channel — complexity and bug risk outweigh the gain at this scale. It can
be revisited as v3 if multi-day sharing ever becomes a requirement (it
shouldn't).

---

## 6. Replay and freshness protection

Three independent checks, because each catches a different attacker:

1. **Server-side monotonic `seq`:** the room stores `lastSeq`; a publish with
   `seq <= lastSeq` is rejected `409`. An attacker (or a buggy client) cannot
   roll the pin back to an old point. `seq` starts at 1 and increments per
   publish; it is inside the AAD and the plaintext, so it can't be edited
   without breaking decryption.
2. **Viewer-side `seq` + `ts`:** the viewer ignores any point with
   `seq <=` last seen, rejects `ts` more than 5 minutes in the future (clock
   skew allowance), and renders points older than the point TTL as **stale**
   (grey pin, "last seen 6 min ago — sharing may have stopped") rather than
   pretending they're live.
3. **Server receipt time:** the server stamps `receivedAt` itself and returns
   it with the ciphertext; expiry/staleness decisions use server time, not
   sender-claimed time, so a sender can't keep a point "fresh" forever by
   lying about `ts`.

Polling uses `If-None-Match: <seq>`; unchanged point → `304` with no body.
That cuts viewer traffic and makes "nothing new" unambiguous.

---

## 7. Stop, erase, revoke, rotate

- **Stop + erase (sharer, one tap, always visible):**
  `DELETE /v2/rooms/:lookupId` with `deleteToken`. Server deletes the point
  and room row immediately and keeps only a **tombstone**
  (`SHA-256(lookupId)` + expiry timestamp) until the original session expiry,
  so the same room cannot be resurrected and an old ciphertext cannot be
  re-posted into it. Viewer polls then return `410 Gone`, and the viewer UI
  says "Sharing ended" instead of showing a frozen pin.
- **Auto-erase:** each room's Durable Object sets an **alarm** at session
  expiry (and at point-TTL after the last publish) and deletes itself — no
  cron job, no "we'll clean up later". Lazy expiry checks on every request
  back this up if an alarm is ever missed.
- **Revoke/rotate:** if a link was forwarded to the wrong person, the sharer
  taps "New code" — old room is deleted as above, a fresh room/secret is
  created, and the sharer re-shares the new QR/link. Old viewers are cut off
  at their next poll (≤ 15 s). There is no way to selectively un-share from
  one holder of a shared link; rotation is the honest mechanism, and the UI
  should say so.
- **Pause:** sharer can pause publishing without ending the session; viewer
  sees the point go stale with a "paused" state only if the sharer chooses to
  send a final encrypted `{"state":"paused"}` point — otherwise it just looks
  like sharing stopped, which is also fine and reveals less.

---

## 8. Rate limiting and abuse resistance

### 8.1 Limits (server-enforced)

| Scope | Limit | Why |
|-------|-------|-----|
| Publish per room | 1 per 8 s sustained (burst 3) | Interval floor; stops a stolen `writeToken` flooding |
| Read per room | 1 per 5 s per source IP; `304`s cheaper | Polling is 15 s; faster is abuse or a bug |
| Room creation per IP | 10 / hour, 30 / day | Room spam / storage abuse |
| Failed auth per room | 20 / hour → room locks reads for 15 min, sharer notified in status | Online guessing of tokens (already 256-bit, but cheap to add) |
| Body size | 2 KB publish, 1 KB create | Ciphertext is fixed-size; anything bigger is wrong |
| Concurrent rooms | Global soft cap with `503` + `Retry-After` | Free-tier protection |

Per-room limits live in the room's Durable Object (authoritative, survives
eviction). Per-IP limits are best-effort in the Worker isolate plus
Cloudflare's own protections; if creation spam ever materializes, add
Turnstile on the web create flow (free) before reaching for proof-of-work,
which punishes exactly the low-end phones this app targets.

### 8.2 Anti-stalking / consent safeguards (product rules, not just crypto)

- Sharing can only be **started on the located phone**, with an explicit
  duration and precision choice. No remote start, no "request location"
  push, no viewer-initiated ping of any kind.
- While sharing: persistent, unmissable indicator — in-app banner + (native)
  foreground-service notification that cannot be swiped away, showing
  time remaining and a Stop button. Periodic reminder (e.g. every 30 min,
  subtle vibration + banner refresh) so sharing is never forgotten.
- The sharer can see **how many viewers have read** and when the last read
  happened (`GET /v2/rooms/:lookupId/status` with `writeToken` returns
  `readCount`, `lastReadAt`, `expiresAt` — counts only, no viewer identity).
  A link that suddenly has 40 readers is visible to the person being located.
- Viewer cannot obtain history: server holds one point, viewer client shows
  current point only and does not draw a trail by default. (A viewer can
  always screenshot or record what they legitimately see — no design prevents
  that, and the share UI should not pretend otherwise.)
- No stealth/background-hidden mode will be built, and the native app must
  not request background-location permission beyond the visible foreground
  service session.
- Quick-stop from the notification shade; stopping never requires a PIN,
  biometric, or the viewer's cooperation.

### 8.3 Optional v2.1: per-viewer approval

For users who share beyond one trusted person: viewer joins in a `pending`
state with a self-generated viewer ID + short fingerprint shown on both
phones; the sharer approves that specific viewer, who receives a per-viewer
read sub-token (server stores its hash; `encKey` still comes from the shared
secret). Revoking one viewer then doesn't require rotating for everyone.
This adds real state-machine complexity — implement only after v2 core is
tested on two physical phones.

---

## 9. Metadata: what the server still sees

E2E encryption hides content, not existence. The relay operator (and
Cloudflare as platform) can observe:

- IP addresses of sharer and viewer(s), and that they are in the same room —
  i.e. **who is sharing with whom, when, and for how long**, plus approximate
  location from IP geolocation (city-level, sometimes better on mobile
  carriers).
- Session start/stop, chosen TTL, update cadence (fixed by design, §4),
  ciphertext size (fixed by padding, §5), read counts and poll timing.
- User-Agent / TLS fingerprint of both clients.

Mitigations in this design: no accounts, no phone numbers, no names, no
location content, latest-point-only, aggressive deletion, no application
logging of IPs/tokens/bodies (and Cloudflare log retention kept at minimum),
fixed size + fixed cadence. Not mitigated: IP-level correlation — that would
require Tor/mixnet transport, which is out of scope and would break the
free-tier/simple-client constraints. The app must not claim "anonymous"; the
accurate claim is **"the server cannot see your location or who you are, but
it can see that two devices shared for an hour."**

Two client-side leaks to fix alongside the relay, or E2E is theatre:

1. **CDN scripts:** self-host Leaflet (or pin with SRI + CSP
   `script-src 'self'`), because any script on the page can read the fragment
   secret and decrypted coordinates.
2. **Map tiles:** tile requests reveal the viewed area to the tile provider.
   Options in order of preference: (a) proxy tiles through the Worker with a
   shared cache and quantized tile coordinates at low zoom — the relay already
   knows a session exists, and caching mixes many users' tiles; (b) use a
   tile provider with a no-logging policy and disclose it; (c) at minimum,
   disclose in-app that the map provider sees roughly the area being viewed.
   Do not silently keep the current OpenStreetMap direct-tile behaviour while
   marketing E2E.

---

## 10. Threat model summary

| Threat | Result under this design |
|--------|--------------------------|
| Server compromise / curious operator | Sees ciphertext + metadata (§9); cannot decrypt; no numbers/names to leak |
| Database leak after the fact | Latest ciphertext per active room + token hashes; expired/stopped rooms already deleted |
| Network attacker | TLS everywhere; tokens in `Authorization` header, never URLs; HSTS kept from v1 |
| Guessing a room/code | 128-bit lookup ID; 55-bit typed code + PBKDF2-600k for offline; rate limits + lockout online |
| Viewer tries to fake/delete the pin | Impossible: viewer holds neither `writeToken` nor `deleteToken` |
| Replay of an old point | Rejected by server `seq`, viewer `seq`/`ts`, AAD binding (§6) |
| Link forwarded to a third party | They can watch until expiry/rotation — mitigated by short TTL, read-count visibility, rotate (§7), optional approval (§8.3). **Residual risk, disclosed in UI** |
| Malicious/compromised viewer phone | Sees whatever it was shown; can record it. Out of scope for any sharing system |
| Sharer's phone stolen while sharing | Stop requires no PIN by design (safety > lockout); session still expires on its own |
| DoS / spam | Per-room + per-IP limits, body caps, global cap, free-tier headroom (§11.3) |
| CDN / tile provider (§9) | Must be fixed client-side as specified, or they bypass E2E entirely |

---

## 11. Concrete migration plan

### 11.1 Endpoints (v2 replaces v1 wholesale; v1 never deployed)

```
POST   /v2/rooms                          create room
       body: { v:2, lookupId, readHash, writeHash, deleteHash,
               ttlSec, pointTtlSec, intervalSec }
       → 201 { expiresAt }        409 if lookupId already exists (no squatting:
                                    existence requires knowing the 128-bit ID)
PUT    /v2/rooms/:lookupId/point          publish (Authorization: Bearer writeToken)
       body: { v:2, seq, salt, sentAtBucket, ct }
       → 204                      409 replay/stale seq · 410 expired · 429 too fast
GET    /v2/rooms/:lookupId/point          read (Authorization: Bearer readToken)
       header: If-None-Match: <seq>
       → 200 { seq, salt, sentAtBucket, ct, receivedAt, expiresAt }
         304 unchanged · 404 unknown · 410 ended/expired
GET    /v2/rooms/:lookupId/status         sharer view (Bearer writeToken)
       → 200 { expiresAt, lastSeq, readCount, lastReadAt }
POST   /v2/rooms/:lookupId/extend         (Bearer writeToken) { ttlSec }
       → 200 { expiresAt }        403 if it would exceed 24 h from creation
DELETE /v2/rooms/:lookupId                stop + erase (Bearer deleteToken)
       → 204 (tombstone kept until original expiry)
GET    /health                            → { ok:true, version:2 }
```

Removed: `POST /location`, `GET /location?phone=&pin=`,
`POST /location/delete`, `normPhone`, the `loc` table, plaintext `lat/lng`
anywhere. CORS tightened from `*` to the app's own origin(s) once hosted;
keep the v1 security headers (`no-store`, `nosniff`, HSTS, referrer policy).

### 11.2 Storage schema

One Durable Object **per room**: `env.ROOM.get(env.ROOM.idFromName(sha256hex(lookupId)))`.
Isolation per room, per-room alarms, no single hot object, and deleting a
room deletes its object storage wholesale.

```sql
CREATE TABLE meta(
  created_at   INTEGER NOT NULL,
  expires_at   INTEGER NOT NULL,
  point_ttl_ms INTEGER NOT NULL,
  interval_ms  INTEGER NOT NULL,
  read_hash    TEXT NOT NULL,   -- SHA-256 hex of readToken
  write_hash   TEXT NOT NULL,
  delete_hash  TEXT NOT NULL,
  last_seq     INTEGER NOT NULL DEFAULT 0,
  read_count   INTEGER NOT NULL DEFAULT 0,
  last_read_at INTEGER,
  tombstone    INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE point(            -- zero or one row, ever
  seq INTEGER NOT NULL, salt TEXT NOT NULL, sent_bucket INTEGER NOT NULL,
  ct TEXT NOT NULL, received_at INTEGER NOT NULL
);
```

`wrangler.toml` changes vs the README draft: binding name `LOC` → `ROOM`,
class `LocHub` → `RoomHub`, same SQLite migration style
(`new_sqlite_classes = ["RoomHub"]`), still a **separate worker** from Quantum
Signal. Alarm set to `min(expires_at, last_publish + point_ttl)` on each
publish; alarm handler deletes point, then room storage at session expiry.

### 11.3 Free-tier budget

One 1-hour session at 15 s: sharer 240 publishes + viewer ~240 polls (mostly
`304`) + create/delete ≈ **500 requests**, 1 Durable Object, a few KB of
storage, 1 alarm. Even 100 such sessions/day ≈ 50k requests — inside the
Workers free tier (100k requests/day) with headroom; verify current
Durable Objects free-plan limits at deploy time, as Cloudflare adjusts them.
Polling is chosen over WebSockets deliberately: simpler, stateless-friendly,
and `304`s make it cheap; revisit only if sub-5-second updates are ever
needed.

### 11.4 Client changes (`pingpoint.html` section 4, later Kotlin)

- Remove phone-number and PIN fields entirely.
- Sharer flow: duration + precision + interval pickers → **Start sharing** →
  QR code + share-link button + typed code display → live banner with
  countdown, viewer read count, **Stop + erase**, **Extend**, **New code**.
- Viewer flow: open link/QR or type code → poll with `If-None-Match` →
  decrypt locally → pin / approximate-area circle / stale state / "sharing
  ended" state, each visually distinct.
- Self-host Leaflet + CSP + SRI (§9); decide tile strategy (§9) before
  calling it E2E in any UI text.
- Kotlin parity: `PBKDF2WithHmacSHA256`, HKDF implemented over `Mac`
  HmacSHA256 (JCA has no HKDF before newer APIs — implement the 20-line
  extract/expand and pin it with test vectors), `AES/GCM/NoPadding`,
  base64url without padding, UTF-8 JSON, secrets wrapped by an Android
  Keystore key at rest, `FLAG_SECURE` on the QR screen, foreground-service
  notification with Stop action for the whole session.

### 11.5 Implementation order

1. Crypto module + test vectors (§12) in JS; verify in Node and Chrome.
2. Worker v2 (`RoomHub`, endpoints above) + unit tests against a local
   `wrangler dev`; **do not deploy** until step 4 passes.
3. Client section-4 rewrite against local worker; two-browser test
   (share → watch → stop → `410`; replay an old body → `409`; wrong code →
   indistinguishable `404`/decrypt failure).
4. Security checklist pass: no plaintext coords in any request/log (grep the
   worker for `lat`/`lng`/`phone` — should be zero hits), tokens never in
   URLs, tombstone + alarm deletion observed, rate limits observed.
5. Deploy as its own worker (Kodi's Cloudflare token stays on his phone;
   deploy step is his, per existing rule), then a real two-phone test on the
   Motorola before claiming it works.
6. Only then consider §8.3 per-viewer approval and the tile-proxy decision.

---

## 12. Test vectors (required before any deploy)

A single `vectors.json` consumed by both the JS and Kotlin test suites,
covering at minimum:

- Typed code → PBKDF2 → IKM → HKDF subkeys (`lookupId`, `encKey`,
  `readToken`) for a fixed code.
- QR secret → HKDF subkeys for a fixed 32-byte secret.
- AES-GCM encrypt/decrypt of a fixed padded payload with fixed
  key/nonce/AAD, including AAD-mismatch and wrong-room rejection.
- Nonce construction from salt + seq; seq `409` replay case.
- Code checksum accept/reject; normalization (`o→0`, `i/l→1`, hyphens).
- Precision snapping at 100 m / 1 km (same input → same snapped output on
  both platforms).

If JS and Kotlin ever disagree on a vector, the vector wins and the code is
wrong — that is the entire point of writing them down first.

---

## 13. Decisions needing Kodi's input (not blockers for implementation)

1. Default session length: 1 h proposed. Longer defaults = more forgotten
   sharing; shorter = more re-sharing friction.
2. Tile strategy (§9): Worker tile proxy vs disclosed third-party tiles.
   Affects how strong the privacy claim in the UI can honestly be.
3. Whether per-viewer approval (§8.3) is wanted at all, given rotation
   already covers the forwarded-link case.
4. Hosting origin for the page/QR links (determines CORS allowlist and the
   deep-link scheme for the future native app).
