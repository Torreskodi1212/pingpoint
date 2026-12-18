package app.pingpoint

import kotlin.math.*

/** Pure location math — no Android imports, unit-tested on the JVM.
 *  Mirrors the math in pingpoint.html so web and native agree. */
object GeoMath {
    private const val R = 6371000.0

    fun haversineM(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val p = PI / 180
        val dLat = (bLat - aLat) * p; val dLng = (bLng - aLng) * p
        val s = sin(dLat / 2).pow(2) + cos(aLat * p) * cos(bLat * p) * sin(dLng / 2).pow(2)
        return 2 * R * asin(min(1.0, sqrt(s)))
    }

    fun bearingDeg(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val p = PI / 180; val dLng = (bLng - aLng) * p
        val y = sin(dLng) * cos(bLat * p)
        val x = cos(aLat * p) * sin(bLat * p) - sin(aLat * p) * cos(bLat * p) * cos(dLng)
        return (atan2(y, x) * 180 / PI + 360) % 360
    }

    fun compass(deg: Double): String =
        arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[(deg / 45).roundToInt() % 8]

    fun fmtDist(m: Double): String =
        if (m < 1000) "${m.roundToInt()} m (${(m * 3.28084).roundToInt()} ft)"
        else "%.2f km (%.2f mi)".format(m / 1000, m / 1609.34)

    data class Fix(val lat: Double, val lng: Double, val acc: Double, val at: Long = 0,
                   val alt: Double? = null, val speed: Float? = null,
                   val heading: Double? = null, val battery: Int? = null,
                   val seq: Long = 0)

    /** Accuracy-weighted average of several fixes, honest error radius. */
    fun combineFixes(fixes: List<Fix>): Fix? {
        if (fixes.isEmpty()) return null
        var wSum = 0.0; var lat = 0.0; var lng = 0.0
        for (f in fixes) {
            val acc = max(5.0, f.acc); val w = 1 / (acc * acc)
            wSum += w; lat += f.lat * w; lng += f.lng * w
        }
        lat /= wSum; lng /= wSum
        var spread = 0.0
        for (f in fixes) spread = max(spread, haversineM(lat, lng, f.lat, f.lng))
        val est = max(sqrt(1 / wSum), min(spread, 100.0)).coerceAtLeast(3.0)
        return Fix(lat, lng, est.roundToInt().toDouble(), fixes.last().at)
    }

    fun toENU(lat: Double, lng: Double, refLat: Double, refLng: Double): Pair<Double, Double> {
        val p = PI / 180
        return Pair((lng - refLng) * p * R * cos(refLat * p), (lat - refLat) * p * R)
    }

    fun fromENU(x: Double, y: Double, refLat: Double, refLng: Double): Pair<Double, Double> {
        val p = PI / 180
        return Pair(refLat + y / (p * R), refLng + x / (p * R * cos(refLat * p)))
    }

    data class Anchor(val lat: Double, val lng: Double, val dist: Double)
    data class Solution(val lat: Double, val lng: Double, val rms: Double, val n: Int)

    /** Gauss-Newton least-squares trilateration from 3+ anchors. */
    fun trilaterate(anchors: List<Anchor>): Solution? {
        if (anchors.size < 3) return null
        val refLat = anchors[0].lat; val refLng = anchors[0].lng
        val a = anchors.map {
            val (x, y) = toENU(it.lat, it.lng, refLat, refLng)
            doubleArrayOf(x, y, max(0.1, it.dist))
        }
        var x = a.map { it[0] }.average(); var y = a.map { it[1] }.average()
        repeat(100) {
            var j00 = 0.0; var j01 = 0.0; var j11 = 0.0; var r0 = 0.0; var r1 = 0.0
            for (an in a) {
                val dx = x - an[0]; val dy = y - an[1]
                val r = max(0.01, sqrt(dx * dx + dy * dy))
                val ux = dx / r; val uy = dy / r; val resid = r - an[2]
                j00 += ux * ux; j01 += ux * uy; j11 += uy * uy
                r0 += ux * resid; r1 += uy * resid
            }
            val det = j00 * j11 - j01 * j01
            if (abs(det) < 1e-12) return null
            val sx = (j11 * r0 - j01 * r1) / det
            val sy = (j00 * r1 - j01 * r0) / det
            x -= sx; y -= sy
            if (sqrt(sx * sx + sy * sy) < 0.001) return@repeat
        }
        var ss = 0.0
        for (an in a) {
            val r = sqrt((x - an[0]).pow(2) + (y - an[1]).pow(2))
            ss += (r - an[2]).pow(2)
        }
        val (lat, lng) = fromENU(x, y, refLat, refLng)
        return Solution(lat, lng, sqrt(ss / a.size), a.size)
    }

