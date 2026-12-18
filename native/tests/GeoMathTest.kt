import app.pingpoint.GeoMath
import kotlin.math.abs

fun check(cond: Boolean, msg: String) { if (!cond) throw AssertionError(msg) }

fun main() {
    val d = GeoMath.haversineM(34.7304, -86.5861, 36.1627, -86.7816)
    check(d in 155000.0..165000.0, "distance $d")
    val b = GeoMath.bearingDeg(34.7304, -86.5861, 36.1627, -86.7816)
    check(b > 350 || b < 10, "bearing $b")
    // trilateration exact + noisy
    val truth = 34.7304 to -86.5861
    val spots = listOf(34.7314 to -86.5871, 34.7294 to -86.5851, 34.7312 to -86.5848, 34.7292 to -86.5874)
    val anchors = spots.map { GeoMath.Anchor(it.first, it.second,
        GeoMath.haversineM(it.first, it.second, truth.first, truth.second)) }
    val sol = GeoMath.trilaterate(anchors)!!
    val err = GeoMath.haversineM(sol.lat, sol.lng, truth.first, truth.second)
    check(err < 1.0, "trilat err $err"); check(sol.rms < 0.5, "rms ${sol.rms}")
    val noisy = anchors.mapIndexed { i, a -> a.copy(dist = a.dist + listOf(3.0, -2.0, 1.0, -3.0)[i]) }
    val sol2 = GeoMath.trilaterate(noisy)!!
    check(GeoMath.haversineM(sol2.lat, sol2.lng, truth.first, truth.second) < 6.0, "noisy err")
    check(GeoMath.trilaterate(anchors.take(2)) == null, "2 anchors must fail")
    check(abs(GeoMath.rssiToDistance(-79.0, -59.0, 2.0) - 10.0) < 0.01, "rssi")
    val k = GeoMath.Kalman(0.0, 10000.0)
    var seed = 42L
    repeat(60) { seed = (seed * 1103515245 + 12345) % 2147483648
        k.step(100 + (seed / 2147483648.0 - 0.5) * 30, 225.0) }
    check(abs(k.x - 100) < 4, "kalman ${k.x}")
    val dest = GeoMath.destinationPoint(34.7304, -86.5861, 0.0, 1000.0)
    check(abs(GeoMath.haversineM(34.7304, -86.5861, dest.first, dest.second) - 1000) < 1, "dest")
    check(GeoMath.toUTM(34.7304, -86.5861).startsWith("16S"), GeoMath.toUTM(34.7304, -86.5861))
    check(GeoMath.toDMS(34.7304, -86.5861).contains("34°43"), GeoMath.toDMS(34.7304, -86.5861))
    val combined = GeoMath.combineFixes(listOf(
        GeoMath.Fix(34.7304, -86.5861, 5.0), GeoMath.Fix(34.7404, -86.5761, 200.0)))!!
    check(abs(combined.lat - 34.7304) < 0.0005, "weighted ${combined.lat}")
    check(GeoMath.gpxExport(listOf(GeoMath.Fix(1.0, 2.0, 5.0, 0)), "T").contains("<trkpt"), "gpx")
    val g1 = GeoMath.fixGrade(5.0, 1.0, 12); check(g1.second == "A", "grade A $g1")
    val g2 = GeoMath.fixGrade(80.0, 60.0, 2); check(g2.second == "F", "grade F $g2")
    val dr = GeoMath.deadReckon(34.7304, -86.5861, 10.0, 0.0, 60.0, 8.0)!!
    check(dr.first > 34.735 && dr.third > 100, "dead reckon $dr")
    check(GeoMath.deadReckon(34.7304, -86.5861, 0.0, 0.0, 60.0) == null, "no speed no DR")
    // watched-phone trail: distance, speed, ETA, duplicate + jump filtering
    val watched = mutableListOf<GeoMath.Fix>()
    check(GeoMath.appendTrackPoint(watched,
        GeoMath.Fix(34.7304, -86.5861, 5.0, 1000, seq = 1)), "append 1")
    check(GeoMath.appendTrackPoint(watched,
        GeoMath.Fix(34.7314, -86.5861, 5.0, 11000, speed = 11f, seq = 2)), "append 2")
    check(!GeoMath.appendTrackPoint(watched,
        GeoMath.Fix(34.7314, -86.5861, 5.0, 12000, seq = 2)), "duplicate seq rejected")
    check(GeoMath.appendTrackPoint(watched,
        GeoMath.Fix(34.7324, -86.5861, 5.0, 21000, speed = 11f, seq = 3)), "append 3")
    val ws = GeoMath.trackStats(watched, 34.7344, -86.5861)
    check(ws.distanceM in 210.0..235.0, "watched distance ${ws.distanceM}")
    check(ws.moving && (ws.currentSpeedMps ?: 0.0) > 10, "watched moving $ws")
    check((ws.etaSec ?: 0.0) in 15.0..25.0, "watched eta ${ws.etaSec}")
    check(GeoMath.appendTrackPoint(watched,
        GeoMath.Fix(35.7324, -86.5861, 5.0, 31000, seq = 4)), "append jump")
    check(GeoMath.trackStats(watched).excludedJumps == 1, "jump excluded")
    check(GeoMath.fmtDuration(125.0) == "2 min", "duration")
    println("ALL KOTLIN TESTS PASS | trilat err %.3f m | kalman %.1f | UTM %s".format(err, k.x, GeoMath.toUTM(34.7304, -86.5861)))
}
