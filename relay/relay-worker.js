// PingPoint Relay v2 — end-to-end encrypted location mailbox.
// The server NEVER sees latitude, longitude, a label, a phone number, or any
// key that can decrypt a point. It stores, per room: token hashes, expiry,
// and ONE fixed-size ciphertext. Rooms are created only by the phone being
// located; there is no endpoint to request someone else's location.
// Deploy as its OWN worker (never inside Quantum Signal). See README-relay.md.

const CORS = {
  'access-control-allow-origin': '*',
  'access-control-allow-headers': 'content-type, authorization, if-none-match',
  'access-control-allow-methods': 'GET,PUT,POST,DELETE,OPTIONS',
  'access-control-expose-headers': 'etag',
  'access-control-max-age': '86400',
};
const SEC = {
  'strict-transport-security': 'max-age=31536000; includeSubDomains',
  'x-content-type-options': 'nosniff',
  'x-frame-options': 'DENY',
  'referrer-policy': 'no-referrer',
  'cache-control': 'no-store',
};
const reply = (o, c = 200, extra = {}) =>
  new Response(o === null ? null : JSON.stringify(o),
    { status: c, headers: { 'content-type': 'application/json', ...CORS, ...SEC, ...extra } });

const sha256hex = async (s) =>
  [...new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(String(s))))]
    .map(b => b.toString(16).padStart(2, '0')).join('');

/* Constant-time compare of two hex strings. */
function timingSafeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
const isHex64 = s => typeof s === 'string' && /^[0-9a-f]{64}$/.test(s);
const isLookupId = s => typeof s === 'string' && /^[A-Za-z0-9_-]{22}$/.test(s); // 16 bytes b64url
const CT_B64_LEN = 534; // 384-byte padded plaintext + 16-byte GCM tag, base64url no padding

/* Best-effort per-IP room-creation limit (per isolate; per-room limits are
   authoritative inside the Durable Object). */
const createHits = new Map();
function createLimited(ip, now) {
  const hourAgo = now - 3600_000;
  const hits = (createHits.get(ip) || []).filter(t => t > hourAgo);
  hits.push(now);
  createHits.set(ip, hits);
  if (createHits.size > 5000) createHits.clear();
  return hits.length > 10;
}

export default {
  async fetch(req, env) {
    if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: { ...CORS, ...SEC } });
    const url = new URL(req.url);
    const path = url.pathname;
    if (path === '/health') return reply({ ok: true, version: 2, service: 'pingpoint-relay',
      features: ['e2e-rooms', 'tile-proxy'] });

    // GET /tiles/{z}/{x}/{y}.png — map tile proxy. The tile provider sees the
    // relay's IP and a shared cache, not each viewer's IP + exact viewport.
    // Honest limit: the relay operator can still see which tiles are fetched.
    const tm = path.match(/^\/tiles\/(\d{1,2})\/(\d+)\/(\d+)\.png$/);
    if (tm && req.method === 'GET') {
      const z = Number(tm[1]), x = Number(tm[2]), y = Number(tm[3]);
      const max = 2 ** z;
      if (z > 19 || x >= max || y >= max) return reply({ e: 'bad tile' }, 400);
      const cache = (typeof caches !== 'undefined' && caches.default) ? caches.default : null;
      const cacheKey = new Request(url.origin + url.pathname); // query cannot bust cache
      if (cache) {
        const hit = await cache.match(cacheKey);
        if (hit) return hit;
      }
      const upstream = await fetch(`https://tile.openstreetmap.org/${z}/${x}/${y}.png`, {
        headers: { 'user-agent': 'PingPoint-Relay/2.0 (personal location app; tile proxy with cache)' },
      });
      if (!upstream.ok) return reply({ e: 'tile unavailable' }, 502);
      const res = new Response(upstream.body, {
        status: 200,
        headers: {
          'content-type': 'image/png',
          'cache-control': 'public, max-age=604800, immutable',
          'access-control-allow-origin': '*',
          'x-content-type-options': 'nosniff',
        },
      });
      if (cache) await cache.put(cacheKey, res.clone());
      return res;
    }

    // POST /v2/rooms — create (body carries lookupId; DO is keyed by its hash)
    if (path === '/v2/rooms' && req.method === 'POST') {
      const ip = req.headers.get('cf-connecting-ip') || '?';
      if (createLimited(ip, Date.now())) return reply({ e: 'too many rooms — try later' }, 429);
      const raw = await req.text();
      if (raw.length > 1024) return reply({ e: 'too large' }, 413);
      let body; try { body = JSON.parse(raw); } catch { return reply({ e: 'bad json' }, 400); }
      if (!isLookupId(body.lookupId)) return reply({ e: 'bad lookupId' }, 400);
      const id = env.ROOM.idFromName(await sha256hex(body.lookupId));
      return env.ROOM.get(id).fetch(new Request(req.url, {
        method: 'POST', headers: req.headers, body: raw,
      }));
    }

    // /v2/rooms/:lookupId[/point|/status|/extend]
    const m = path.match(/^\/v2\/rooms\/([A-Za-z0-9_-]{22})(\/(point|status|extend))?$/);
    if (m) {
      const id = env.ROOM.idFromName(await sha256hex(m[1]));
      return env.ROOM.get(id).fetch(req);
    }
    return reply({ e: 'not found' }, 404);
  },
};

