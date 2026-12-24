package ai.storyteller.lightcraft.ui

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONObject

// The gradients' shapes and what a finger does to them, apart from the screen. A point here is in
// units of the photo's long edge both ways, so an angle is an angle and a circle a circle.

data class Pt(val x: Double, val y: Double) {
    operator fun plus(o: Pt) = Pt(x + o.x, y + o.y)
    operator fun minus(o: Pt) = Pt(x - o.x, y - o.y)
    operator fun times(k: Double) = Pt(x * k, y * k)
    fun dot(o: Pt) = x * o.x + y * o.y
    val length: Double get() = hypot(x, y)

    /** Turned by [degrees] (clockwise where y goes down). */
    fun turned(degrees: Double): Pt {
        val a = Math.toRadians(degrees)
        return Pt(x * cos(a) - y * sin(a), x * sin(a) + y * cos(a))
    }

    /** Its direction in degrees, clockwise from the right. */
    val direction: Double get() = Math.toDegrees(atan2(y, x))
}

/** What a finger can take hold of. */
enum class Grip { MOVE, RIGHT, LEFT, BOTTOM, TOP, FEATHER, START, END, TURN }

sealed interface GradientShape {
    /** The grips and where they are, [dp] being the screen's dp; the turn handle on [side] (1 or −1). */
    fun grips(dp: Double, side: Int = 1): List<Pair<Grip, Pt>>

    /** What a finger at [p] takes hold of: a grip near it, else the shape itself from anywhere inside; null: nothing. */
    fun grab(p: Pt, dp: Double, side: Int = 1): Grip?

    /** The shape after a finger holding [grip] went from [from] to [to]. */
    fun dragged(grip: Grip, from: Pt, to: Pt): GradientShape

    /** How far it is turned, 0 to 90 or 180 degrees, for the pill. */
    val turn: Int
}

private const val REACH = 28.0
private const val LEAST = 0.01

/** An angle in −180 to 180 degrees. */
internal fun wrapped(a: Double): Double = ((a + 180) % 360 + 360) % 360 - 180

private fun nearest(grips: List<Pair<Grip, Pt>>, p: Pt, reach: Double): Grip? =
    grips.minByOrNull { (it.second - p).length }?.takeIf { (it.second - p).length < reach }?.first

data class RadialShape(val center: Pt, val rx: Double, val ry: Double, val angle: Double = 0.0, val feather: Double = 50.0) : GradientShape {
    fun at(x: Double, y: Double): Pt = center + Pt(x, y).turned(angle)

    override fun grips(dp: Double, side: Int): List<Pair<Grip, Pt>> = buildList {
        add(Grip.MOVE to center)
        add(Grip.RIGHT to at(rx, 0.0))
        add(Grip.LEFT to at(-rx, 0.0))
        add(Grip.BOTTOM to at(0.0, ry))
        add(Grip.TOP to at(0.0, -ry))
        // where the soft edge begins, kept clear of the dots at both its ends (no room: the bar's Feather does it)
        if (rx > 56 * dp) add(Grip.FEATHER to at((rx * (1 - feather / 100)).coerceIn(28 * dp, rx - 28 * dp), 0.0))
        add(Grip.TURN to at(0.0, -side * (ry + 34 * dp)))
    }

    override fun grab(p: Pt, dp: Double, side: Int): Grip? = nearest(grips(dp, side), p, REACH * dp) ?: run {
        val d = (p - center).turned(-angle)
        if (hypot(d.x / rx, d.y / ry) <= 1) Grip.MOVE else null
    }

    override fun dragged(grip: Grip, from: Pt, to: Pt): RadialShape {
        val d = (to - from).turned(-angle)
        fun size(r: Double, by: Double) = (r + by).coerceIn(LEAST, 2.0)
        return when (grip) {
            Grip.RIGHT -> copy(rx = size(rx, d.x))
            Grip.LEFT -> copy(rx = size(rx, -d.x))
            Grip.BOTTOM -> copy(ry = size(ry, d.y))
            Grip.TOP -> copy(ry = size(ry, -d.y))
            Grip.FEATHER -> copy(feather = (feather - d.x / rx * 100).coerceIn(0.0, 100.0))
            Grip.TURN -> copy(angle = wrapped(angle + (to - center).direction - (from - center).direction))
            else -> copy(center = center + (to - from))
        }
    }

    // half a turn round it is the same ellipse again
    override val turn: Int get() = abs(wrapped(angle * 2) / 2).roundToInt()
}

data class LinearShape(val start: Pt, val end: Pt) : GradientShape {
    private val middle get() = (start + end) * 0.5

    /** From its full side to its empty one, a unit long. */
    private val axis: Pt get() = (end - start).let { d -> if (d.length < 1e-9) Pt(0.0, 1.0) else d * (1 / d.length) }

    override fun grips(dp: Double, side: Int): List<Pair<Grip, Pt>> {
        val along = axis.turned(-90.0)
        return listOf(Grip.MOVE to middle, Grip.START to start, Grip.END to end, Grip.TURN to start + along * (side * 90 * dp))
    }

