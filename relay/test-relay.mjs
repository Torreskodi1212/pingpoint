import assert from 'node:assert';
import { createRequire } from 'node:module';
const require = createRequire(import.meta.url);
const C = require('./relay-crypto.js');
const worker = (await import('./relay-worker.js')).default;
const { RoomHub } = await import('./relay-worker.js');

/* ---------- code format ---------- */
const code = C.ppGenerateCode(new Uint8Array([0,1,2,3,4,5,6,7,8,9,10]));
assert.match(code, /^[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$/);
assert.strictEqual(C.ppNormalizeCode(code.toLowerCase().replace(/-/g,' ')), code);
assert.strictEqual(C.ppNormalizeCode(code.slice(0,-1) + (code.endsWith('0')?'1':'0')), null, 'checksum catches typo');
assert.strictEqual(C.ppNormalizeCode('OOOO-OOOO-OOOO'), '0000-0000-0000'); // O->0 normalization, checksum 0
console.log('code ok:', code);

/* ---------- derivation + encrypt/decrypt (typed code) ---------- */
const t0 = Date.now();
const derived = await C.ppDeriveFromCode(code);
console.log('PBKDF2+HKDF derive ms:', Date.now()-t0, 'lookupId:', derived.lookupId);
assert.strictEqual(derived.lookupId.length, 22);
const salt = new Uint8Array([1,2,3,4]);
const point = { lat:34.7304, lng:-86.5861, acc:8, label:'Kodi', ts:1766000000000, seq:42, precision:'exact' };
const wire = await C.ppEncryptPoint(derived, salt, point);
assert.strictEqual(wire.ct.length, 534, 'fixed-size ciphertext');
const back = await C.ppDecryptPoint(derived, wire);
assert.strictEqual(back.lat, 34.7304); assert.strictEqual(back.label, 'Kodi'); assert.strictEqual(back.seq, 42);
// wrong code cannot decrypt; tampered seq (AAD) cannot decrypt
const wrong = await C.ppDeriveFromCode(C.ppGenerateCode(new Uint8Array(11).fill(7)));
await assert.rejects(() => C.ppDecryptPoint(wrong, wire));
await assert.rejects(() => C.ppDecryptPoint(derived, { ...wire, seq: 43 }));
await assert.rejects(() => C.ppDecryptPoint(derived, { ...wire, ct: wire.ct.slice(0,-2)+'AA' }));
console.log('crypto ok: round-trip, wrong-code reject, AAD reject, tamper reject');

/* ---------- secret-link form ---------- */
const secret = C.ppB64url(new Uint8Array(32).fill(9));
const d2 = await C.ppDeriveFromSecret(secret);
const w2 = await C.ppEncryptPoint(d2, salt, { ...point, seq: 1 });
assert.strictEqual((await C.ppDecryptPoint(d2, w2)).lng, -86.5861);
assert.notStrictEqual(d2.lookupId, derived.lookupId);

/* ---------- precision snapping ---------- */
const snapped = C.ppSnap(34.73041, -86.58614, '1km');
assert.strictEqual(snapped.acc, 1000);
assert.ok(Math.abs(snapped.lat - 34.73041) < 0.005);

/* ---------- worker end-to-end with mock Durable Object ---------- */
class MockStorage {
  constructor(){ this.map = new Map(); this.alarmAt = null; }
  async get(k){ return this.map.get(k); }
  async put(k,v){ this.map.set(k, structuredClone(v)); }
  async delete(k){ this.map.delete(k); }
  async deleteAll(){ this.map.clear(); }
  async setAlarm(t){ this.alarmAt = t; }
}
const hubs = new Map();
let fakeNow = 1766000000000;
const env = { ROOM: {
  idFromName(name){ return name; },
  get(id){
    if (!hubs.has(id)) {
      const hub = new RoomHub({ storage: new MockStorage() });
      hub.nowFn = () => fakeNow;
      hubs.set(id, hub);
    }
    return hubs.get(id);
  }
}};
const call = (method, path, { body, token, headers={} } = {}) =>
  worker.fetch(new Request('https://relay.test' + path, {
    method, headers: { 'content-type':'application/json',
      ...(token ? { authorization: 'Bearer ' + token } : {}), ...headers },
    body: body ? JSON.stringify(body) : undefined,
  }), env);

assert.strictEqual((await (await call('GET','/health')).json()).version, 2);

const writeToken = C.ppB64url(C.ppRandom(32));
const deleteToken = C.ppB64url(C.ppRandom(32));
const hash = async t => C.ppHex(await C.ppSha256(t));
let res = await call('POST','/v2/rooms', { body: {
  v:2, lookupId: derived.lookupId,
  readHash: await hash(derived.readToken),
  writeHash: await hash(writeToken), deleteHash: await hash(deleteToken),
  ttlSec: 3600, intervalSec: 15 }});
assert.strictEqual(res.status, 201, 'create');
// squat attempt
res = await call('POST','/v2/rooms', { body: {
  v:2, lookupId: derived.lookupId, readHash: await hash('x'),
  writeHash: await hash('y'), deleteHash: await hash('z'), ttlSec: 3600 }});
assert.strictEqual(res.status, 409, 'no squatting');

const room = '/v2/rooms/' + derived.lookupId;
// viewer cannot publish; sharer publishes encrypted point
res = await call('PUT', room + '/point', { token: derived.readToken, body: wire });
assert.strictEqual(res.status, 404, 'viewer cannot write');
const wire1 = await C.ppEncryptPoint(derived, salt, { ...point, seq: 1, ts: fakeNow });
res = await call('PUT', room + '/point', { token: writeToken, body: wire1 });
assert.strictEqual(res.status, 200, 'publish');
// replay rejected
res = await call('PUT', room + '/point', { token: writeToken, body: wire1 });
assert.strictEqual(res.status, 409, 'replay rejected');
// plaintext-shaped body rejected (wrong ct length)
res = await call('PUT', room + '/point', { token: writeToken,
  body: { v:2, seq:2, salt: wire1.salt, sentAtBucket: wire1.sentAtBucket, ct: 'AAAA' }});
assert.strictEqual(res.status, 400, 'bad ct rejected');
// viewer reads + decrypts; server payload contains no coordinates
res = await call('GET', room + '/point', { token: derived.readToken });
assert.strictEqual(res.status, 200);
const got = await res.json();
assert.ok(!JSON.stringify(got).includes('34.7304'), 'no plaintext coords on wire');
assert.strictEqual((await C.ppDecryptPoint(derived, got)).lat, 34.7304);
// ETag 304
res = await call('GET', room + '/point', { token: derived.readToken, headers: { 'if-none-match': '1' }});
assert.strictEqual(res.status, 304, 'etag 304');
// wrong token indistinguishable 404
fakeNow += 6000;
res = await call('GET', room + '/point', { token: 'wrong-token' });
assert.strictEqual(res.status, 404);
// status shows read count to sharer only
res = await call('GET', room + '/status', { token: writeToken });
const st = await res.json(); assert.strictEqual(st.readCount, 1); assert.strictEqual(st.lastSeq, 1);
res = await call('GET', room + '/status', { token: derived.readToken });
assert.strictEqual(res.status, 404, 'viewer cannot see status');
// extend within cap, then beyond 24h rejected
res = await call('POST', room + '/extend', { token: writeToken, body: { ttlSec: 3600 }});
assert.strictEqual(res.status, 200);
res = await call('POST', room + '/extend', { token: writeToken, body: { ttlSec: 24*3600 }});
assert.strictEqual(res.status, 403, '24h cap');
// viewer cannot delete; sharer stops + erases -> 410, tombstone blocks recreate
res = await call('DELETE', room, { token: derived.readToken });
assert.strictEqual(res.status, 404, 'viewer cannot delete');
res = await call('DELETE', room, { token: deleteToken });
assert.strictEqual(res.status, 200, 'stop+erase');
res = await call('GET', room + '/point', { token: derived.readToken });
assert.strictEqual(res.status, 410, 'gone after erase');
res = await call('POST','/v2/rooms', { body: {
  v:2, lookupId: derived.lookupId, readHash: await hash(derived.readToken),
  writeHash: await hash(writeToken), deleteHash: await hash(deleteToken), ttlSec: 3600 }});
assert.strictEqual(res.status, 409, 'tombstone blocks resurrection');

/* ---------- expiry via alarm ---------- */
const d3 = await C.ppDeriveFromSecret(C.ppB64url(new Uint8Array(32).fill(3)));
res = await call('POST','/v2/rooms', { body: {
  v:2, lookupId: d3.lookupId, readHash: await hash(d3.readToken),
  writeHash: await hash(writeToken), deleteHash: await hash(deleteToken), ttlSec: 60, intervalSec: 10 }});
assert.strictEqual(res.status, 201);
const hub3 = [...hubs.values()].at(-1);
fakeNow += 61_000;
await hub3.alarm();
res = await call('GET', '/v2/rooms/' + d3.lookupId + '/point', { token: d3.readToken });
assert.strictEqual(res.status, 410, 'expired room gone');

console.log('ALL RELAY TESTS PASS');

/* ---------- tile proxy (mock upstream fetch) ---------- */
{
  const realFetch = globalThis.fetch;
  let upstreamCalls = 0;
  globalThis.fetch = async (url, opts) => {
    upstreamCalls++;
    assert.ok(String(url).startsWith('https://tile.openstreetmap.org/16/'), 'upstream tile url');
    return new Response(new Uint8Array([137,80,78,71]), { status: 200,
      headers: { 'content-type': 'image/png' } });
  };
  try {
    let r = await worker.fetch(new Request('https://relay.test/tiles/16/16443/26463.png'), env);
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.headers.get('content-type'), 'image/png');
    assert.ok((r.headers.get('cache-control') || '').includes('max-age=604800'));
    r = await worker.fetch(new Request('https://relay.test/tiles/25/0/0.png'), env);
    assert.strictEqual(r.status, 400, 'zoom cap');
    r = await worker.fetch(new Request('https://relay.test/tiles/2/99/0.png'), env);
    assert.strictEqual(r.status, 400, 'tile range check');
    assert.strictEqual(upstreamCalls, 1, 'only valid tile fetched upstream');
  } finally { globalThis.fetch = realFetch; }
  console.log('tile proxy ok');
}
