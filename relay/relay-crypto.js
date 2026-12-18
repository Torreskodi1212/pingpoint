'use strict';
/* PingPoint Relay v2 — end-to-end crypto, shared spec with Kotlin RelayCrypto.kt.
   Server never sees: location, label, phone number, encKey, or the code/secret.
   It sees: lookupId, token hashes, one fixed-size ciphertext, timing metadata. */
const PP_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ'; // Crockford, no I L O U
const PP_PAYLOAD_BYTES = 384;

function ppB64url(bytes) {
  let s = '';
  const b = new Uint8Array(bytes);
  for (let i = 0; i < b.length; i++) s += String.fromCharCode(b[i]);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function ppFromB64url(str) {
  const s = String(str).replace(/-/g, '+').replace(/_/g, '/');
  const bin = atob(s + '='.repeat((4 - s.length % 4) % 4));
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
function ppHex(bytes) {
  return [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, '0')).join('');
}
function ppRandom(n) { const b = new Uint8Array(n); crypto.getRandomValues(b); return b; }

/* Typed code: 11 chars (55 bits) + 1 checksum char, shown XXXX-XXXX-XXXX */
function ppChecksum(body11) {
  let sum = 0;
  for (let i = 0; i < body11.length; i++) sum += PP_ALPHABET.indexOf(body11[i]) * (i + 1);
  return PP_ALPHABET[sum % 32];
}
function ppGenerateCode(randomBytes) {
  const b = randomBytes || ppRandom(11);
  let body = '';
  for (let i = 0; i < 11; i++) body += PP_ALPHABET[b[i] & 31];
  const full = body + ppChecksum(body);
  return full.slice(0, 4) + '-' + full.slice(4, 8) + '-' + full.slice(8, 12);
}
function ppNormalizeCode(input) {
  const s = String(input || '').toUpperCase().replace(/[\s-]/g, '')
    .replace(/O/g, '0').replace(/[IL]/g, '1');
  if (s.length !== 12) return null;
  for (const ch of s) if (!PP_ALPHABET.includes(ch)) return null;
  if (ppChecksum(s.slice(0, 11)) !== s[11]) return null;
  return s.slice(0, 4) + '-' + s.slice(4, 8) + '-' + s.slice(8, 12);
}

async function ppSha256(data) {
  const bytes = typeof data === 'string' ? new TextEncoder().encode(data) : data;
  return new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
}
async function ppHkdf(ikm, info, length) {
  const key = await crypto.subtle.importKey('raw', ikm, 'HKDF', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits({
    name: 'HKDF', hash: 'SHA-256',
    salt: new TextEncoder().encode('pingpoint-v2'),
    info: new TextEncoder().encode(info),
  }, key, length * 8);
  return new Uint8Array(bits);
}
async function ppIkmFromCode(code, passphrase) {
  const norm = ppNormalizeCode(code);
  if (!norm) throw new Error('That code is not valid — check for typos');
  const password = passphrase ? norm + '\n' + passphrase : norm;
  const key = await crypto.subtle.importKey('raw',
    new TextEncoder().encode(password), 'PBKDF2', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits({
    name: 'PBKDF2', hash: 'SHA-256',
    salt: new TextEncoder().encode('pingpoint-v2-code'),
    iterations: 600000,
  }, key, 256);
  return new Uint8Array(bits);
}
/* Derive the three domain-separated values from IKM. */
async function ppDerive(ikm) {
  const lookup = await ppHkdf(ikm, 'lookup', 16);
  const encRaw = await ppHkdf(ikm, 'enc', 32);
  const read = await ppHkdf(ikm, 'read-auth', 32);
  const encKey = await crypto.subtle.importKey('raw', encRaw,
    { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
  return {
    lookupId: ppB64url(lookup),
    encKey, encKeyRaw: encRaw,
    readToken: ppB64url(read),
  };
}
async function ppDeriveFromCode(code, passphrase) {
  return ppDerive(await ppIkmFromCode(code, passphrase));
}
async function ppDeriveFromSecret(secretB64) {
  const secret = ppFromB64url(secretB64);
  if (secret.length !== 32) throw new Error('Bad join link');
  return ppDerive(secret);
}

/* Precision snapping, on-device before encryption. */
function ppSnap(lat, lng, precision) {
  if (precision === '100m' || precision === '1km') {
    const grid = precision === '100m' ? 0.0009 : 0.009; // ~100 m / ~1 km of latitude
    const snap = v => Math.round(v / grid) * grid;
    return { lat: +snap(lat).toFixed(6), lng: +snap(lng).toFixed(6),
             acc: precision === '100m' ? 100 : 1000 };
  }
  return { lat, lng, acc: null };
}

function ppNonce(salt4, seq) {
  const nonce = new Uint8Array(12);
  nonce.set(salt4.slice(0, 4), 0);
  let s = BigInt(seq);
  for (let i = 11; i >= 4; i--) { nonce[i] = Number(s & 0xffn); s >>= 8n; }
  return nonce;
}
async function ppAad(lookupId, seq, sentAtBucket) {
  const head = new TextEncoder().encode('pingpoint-v2');
  const roomHash = await ppSha256(lookupId);
  const tail = new Uint8Array(16);
  let s = BigInt(seq), b = BigInt(sentAtBucket);
  for (let i = 7; i >= 0; i--) { tail[i] = Number(s & 0xffn); s >>= 8n; }
  for (let i = 15; i >= 8; i--) { tail[i] = Number(b & 0xffn); b >>= 8n; }
  const aad = new Uint8Array(head.length + 32 + 16);
  aad.set(head, 0); aad.set(roomHash, head.length); aad.set(tail, head.length + 32);
  return aad;
}

/* Encrypt one point. Plaintext padded to exactly 384 bytes. */
async function ppEncryptPoint(derived, salt4, point) {
  const sentAtBucket = Math.floor(point.ts / 60000);
  let json = JSON.stringify({
    v: 2, lat: point.lat, lng: point.lng, acc: point.acc,
    alt: point.alt ?? null, spd: point.spd ?? null, hdg: point.hdg ?? null,
    label: String(point.label || 'My phone').slice(0, 40),
    ts: point.ts, seq: point.seq, precision: point.precision || 'exact',
    battery: point.battery ?? null,
  });
  const enc = new TextEncoder();
  if (enc.encode(json).length > PP_PAYLOAD_BYTES) throw new Error('Payload too large');
  while (enc.encode(json).length < PP_PAYLOAD_BYTES) json += ' ';
  const ct = await crypto.subtle.encrypt({
    name: 'AES-GCM', iv: ppNonce(salt4, point.seq),
    additionalData: await ppAad(derived.lookupId, point.seq, sentAtBucket),
  }, derived.encKey, enc.encode(json));
  return { v: 2, seq: point.seq, salt: ppB64url(salt4),
           sentAtBucket, ct: ppB64url(new Uint8Array(ct)) };
}
async function ppDecryptPoint(derived, wire) {
  const salt4 = ppFromB64url(wire.salt);
  const plain = await crypto.subtle.decrypt({
    name: 'AES-GCM', iv: ppNonce(salt4, wire.seq),
    additionalData: await ppAad(derived.lookupId, wire.seq, wire.sentAtBucket),
  }, derived.encKey, ppFromB64url(wire.ct));
  const point = JSON.parse(new TextDecoder().decode(plain));
  if (point.v !== 2 || point.seq !== wire.seq ||
      !(point.lat >= -90 && point.lat <= 90) || !(point.lng >= -180 && point.lng <= 180) ||
      !['exact', '100m', '1km'].includes(point.precision) ||
      !(typeof point.acc === 'number' && point.acc >= 0 && point.acc <= 100000) ||
      typeof point.label !== 'string' || point.label.length > 40 ||
      !(typeof point.ts === 'number' && point.ts > 0))
    throw new Error('Decrypted point failed sanity checks');
  return point;
}

if (typeof module !== 'undefined' && module.exports) {
  module.exports = Object.assign({}, module.exports, { ppB64url, ppFromB64url, ppHex, ppRandom, ppGenerateCode,
    ppNormalizeCode, ppChecksum, ppSha256, ppHkdf, ppIkmFromCode, ppDerive,
    ppDeriveFromCode, ppDeriveFromSecret, ppSnap, ppNonce, ppAad,
    ppEncryptPoint, ppDecryptPoint, PP_PAYLOAD_BYTES });
}