    /** Log-distance path loss: RSSI (dBm) -> metres. */
    fun rssiToDistance(rssi: Double, txPower: Double = -59.0, n: Double = 2.7): Double =
        10.0.pow((txPower - rssi) / (10 * n))

    /** 1-D Kalman filter, one per axis in metres. */
    class Kalman(var x: Double, var p: Double) {
        fun step(z: Double, measVariance: Double, processNoise: Double = 3.0): Double {
            val pPred = p + processNoise
            val k = pPred / (pPred + measVariance)
            x += k * (z - x); p = (1 - k) * pPred
            return x
        }
    }

    fun destinationPoint(lat: Double, lng: Double, bearing: Double, distM: Double): Pair<Double, Double> {
        val p = PI / 180; val d = distM / R; val br = bearing * p
        val la1 = lat * p; val lo1 = lng * p
        val la2 = asin(sin(la1) * cos(d) + cos(la1) * sin(d) * cos(br))
        val lo2 = lo1 + atan2(sin(br) * sin(d) * cos(la1), cos(d) - sin(la1) * sin(la2))
        return Pair(la2 / p, ((lo2 / p + 540) % 360) - 180)
    }

    fun toDMS(lat: Double, lng: Double): String {
        fun one(v0: Double, pos: String, neg: String): String {
            val hemi = if (v0 >= 0) pos else neg; val v = abs(v0)
            val d = v.toInt(); val m = ((v - d) * 60).toInt()
            val sec = ((v - d) * 60 - m) * 60
            return "%d°%02d'%04.1f\"%s".format(d, m, sec, hemi)
        }
        return one(lat, "N", "S") + " " + one(lng, "E", "W")
    }

    fun toUTM(lat: Double, lng: Double): String {
        val a = 6378137.0; val f = 1 / 298.257223563; val k0 = 0.9996; val p = PI / 180
        val zone = ((lng + 180) / 6).toInt() + 1
        val lon0 = (zone - 1) * 6 - 180 + 3
        val e2 = f * (2 - f); val ep2 = e2 / (1 - e2)
        val la = lat * p; val lo = (lng - lon0) * p
        val n = a / sqrt(1 - e2 * sin(la).pow(2))
        val t = tan(la).pow(2); val c = ep2 * cos(la).pow(2)
        val aa = cos(la) * lo
        val m = a * ((1 - e2 / 4 - 3 * e2 * e2 / 64) * la
            - (3 * e2 / 8 + 3 * e2 * e2 / 32) * sin(2 * la)
            + (15 * e2 * e2 / 256) * sin(4 * la))
        val x = k0 * n * (aa + (1 - t + c) * aa.pow(3) / 6) + 500000
        var y = k0 * (m + n * tan(la) * (aa * aa / 2 + (5 - t + 9 * c + 4 * c * c) * aa.pow(4) / 24))
        if (lat < 0) y += 10000000
        val band = "CDEFGHJKLMNPQRSTUVWXX"[((lat + 80) / 8).toInt().coerceIn(0, 20)]
        return "$zone$band ${x.roundToInt()}E ${y.roundToInt()}N"
    }

    /** Fix quality grade from accuracy + age + satellites used. */
    fun fixGrade(accM: Double, ageSec: Double, satsUsed: Int? = null): Pair<Int, String> {
        var score = 100.0
        score -= min(60.0, accM * 1.2)
        score -= min(25.0, ageSec * 0.8)
        if (satsUsed != null) score += min(15.0, satsUsed * 1.5) - if (satsUsed < 4) 20 else 0
        val s = score.roundToInt().coerceIn(0, 100)
        val grade = when { s >= 85 -> "A"; s >= 70 -> "B"; s >= 55 -> "C"; s >= 40 -> "D"; else -> "F" }
        return s to grade
    }

    /** Dead reckoning projection when GPS goes stale. */
    fun deadReckon(lat: Double, lng: Double, speedMps: Double, headingDeg: Double?,
                   elapsedSec: Double, baseAccM: Double = 10.0): Triple<Double, Double, Int>? {
        if (speedMps <= 0 || headingDeg == null || elapsedSec <= 0) return null
        val dist = speedMps * elapsedSec
        val dest = destinationPoint(lat, lng, headingDeg, dist)
        val acc = (baseAccM + dist * 0.15 + elapsedSec * 2).roundToInt()
        return Triple(dest.first, dest.second, acc)
    }