export class RoomHub {
  constructor(state) {
    this.state = state;
    this.storage = state.storage;
    this.nowFn = () => Date.now(); // tests override; production is wall clock
    this.readHits = new Map();     // ip -> last non-304 read time
    this.queue = Promise.resolve(); // serialize all room operations (no races)
    this.lastAuthWrite = 0;
  }

  async alarm() {
    const meta = await this.storage.get('meta');
    if (!meta) return;
    const now = this.nowFn();
    if (now >= meta.expiresAt) {
      // Session over: delete everything, keep only a tombstone until expiry+1h
      // so the room cannot be resurrected. A second alarm clears that too.
      if (meta.tombstone) { await this.storage.deleteAll(); return; }
      await this.storage.delete('point');
      meta.tombstone = true;
      await this.storage.put('meta', meta);
      await this.storage.setAlarm(now + 3600_000);
      return;
    }
    // Point went stale: drop it, keep the room until session expiry.
    const point = await this.storage.get('point');
    if (point && now - point.receivedAt > meta.pointTtlMs) await this.storage.delete('point');
    await this.storage.setAlarm(meta.expiresAt);
  }

  async auth(req, meta, kind) {
    const header = req.headers.get('authorization') || '';
    const token = header.startsWith('Bearer ') ? header.slice(7) : '';
    if (!token || token.length > 128) return false;
    const hash = await sha256hex(token);
    return timingSafeEqualHex(hash, meta[kind + 'Hash']);
  }

  async noteFailedAuth(meta, now) {
    const hourAgo = now - 3600_000;
    meta.failedAuth = (meta.failedAuth || []).filter(t => t > hourAgo);
    meta.failedAuth.push(now);
    if (meta.failedAuth.length >= 20) meta.readLockUntil = now + 15 * 60_000;
    // Throttle storage writes: failed auth must not become a write-DoS.
    if (meta.readLockUntil > now || now - this.lastAuthWrite > 60_000) {
      this.lastAuthWrite = now;
      await this.storage.put('meta', meta);
    }
  }

  async fetch(req) {
    // Serialize: a publish racing stop/erase must not resurrect the room.
    const run = () => this.fetchInner(req);
    const result = this.queue.then(run, run);
    this.queue = result.then(() => {}, () => {});
    return result;
  }

