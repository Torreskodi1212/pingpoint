package app.pingpoint

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.round

/**
 * PingPoint Relay v2 crypto — byte-identical to relay/relay-crypto.js.
 * Pinned by relay/vectors.json; if platforms disagree, the vector wins.
 * The server never sees location, label, number, encKey, code or secret.
 */
object RelayCrypto {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val PAYLOAD_BYTES = 384
    private val rng = SecureRandom()

    fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    /* ---- base64url, no padding (own implementation: identical everywhere) ---- */
    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    fun b64url(bytes: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 3 <= bytes.size) {
            val v = ((bytes[i].toInt() and 0xff) shl 16) or
                    ((bytes[i + 1].toInt() and 0xff) shl 8) or (bytes[i + 2].toInt() and 0xff)
            sb.append(B64[(v shr 18) and 63]).append(B64[(v shr 12) and 63])
              .append(B64[(v shr 6) and 63]).append(B64[v and 63])
            i += 3
        }
        val rem = bytes.size - i
        if (rem == 1) {
            val v = (bytes[i].toInt() and 0xff) shl 16
            sb.append(B64[(v shr 18) and 63]).append(B64[(v shr 12) and 63])
        } else if (rem == 2) {
            val v = ((bytes[i].toInt() and 0xff) shl 16) or ((bytes[i + 1].toInt() and 0xff) shl 8)
            sb.append(B64[(v shr 18) and 63]).append(B64[(v shr 12) and 63]).append(B64[(v shr 6) and 63])
        }
        return sb.toString()
    }
    fun fromB64url(s: String): ByteArray {
        val clean = s.trim()
        val out = mutableListOf<Byte>()
        var acc = 0; var bits = 0
        for (ch in clean) {
            val v = B64.indexOf(ch)
            require(v >= 0) { "bad base64url" }
            acc = (acc shl 6) or v; bits += 6
            if (bits >= 8) { bits -= 8; out.add(((acc shr bits) and 0xff).toByte()) }
        }
        return out.toByteArray()
    }
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun sha256Hex(s: String): String = hex(sha256(s.toByteArray(Charsets.UTF_8)))

    /* ---- typed code ---- */
    private fun checksum(body11: String): Char {
        var sum = 0
        for (i in body11.indices) sum += ALPHABET.indexOf(body11[i]) * (i + 1)
        return ALPHABET[sum % 32]
    }
    fun generateCode(randomBytes: ByteArray = random(11)): String {
        val body = buildString { for (i in 0 until 11) append(ALPHABET[randomBytes[i].toInt() and 31]) }
        val full = body + checksum(body)
        return "${full.substring(0, 4)}-${full.substring(4, 8)}-${full.substring(8, 12)}"
    }
    fun normalizeCode(input: String): String? {
        val s = input.uppercase().replace(Regex("[\\s-]"), "")
            .replace('O', '0').replace('I', '1').replace('L', '1')
        if (s.length != 12) return null
        if (s.any { it !in ALPHABET }) return null
        if (checksum(s.substring(0, 11)) != s[11]) return null
        return "${s.substring(0, 4)}-${s.substring(4, 8)}-${s.substring(8, 12)}"
    }

    /* ---- key derivation ---- */
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
    fun hkdf(ikm: ByteArray, info: String, length: Int): ByteArray {
        val prk = hmac("pingpoint-v2".toByteArray(Charsets.UTF_8), ikm)
        val out = mutableListOf<Byte>()
        var t = ByteArray(0); var counter = 1
        while (out.size < length) {
            t = hmac(prk, t + info.toByteArray(Charsets.UTF_8) + byteArrayOf(counter.toByte()))
            out.addAll(t.toList()); counter++
        }
        return out.take(length).toByteArray()
    }
    fun ikmFromCode(code: String, passphrase: String? = null): ByteArray {
        val norm = normalizeCode(code) ?: throw IllegalArgumentException("That code is not valid")
        val password = if (passphrase.isNullOrEmpty()) norm else "$norm\n$passphrase"
        val spec = PBEKeySpec(password.toCharArray(),
            "pingpoint-v2-code".toByteArray(Charsets.UTF_8), 600_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    class Derived(val lookupId: String, val encKey: ByteArray, val readToken: String)
    fun derive(ikm: ByteArray): Derived = Derived(
        b64url(hkdf(ikm, "lookup", 16)),
        hkdf(ikm, "enc", 32),
        b64url(hkdf(ikm, "read-auth", 32))
    )
    fun deriveFromCode(code: String, passphrase: String? = null): Derived =
        derive(ikmFromCode(code, passphrase))
    fun deriveFromSecret(secretB64: String): Derived {
        val secret = fromB64url(secretB64)
        require(secret.size == 32) { "Bad join link" }
        return derive(secret)
    }

    /* ---- precision snapping ---- */
    fun snap(lat: Double, lng: Double, precision: String): Triple<Double, Double, Int?> {
        if (precision == "100m" || precision == "1km") {
            val grid = if (precision == "100m") 0.0009 else 0.009
            fun s(v: Double) = (round(v / grid) * grid * 1e6).roundToLongSafe() / 1e6
            return Triple(s(lat), s(lng), if (precision == "100m") 100 else 1000)
        }
        return Triple(lat, lng, null)
    }
    private fun Double.roundToLongSafe(): Long = kotlin.math.round(this).toLong()

    /* ---- point encryption ---- */
    data class Point(val lat: Double, val lng: Double, val acc: Int, val label: String,
                     val ts: Long, val seq: Long, val precision: String = "exact",
                     val alt: Double? = null, val spd: Double? = null,
                     val hdg: Double? = null, val battery: Int? = null)
    data class Wire(val seq: Long, val salt: String, val sentAtBucket: Long, val ct: String)

    private fun nonce(salt4: ByteArray, seq: Long): ByteArray {
        val n = ByteArray(12)
        salt4.copyInto(n, 0, 0, 4)
        var s = seq
        for (i in 11 downTo 4) { n[i] = (s and 0xff).toByte(); s = s ushr 8 }
        return n
    }
    private fun aad(lookupId: String, seq: Long, sentAtBucket: Long): ByteArray {
        val head = "pingpoint-v2".toByteArray(Charsets.UTF_8)
        val roomHash = sha256(lookupId.toByteArray(Charsets.UTF_8))
        val tail = ByteArray(16)
        var s = seq; var b = sentAtBucket
        for (i in 7 downTo 0) { tail[i] = (s and 0xff).toByte(); s = s ushr 8 }
        for (i in 15 downTo 8) { tail[i] = (b and 0xff).toByte(); b = b ushr 8 }
        return head + roomHash + tail
    }
    private fun jsonEscape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").take(40)
    private fun num(v: Double?): String = v?.let {
        if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
    } ?: "null"

    fun encryptPoint(d: Derived, salt4: ByteArray, p: Point): Wire {
        val bucket = p.ts / 60000
        var json = "{\"v\":2,\"lat\":${num(p.lat)},\"lng\":${num(p.lng)},\"acc\":${p.acc}," +
            "\"alt\":${num(p.alt)},\"spd\":${num(p.spd)},\"hdg\":${num(p.hdg)}," +
            "\"label\":\"${jsonEscape(p.label)}\",\"ts\":${p.ts},\"seq\":${p.seq}," +
            "\"precision\":\"${p.precision}\",\"battery\":${p.battery?.toString() ?: "null"}}"
        require(json.toByteArray(Charsets.UTF_8).size <= PAYLOAD_BYTES) { "Payload too large" }
        while (json.toByteArray(Charsets.UTF_8).size < PAYLOAD_BYTES) json += " "
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(d.encKey, "AES"),
            GCMParameterSpec(128, nonce(salt4, p.seq)))
        cipher.updateAAD(aad(d.lookupId, p.seq, bucket))
        val ct = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return Wire(p.seq, b64url(salt4), bucket, b64url(ct))
    }

    fun decryptPoint(d: Derived, w: Wire): Point {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(d.encKey, "AES"),
            GCMParameterSpec(128, nonce(fromB64url(w.salt), w.seq)))
        cipher.updateAAD(aad(d.lookupId, w.seq, w.sentAtBucket))
        val json = String(cipher.doFinal(fromB64url(w.ct)), Charsets.UTF_8)
        fun dbl(field: String): Double? =
            Regex("\"$field\":(-?[0-9.]+)").find(json)?.groupValues?.get(1)?.toDouble()
        fun lng(field: String): Long? =
            Regex("\"$field\":(-?[0-9]+)").find(json)?.groupValues?.get(1)?.toLong()
        val lat = dbl("lat") ?: throw IllegalStateException("bad point")
        val lngV = dbl("lng") ?: throw IllegalStateException("bad point")
        val seq = lng("seq") ?: throw IllegalStateException("bad point")
        val acc = dbl("acc") ?: throw IllegalStateException("bad point")
        val ts = lng("ts") ?: throw IllegalStateException("bad point")
        val alt = dbl("alt"); val spd = dbl("spd"); val hdg = dbl("hdg")
        val battery = lng("battery")?.toInt()
        require(seq == w.seq && lat in -90.0..90.0 && lngV in -180.0..180.0 &&
            acc in 0.0..100000.0 && ts > 0 &&
            (alt == null || alt in -500.0..10000.0) &&
            (spd == null || spd in 0.0..150.0) &&
            (hdg == null || hdg in 0.0..360.0) &&
            (battery == null || battery in 0..100)) { "point sanity" }
        val label = Regex("\"label\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)
            ?.groupValues?.get(1)?.replace("\\\"", "\"")?.replace("\\\\", "\\") ?: "My phone"
        val precision = Regex("\"precision\":\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: "exact"
        require(precision in setOf("exact", "100m", "1km")) { "bad precision" }
        return Point(lat, lngV, acc.toInt(), label,
            ts, seq, precision, alt, spd, hdg, battery)
    }
}
