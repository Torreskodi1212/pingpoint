package app.pingpoint

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.*

/** Radar: you at centre, target/trail/other pin around you, north up.
 *  No map tiles, so nothing about your area leaves the phone. */
class RadarView(context: Context) : View(context) {
    var me: GeoMath.Fix? = null
    var target: Pair<Double, Double>? = null
    var other: Pair<Double, Double>? = null
    var trail: List<GeoMath.Fix> = emptyList()
    var otherTrail: List<GeoMath.Fix> = emptyList()
    var compassDeg: Double? = null

    private val bg = Paint().apply { color = Color.parseColor("#161b22"); style = Paint.Style.FILL }
    private val border = Paint().apply {
        color = Color.parseColor("#3A4A5C"); style = Paint.Style.STROKE; strokeWidth = 4f }
    private val ring = Paint().apply {
        color = Color.parseColor("#2d333b"); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val text = Paint().apply {
        color = Color.parseColor("#8b949e"); textSize = 30f; isAntiAlias = true }
    private fun dot(color: String) = Paint().apply {
        this.color = Color.parseColor(color); style = Paint.Style.FILL; isAntiAlias = true }
    private val line = Paint().apply {
        color = Color.parseColor("#58a6ff"); style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true }
    private val otherLine = Paint().apply {
        color = Color.parseColor("#f0883e"); style = Paint.Style.STROKE; strokeWidth = 5f; isAntiAlias = true }
    private val guide = Paint().apply {
        color = Color.parseColor("#e3b341"); style = Paint.Style.STROKE; strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f); isAntiAlias = true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2; val cy = h / 2
        val radius = min(w, h) / 2 - 24f
        canvas.drawRect(0f, 0f, w, h, bg)
        canvas.drawRect(2f, 2f, w - 2, h - 2, border)
        for (f in listOf(1f / 3, 2f / 3, 1f))
            canvas.drawCircle(cx, cy, radius * f, ring)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ring)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ring)
        canvas.drawText("N", cx - 10f, cy - radius + 34f, text)
        canvas.drawText("E", cx + radius - 34f, cy + 10f, text)
        canvas.drawText("S", cx - 10f, cy + radius - 12f, text)
        canvas.drawText("W", cx - radius + 12f, cy + 10f, text)

        val m = me
        if (m == null) {
            canvas.drawText("Radar — ping to place yourself", cx - 230f, cy, text)
            return
        }
        // auto-scale: farthest thing we draw, at least 100 m
        var range = 100.0
        target?.let { range = max(range, GeoMath.haversineM(m.lat, m.lng, it.first, it.second)) }
        other?.let { range = max(range, GeoMath.haversineM(m.lat, m.lng, it.first, it.second)) }
        trail.forEach { range = max(range, GeoMath.haversineM(m.lat, m.lng, it.lat, it.lng)) }
        otherTrail.forEach { range = max(range, GeoMath.haversineM(m.lat, m.lng, it.lat, it.lng)) }
        range *= 1.15
        fun project(lat: Double, lng: Double): Pair<Float, Float> {
            val (ex, ey) = GeoMath.toENU(lat, lng, m.lat, m.lng)
            return (cx + (ex / range * radius).toFloat()) to (cy - (ey / range * radius).toFloat())
        }
        // trail
        if (trail.size > 1) {
            val path = Path()
            trail.forEachIndexed { i, pt ->
                val (x, y) = project(pt.lat, pt.lng)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, line)
        }
        // watched phone's trail (orange), kept on this phone only
        if (otherTrail.size > 1) {
            val path = Path()
            otherTrail.forEachIndexed { i, pt ->
                val (x, y) = project(pt.lat, pt.lng)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, otherLine)
            otherTrail.forEach { pt ->
                val (x, y) = project(pt.lat, pt.lng)
                canvas.drawCircle(x, y, 6f, dot("#f0883e"))
                canvas.drawCircle(x, y, 6f, border)
            }
        }
        // accuracy circle
        val accPx = (m.acc / range * radius).toFloat().coerceAtLeast(6f)
        canvas.drawCircle(cx, cy, accPx, Paint().apply {
            color = Color.parseColor("#2e7d32"); style = Paint.Style.STROKE; strokeWidth = 3f })
        // heading wedge
        compassDeg?.let { heading ->
            val a = Math.toRadians(heading - 90)
            canvas.drawLine(cx, cy,
                cx + (cos(a) * radius * 0.55).toFloat(),
                cy + (sin(a) * radius * 0.55).toFloat(),
                Paint().apply { color = Color.parseColor("#7ee787"); strokeWidth = 5f; isAntiAlias = true })
        }
        target?.let {
            val (x, y) = project(it.first, it.second)
            canvas.drawLine(cx, cy, x, y, guide)
            canvas.drawCircle(x, y, 16f, dot("#e3b341"))
            canvas.drawText("🎯", x - 18f, y - 24f, text)
        }
        other?.let {
            val (x, y) = project(it.first, it.second)
            canvas.drawCircle(x, y, 16f, dot("#f0883e"))
            canvas.drawCircle(x, y, 16f, border)
            canvas.drawText("them", x - 34f, y - 24f, text)
        }
        canvas.drawCircle(cx, cy, 14f, dot("#2e7d32"))
        canvas.drawCircle(cx, cy, 14f, border)
        canvas.drawText("range ${GeoMath.fmtDist(range)}", 18f, h - 18f, text)
    }
}

/** GNSS sky plot: satellites by azimuth/elevation, green = used in fix. */
class SkyView(context: Context) : View(context) {
    data class Sat(val azimuth: Float, val elevation: Float, val used: Boolean,
                   val cn0: Float, val constellation: String)
    var sats: List<Sat> = emptyList()

    private val bg = Paint().apply { color = Color.parseColor("#161b22"); style = Paint.Style.FILL }
    private val border = Paint().apply {
        color = Color.parseColor("#3A4A5C"); style = Paint.Style.STROKE; strokeWidth = 4f }
    private val ring = Paint().apply {
        color = Color.parseColor("#2d333b"); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val text = Paint().apply {
        color = Color.parseColor("#8b949e"); textSize = 30f; isAntiAlias = true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2; val cy = h / 2
        val radius = min(w, h) / 2 - 24f
        canvas.drawRect(0f, 0f, w, h, bg)
        canvas.drawRect(2f, 2f, w - 2, h - 2, border)
        for (f in listOf(0.5f, 1f)) canvas.drawCircle(cx, cy, radius * f, ring)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ring)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ring)
        canvas.drawText("N", cx - 10f, cy - radius + 34f, text)
        canvas.drawText("zenith", cx - 48f, cy + 10f, text)
        if (sats.isEmpty()) {
            canvas.drawText("Sky plot — waiting for satellites…", cx - 260f, cy + 52f, text)
            return
        }
        for (sat in sats) {
            val r = (90f - sat.elevation.coerceIn(0f, 90f)) / 90f * radius
            val a = Math.toRadians((sat.azimuth - 90).toDouble())
            val x = cx + (cos(a) * r).toFloat()
            val y = cy + (sin(a) * r).toFloat()
            val size = 8f + (sat.cn0.coerceIn(0f, 50f) / 50f) * 14f
            canvas.drawCircle(x, y, size, Paint().apply {
                color = Color.parseColor(if (sat.used) "#2e7d32" else "#484f58")
                style = Paint.Style.FILL; isAntiAlias = true })
            canvas.drawCircle(x, y, size, border)
        }
        val used = sats.count { it.used }
        canvas.drawText("${sats.size} satellites · $used used · size = signal", 18f, h - 18f, text)
    }
}