    override fun grab(p: Pt, dp: Double, side: Int): Grip? = nearest(grips(dp, side), p, REACH * dp) ?: run {
        // the lines themselves, all their length, then the band between them
        val t = (p - start).dot(axis)
        val length = (end - start).length
        when {
            abs(t) < 14 * dp -> Grip.START
            abs(t - length) < 14 * dp -> Grip.END
            t > 0 && t < length -> Grip.MOVE
            else -> null
        }
    }

    override fun dragged(grip: Grip, from: Pt, to: Pt): LinearShape {
        val d = to - from
        val along = d.dot(axis)
        val length = (end - start).length
        return when (grip) {
            // the fade wider or narrower, its direction kept, and never past the other line
            Grip.START -> copy(start = start + axis * along.coerceAtMost(length - LEAST))
            Grip.END -> copy(end = end + axis * along.coerceAtLeast(LEAST - length))
            Grip.TURN -> {
                val m = middle
                val by = (to - m).direction - (from - m).direction
                LinearShape(m + (start - m).turned(by), m + (end - m).turned(by))
            }
            else -> LinearShape(start + d, end + d)
        }
    }

    // as it is placed, its full side up, it isn't turned
    override val turn: Int get() = abs(wrapped((end - start).direction - 90)).roundToInt()
}

/**
 * A gradient of [kind] drawn by a finger from [from] to [to], [right] being the screen's right on the
 * photo: a radial round where the finger went down, its edge at the finger; a linear full where it went
 * down and gone where it is.
 */
fun drawnShape(kind: String, from: Pt, to: Pt, right: Pt): GradientShape {
    if (kind == "linear") return LinearShape(from, to)
    val angle = right.direction
    val d = (to - from).turned(-angle)
    // the finger on the ellipse, and no ellipse a sliver of its other side
    val w = abs(d.x) * SQRT2
    val h = abs(d.y) * SQRT2
    return RadialShape(from, max(max(w, h * 0.35), LEAST), max(max(h, w * 0.35), LEAST), angle)
}

private const val SQRT2 = 1.4142135623730951

/** A gradient of [kind] of the usual size about [at], a photo [zoom] times in. */
fun placedShape(kind: String, at: Pt, right: Pt, zoom: Double): GradientShape {
    if (kind == "linear") {
        val down = right.turned(90.0).let { it * (0.12 / zoom / it.length.coerceAtLeast(1e-9)) }
        return LinearShape(at - down, at + down)
    }
    return RadialShape(at, 0.2 / zoom, 0.15 / zoom, right.direction)
}

/**
 * A brush of radius [r] as its rings show it: where its soft edge begins, and where next to nothing of it
 * is left (a tenth). As the engine's brush paints (`spread_fade`: a full core, then a Gaussian).
 */
fun brushRings(r: Float, feather: Float): Pair<Float, Float> {
    val f = (feather / 100f).coerceIn(0f, 1f)
    val core = (1f - f * (0.68f + 0.32f * f)).coerceAtLeast(0f)
    return r * core to r * (core + 1.517f * f)
}

/** The photo's 0–1 (as shapes are kept) to and from [Pt]s, for a photo [width] by [height]. */
class PhotoUnits(width: Double, height: Double) {
    private val long = max(width, height).coerceAtLeast(1e-9)
    private val kx = (width / long).coerceAtLeast(1e-9)
    private val ky = (height / long).coerceAtLeast(1e-9)

    fun of(x: Double, y: Double) = Pt(x * kx, y * ky)
    fun of(p: Pair<Double, Double>) = of(p.first, p.second)
    fun back(p: Pt): Pair<Double, Double> = p.x / kx to p.y / ky

    private fun point(o: JSONObject, key: String): Pt = o.optJSONObject(key).let { of(it?.optDouble("x", 0.5) ?: 0.5, it?.optDouble("y", 0.5) ?: 0.5) }

    /** The gradient kept as [s] (null: [kind] isn't one). */
    fun shape(kind: String, s: JSONObject): GradientShape? = when (kind) {
        "radial" -> RadialShape(point(s, "center"), s.optDouble("rx", 0.2).coerceAtLeast(1e-4), s.optDouble("ry", 0.15).coerceAtLeast(1e-4), s.optDouble("angle", 0.0), s.optDouble("feather", 50.0))
        "linear" -> LinearShape(point(s, "start"), point(s, "end"))
        else -> null
    }

    /** [s] with [shape] in it, what else it holds kept. */
    fun json(shape: GradientShape, s: JSONObject): JSONObject {
        val out = JSONObject(s.toString())
        fun put(key: String, p: Pt) = back(p).let { (x, y) -> out.put(key, JSONObject().put("x", x).put("y", y)) }
        when (shape) {
            is RadialShape -> {
                put("center", shape.center)
                out.put("rx", shape.rx).put("ry", shape.ry).put("angle", shape.angle).put("feather", shape.feather)
            }
            is LinearShape -> {
                put("start", shape.start)
                put("end", shape.end)
            }
        }
        return out
    }
}

/** On which side of a shape its turn handle is: the one where [visible] shows it. */
internal fun turnSide(shape: GradientShape, dp: Double, screen: (Pt) -> Offset, visible: androidx.compose.ui.geometry.Rect): Int {
    fun shown(side: Int) = visible.contains(screen(shape.grips(dp, side).first { it.first == Grip.TURN }.second))
    return if (!shown(1) && shown(-1)) -1 else 1
}