  async fetchInner(req) {
    const url = new URL(req.url);
    const path = url.pathname;
    const now = this.nowFn();
    const ip = req.headers.get('cf-connecting-ip') || '?';
    let meta = await this.storage.get('meta');

    /* ---- create ---- */
    if (path === '/v2/rooms' && req.method === 'POST') {
      if (meta && now < meta.expiresAt) return reply({ e: 'room already exists' }, 409);
      if (meta && meta.tombstone && now < meta.expiresAt + 3600_000)
        return reply({ e: 'room already exists' }, 409);
      const raw = await req.text();
      if (raw.length > 1024) return reply({ e: 'too large' }, 413);
      let b; try { b = JSON.parse(raw); } catch { return reply({ e: 'bad json' }, 400); }
      if (b.v !== 2 || !isLookupId(b.lookupId) ||
          !isHex64(b.readHash) || !isHex64(b.writeHash) || !isHex64(b.deleteHash) ||
          b.readHash === b.writeHash || b.readHash === b.deleteHash || b.writeHash === b.deleteHash)
        return reply({ e: 'bad room parameters' }, 400);
      const ttlSec = Math.min(Math.max(Number(b.ttlSec) || 3600, 60), 24 * 3600);
      const intervalSec = Math.min(Math.max(Number(b.intervalSec) || 15, 10), 3600);
      const pointTtlMs = Math.min(Math.max(2 * intervalSec, 60), 300) * 1000;
      meta = {
        createdAt: now, expiresAt: now + ttlSec * 1000,
        pointTtlMs, intervalMs: intervalSec * 1000,
        readHash: b.readHash, writeHash: b.writeHash, deleteHash: b.deleteHash,
        lastSeq: 0, readCount: 0, lastReadAt: null, tombstone: false,
        failedAuth: [], readLockUntil: 0, publishTimes: [],
      };
      await this.storage.put('meta', meta);
      await this.storage.delete('point');
      await this.storage.setAlarm(meta.expiresAt);
      return reply({ ok: true, expiresAt: meta.expiresAt }, 201);
    }

    if (!meta) return reply({ e: 'not found' }, 404);
    const expired = now >= meta.expiresAt;
    if (meta.tombstone || expired) {
      if (expired && !meta.tombstone) await this.alarm();
      return reply({ e: 'sharing ended', code: 'ended' }, 410);
    }

    /* ---- publish ---- */
    if (path.endsWith('/point') && req.method === 'PUT') {
      if (!(await this.auth(req, meta, 'write'))) {
        await this.noteFailedAuth(meta, now);
        return reply({ e: 'not found' }, 404);
      }
      const raw = await req.text();
      if (raw.length > 2048) return reply({ e: 'too large' }, 413);
      let b; try { b = JSON.parse(raw); } catch { return reply({ e: 'bad json' }, 400); }
      if (b.v !== 2 || !Number.isInteger(b.seq) || b.seq < 1 ||
          typeof b.salt !== 'string' || !/^[A-Za-z0-9_-]{6}$/.test(b.salt) ||
          !Number.isInteger(b.sentAtBucket) ||
          typeof b.ct !== 'string' || b.ct.length !== CT_B64_LEN ||
          !/^[A-Za-z0-9_-]+$/.test(b.ct))
        return reply({ e: 'bad point' }, 400);
      if (b.seq <= meta.lastSeq) return reply({ e: 'replay — sequence already used' }, 409);
      if (b.seq > meta.lastSeq + 1000000) return reply({ e: 'sequence jump too large' }, 400);
      // Publish rate: burst of 3, then at most 1 per 8 s.
      meta.publishTimes = (meta.publishTimes || []).filter(t => now - t < 60_000);
      const recent = meta.publishTimes.filter(t => now - t < 8000);
      if (meta.publishTimes.length >= 3 && recent.length >= 1)
        return reply({ e: 'publishing too fast' }, 429);
      meta.publishTimes.push(now);
      meta.lastSeq = b.seq;
      await this.storage.put('meta', meta);
      await this.storage.put('point', {
        seq: b.seq, salt: b.salt, sentAtBucket: b.sentAtBucket, ct: b.ct, receivedAt: now,
      });
      await this.storage.setAlarm(Math.min(meta.expiresAt, now + meta.pointTtlMs));
      return reply({ ok: true, readCount: meta.readCount, expiresAt: meta.expiresAt });
    }

    /* ---- read ---- */
    if (path.endsWith('/point') && req.method === 'GET') {
      if (meta.readLockUntil > now) return reply({ e: 'reads temporarily locked' }, 429);
      if (!(await this.auth(req, meta, 'read'))) {
        await this.noteFailedAuth(meta, now);
        return reply({ e: 'not found' }, 404);
      }
      const point = await this.storage.get('point');
      if (!point) return reply({ e: 'no point yet — sharer has not published' }, 404);
      if (now - point.receivedAt > meta.pointTtlMs) {
        await this.storage.delete('point');
        return reply({ e: 'point expired — sharing may have stopped', code: 'stale' }, 410);
      }
      const etag = String(point.seq);
      if ((req.headers.get('if-none-match') || '') === etag)
        return new Response(null, { status: 304, headers: { ...CORS, ...SEC, etag } });
      const lastRead = this.readHits.get(ip) || 0;
      if (now - lastRead < 5000) return reply({ e: 'reading too fast' }, 429);
      this.readHits.set(ip, now);
      meta.readCount += 1;
      meta.lastReadAt = now;
      await this.storage.put('meta', meta);
      return reply({
        v: 2, seq: point.seq, salt: point.salt, sentAtBucket: point.sentAtBucket,
        ct: point.ct, receivedAt: point.receivedAt, expiresAt: meta.expiresAt,
      }, 200, { etag });
    }

    /* ---- sharer status ---- */
    if (path.endsWith('/status') && req.method === 'GET') {
      if (!(await this.auth(req, meta, 'write'))) {
        await this.noteFailedAuth(meta, now);
        return reply({ e: 'not found' }, 404);
      }
      return reply({
        expiresAt: meta.expiresAt, createdAt: meta.createdAt, lastSeq: meta.lastSeq,
        readCount: meta.readCount, lastReadAt: meta.lastReadAt,
      });
    }

    /* ---- extend (never past 24 h from creation) ---- */
    if (path.endsWith('/extend') && req.method === 'POST') {
      if (!(await this.auth(req, meta, 'write'))) {
        await this.noteFailedAuth(meta, now);
        return reply({ e: 'not found' }, 404);
      }
      const raw = await req.text();
      let b; try { b = JSON.parse(raw || '{}'); } catch { return reply({ e: 'bad json' }, 400); }
      const addSec = Math.min(Math.max(Number(b.ttlSec) || 3600, 60), 24 * 3600);
      const cap = meta.createdAt + 24 * 3600_000;
      if (meta.expiresAt + addSec * 1000 > cap)
        return reply({ e: 'cannot extend past 24 hours from creation — start a new room' }, 403);
      meta.expiresAt += addSec * 1000;
      await this.storage.put('meta', meta);
      await this.storage.setAlarm(meta.expiresAt);
      return reply({ ok: true, expiresAt: meta.expiresAt });
    }

    /* ---- stop + erase ---- */
    if (/^\/v2\/rooms\/[A-Za-z0-9_-]{22}$/.test(path) && req.method === 'DELETE') {
      if (!(await this.auth(req, meta, 'delete'))) {
        await this.noteFailedAuth(meta, now);
        return reply({ e: 'not found' }, 404);
      }
      await this.storage.delete('point');
      meta.tombstone = true;
      meta.expiresAt = now; // tombstone window runs from stop
      await this.storage.put('meta', meta);
      await this.storage.setAlarm(now + 3600_000);
      return reply({ ok: true, erased: true });
    }

    return reply({ e: 'not found' }, 404);
  }
}