    data class TrackStats(
        val points: Int, val distanceM: Double, val durationSec: Double,
        val avgSpeedMps: Double, val currentSpeedMps: Double?,
        val maxSpeedMps: Double, val headingDeg: Double?, val moving: Boolean,
        val excludedJumps: Int, val distanceToReferenceM: Double?,
        val bearingToReferenceDeg: Double?, val closingSpeedMps: Double?,
        val etaSec: Double?
    )

    /** Append a watched-phone point, rejecting duplicates/out-of-order fixes. */
    fun appendTrackPoint(points: MutableList<Fix>, point: Fix, maxPoints: Int = 2000): Boolean {
        if (!point.lat.isFinite() || !point.lng.isFinite() ||
            point.lat !in -90.0..90.0 || point.lng !in -180.0..180.0 || point.at <= 0) return false
        val prev = points.lastOrNull()
        if (prev != null) {
            if (point.seq > 0 && prev.seq > 0 && point.seq <= prev.seq) return false
            if (point.at <= prev.at) return false
        }
        points.add(point)
        while (points.size > maxPoints) points.removeAt(0)
        return true
    }

    /** Trail stats with stationary-jitter and impossible-jump filtering. */
    fun trackStats(points: List<Fix>, refLat: Double? = null, refLng: Double? = null): TrackStats {
        if (points.isEmpty()) return TrackStats(0, 0.0, 0.0, 0.0, null, 0.0, null,
            false, 0, null, null, null, null)
        val last = points.last()
        val duration = max(0.0, (last.at - points.first().at) / 1000.0)
        var distance = 0.0; var maxSpeed = 0.0; var jumps = 0
        var lastSegmentSpeed: Double? = null; var lastSegmentHeading: Double? = null
        for (i in 1 until points.size) {
            val a = points[i - 1]; val b = points[i]
            val dt = (b.at - a.at) / 1000.0
            if (dt <= 0) continue
            val d = haversineM(a.lat, a.lng, b.lat, b.lng)
            val jitter = max(5.0, min(50.0, (a.acc + b.acc) * 0.5))
            if (d > 70 * dt + a.acc + b.acc + 100) { jumps++; continue }
            if (d > jitter) distance += d
            val segSpeed = d / dt
            if (segSpeed <= 70) {
                lastSegmentSpeed = segSpeed
                maxSpeed = max(maxSpeed, segSpeed)
                if (d > jitter) lastSegmentHeading = bearingDeg(a.lat, a.lng, b.lat, b.lng)
            }
        }
        val current = last.speed?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
            ?.let { min(it, 70.0) } ?: lastSegmentSpeed
        maxSpeed = max(maxSpeed, current ?: 0.0)
        val heading = last.heading?.takeIf { it.isFinite() }
            ?.let { ((it % 360) + 360) % 360 } ?: lastSegmentHeading
        var distRef: Double? = null; var bearingRef: Double? = null
        var closing: Double? = null; var eta: Double? = null
        if (refLat != null && refLng != null) {
            distRef = haversineM(last.lat, last.lng, refLat, refLng)
            bearingRef = bearingDeg(last.lat, last.lng, refLat, refLng)
            if (points.size > 1) {
                val prev = points[points.size - 2]
                val dt = (last.at - prev.at) / 1000.0
                if (dt > 0) {
                    val prevDist = haversineM(prev.lat, prev.lng, refLat, refLng)
                    closing = (prevDist - distRef) / dt
                    if (closing > 0.5 && distRef > 25) eta = distRef / closing
                }
            }
        }
        return TrackStats(points.size, distance, duration,
            if (duration > 0) distance / duration else 0.0, current, maxSpeed,
            heading, (current ?: 0.0) >= 1.4, jumps, distRef, bearingRef, closing, eta)
    }

    fun fmtDuration(sec: Double): String {
        val s = max(0.0, sec).roundToInt()
        return when {
            s < 60 -> "$s sec"
            s < 3600 -> "${(s / 60.0).roundToInt()} min"
            else -> "${s / 3600} h ${((s % 3600) / 60.0).roundToInt()} min"
        }
    }

    fun gpxExport(points: List<Fix>, name: String): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"PingPoint\">\n  <trk><name>")
        sb.append(name.replace(Regex("[<>&]"), ""))
        sb.append("</name><trkseg>\n")
        for (pt in points) {
            sb.append("    <trkpt lat=\"%.7f\" lon=\"%.7f\">".format(pt.lat, pt.lng))
            if (pt.alt != null) sb.append("<ele>%.1f</ele>".format(pt.alt))
            sb.append("<time>").append(java.time.Instant.ofEpochMilli(pt.at).toString())
            sb.append("</time></trkpt>\n")
        }
        sb.append("  </trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }
}
