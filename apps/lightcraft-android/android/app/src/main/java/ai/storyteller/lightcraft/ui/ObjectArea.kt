package ai.storyteller.lightcraft.ui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What is chosen on a photo to be removed: 0 or 255 for each of [width] × [height] places of the
 * photo as the editor shows it, without its crop. Never changed: each step makes a new one.
 */
class ObjectArea(val width: Int, val height: Int, val on: ByteArray) {
    init {
        require(on.size == width * height)
    }

    private val chosen: Int by lazy { on.count { it.toInt() != 0 } }

    val isEmpty: Boolean get() = chosen == 0

    /** How much of the photo it is, 0–1. */
    val share: Double get() = chosen.toDouble() / on.size

    /** Whether the place at [x], [y] (0–1) is chosen. */
    fun at(x: Double, y: Double): Boolean {
        val (i, j) = floor(x * width).toInt() to floor(y * height).toInt()
        return i in 0 until width && j in 0 until height && on[j * width + i].toInt() != 0
    }

    operator fun plus(other: ObjectArea): ObjectArea {
        require(other.width == width && other.height == height)
        return ObjectArea(width, height, ByteArray(on.size) { if (on[it].toInt() != 0 || other.on[it].toInt() != 0) -1 else 0 })
    }

    /** Painted along [path] (0–1) with a round brush of [radius] (a fraction of the long edge); [rub]: taken away there. */
    fun painted(path: List<Pair<Double, Double>>, radius: Double, rub: Boolean): ObjectArea {
        val out = on.copyOf()
        val v: Byte = if (rub) 0 else -1
        val r = max(radius * max(width, height), 0.75)
        val pts = path.map { (x, y) -> x * width - 0.5 to y * height - 0.5 }
        for (i in pts.indices) {
            val (ax, ay) = pts[max(0, i - 1)]
            val (bx, by) = pts[i]
            val (dx, dy) = bx - ax to by - ay
            val long = dx * dx + dy * dy
            for (y in max(0, floor(min(ay, by) - r).toInt())..min(height - 1, floor(max(ay, by) + r).toInt() + 1)) {
                for (x in max(0, floor(min(ax, bx) - r).toInt())..min(width - 1, floor(max(ax, bx) + r).toInt() + 1)) {
                    val t = if (long == 0.0) 0.0 else (((x - ax) * dx + (y - ay) * dy) / long).coerceIn(0.0, 1.0)
                    if (hypot(x - ax - t * dx, y - ay - t * dy) <= r) out[y * width + x] = v
                }
            }
        }
        return ObjectArea(width, height, out)
    }

    /** How many separate things it is (parts that nearly touch are one). */
    fun things(): Int {
        val cell = max(1, max(width, height) / 160)
        val (w, h) = (width + cell - 1) / cell to (height + cell - 1) / cell
        val grid = BooleanArray(w * h)
        for (i in on.indices) if (on[i].toInt() != 0) grid[i / width / cell * w + i % width / cell] = true
        var n = 0
        val stack = ArrayDeque<Int>()
        for (start in grid.indices) {
            if (!grid[start]) continue
            n++
            grid[start] = false
            stack.addLast(start)
            while (stack.isNotEmpty()) {
                val at = stack.removeLast()
                for (y in max(0, at / w - 1)..min(h - 1, at / w + 1)) for (x in max(0, at % w - 1)..min(w - 1, at % w + 1)) {
                    if (grid[y * w + x]) {
                        grid[y * w + x] = false
                        stack.addLast(y * w + x)
                    }
                }
            }
        }
        return n
    }

    /** Its middle, on it where it can be (0–1): where its ring stands. */
    fun middle(): Pair<Double, Double>? {
        if (isEmpty) return null
        var sx = 0.0
        var sy = 0.0
        for (i in on.indices) if (on[i].toInt() != 0) {
            sx += i % width
            sy += i / width
        }
        val (mx, my) = sx / chosen to sy / chosen
        var best = 0
        var near = Double.MAX_VALUE
        for (i in on.indices) if (on[i].toInt() != 0) {
            val d = hypot(i % width - mx, i / width - my)
            if (d < near) {
                near = d
                best = i
            }
        }
        return (best % width + 0.5) / width to (best / width + 0.5) / height
    }

    /** Its outlines (0–1, x then y, closed), holes among them. */
    fun outlines(): List<DoubleArray> {
        var (x0, y0) = width to height
        var (x1, y1) = -1 to -1
        for (i in on.indices) if (on[i].toInt() != 0) {
            val (x, y) = i % width to i / width
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        if (x1 < 0) return emptyList()
        // along the pixels' edges, the chosen ones at the right: at each corner, which ways an edge leaves it (right, down, left, up)
        val w = x1 - x0 + 2
        val edges = ByteArray(w * (y1 - y0 + 2))
        fun at(x: Int, y: Int) = x in 0 until width && y in 0 until height && on[y * width + x].toInt() != 0
        fun leave(x: Int, y: Int, way: Int) {
            val i = (y - y0) * w + x - x0
            edges[i] = (edges[i].toInt() or (1 shl way)).toByte()
        }
        for (y in y0..y1) for (x in x0..x1) {
            if (!at(x, y)) continue
            if (!at(x, y - 1)) leave(x, y, 0)
            if (!at(x + 1, y)) leave(x + 1, y, 1)
            if (!at(x, y + 1)) leave(x + 1, y + 1, 2)
            if (!at(x - 1, y)) leave(x, y + 1, 3)
        }
        val out = ArrayList<DoubleArray>()
        for (start in edges.indices) {
            while (edges[start].toInt() != 0) {
                val loop = ArrayList<Double>()
                var i = start
                var way = Integer.numberOfTrailingZeros(edges[i].toInt())
                while (edges[i].toInt() and (1 shl way) != 0) {
                    edges[i] = (edges[i].toInt() and (1 shl way).inv()).toByte()
                    val next = i + STEP_X[way] + STEP_Y[way] * w
                    // the middle of each edge: a slope then is a line, not stairs
                    loop += x0 + i % w + STEP_X[way] / 2.0
                    loop += y0 + i / w + STEP_Y[way] / 2.0
                    i = next
                    // the sharpest turn right first: two pixels that touch at a corner are two things
                    way = TURNS.map { (way + it) % 4 }.firstOrNull { edges[i].toInt() and (1 shl it) != 0 } ?: break
                }
                val line = simplified(loop)
                if (line.size >= 6) out += DoubleArray(line.size) { if (it % 2 == 0) line[it] / width else line[it] / height }
            }
        }
        return out
    }

    companion object {
        private val STEP_X = intArrayOf(1, 0, -1, 0)
        private val STEP_Y = intArrayOf(0, 1, 0, -1)
        private val TURNS = intArrayOf(1, 0, 3)

        /** The long edge of an area: a pixel is about five of a 45-megapixel photo's. */
        const val EDGE = 1536

        /** Nothing chosen, on a photo of [photoWidth] × [photoHeight]. */
        fun none(photoWidth: Double, photoHeight: Double): ObjectArea {
            val k = EDGE / max(photoWidth, photoHeight).coerceAtLeast(1.0)
            val (w, h) = max(1, (photoWidth * k).roundToInt()) to max(1, (photoHeight * k).roundToInt())
            return ObjectArea(w, h, ByteArray(w * h))
        }

        /** The inside of the loop [path] (0–1), closed from its end to its start, as an area like [like]. */
        fun inside(path: List<Pair<Double, Double>>, like: ObjectArea): ObjectArea {
            val out = ByteArray(like.on.size)
            val cuts = ArrayList<Double>()
            for (y in 0 until like.height) {
                val v = (y + 0.5) / like.height
                cuts.clear()
                for (i in path.indices) {
                    val (ax, ay) = path[i]
                    val (bx, by) = path[(i + 1) % path.size]
                    if ((ay <= v) != (by <= v)) cuts += (ax + (v - ay) / (by - ay) * (bx - ax)) * like.width - 0.5
                }
                cuts.sort()
                for (k in 0 until cuts.size - 1 step 2) {
                    for (x in max(0, kotlin.math.ceil(cuts[k]).toInt())..min(like.width - 1, floor(cuts[k + 1]).toInt())) out[y * like.width + x] = -1
                }
            }
            return ObjectArea(like.width, like.height, out)
        }

        /** The closed line [xy] with the points left out that lie within 0.7 of what remains. */
        private fun simplified(xy: List<Double>): List<Double> {
            val n = xy.size / 2
            if (n < 4) return xy
            val keep = BooleanArray(n)
            var far = 0
            var most = -1.0
            for (i in 0 until n) hypot(xy[2 * i] - xy[0], xy[2 * i + 1] - xy[1]).let { if (it > most) { most = it; far = i } }
            keep[0] = true
            keep[far] = true
            val todo = ArrayDeque(listOf(0 to far, far to n))
            while (todo.isNotEmpty()) {
                val (a, b) = todo.removeLast()
                val (ax, ay) = xy[2 * a] to xy[2 * a + 1]
                val (dx, dy) = xy[2 * (b % n)] - ax to xy[2 * (b % n) + 1] - ay
                val long = hypot(dx, dy)
                var worst = 0.7
                var at = -1
                for (i in a + 1 until b) {
                    val (px, py) = xy[2 * i] - ax to xy[2 * i + 1] - ay
                    val d = if (long < 1e-9) hypot(px, py) else abs(px * dy - py * dx) / long
                    if (d > worst) {
                        worst = d
                        at = i
                    }
                }
                if (at >= 0) {
                    keep[at] = true
                    todo.addLast(a to at)
                    todo.addLast(at to b)
                }
            }
            return (0 until n).filter { keep[it] }.flatMap { listOf(xy[2 * it], xy[2 * it + 1]) }
        }
    }
}

/** The part of the photo (0–1 of the whole, without lens corrections) a model looks at: all of it, or what a zoomed view shows. */
data class LookAt(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val whole: Boolean get() = left <= 0.0 && top <= 0.0 && right >= 1.0 && bottom >= 1.0

    fun holds(p: Pair<Double, Double>) = p.first in left..right && p.second in top..bottom

    /** A point of the photo, in this part (0–1). */
    fun within(p: Pair<Double, Double>): Pair<Double, Double> =
        ((p.first - left) / (right - left)).coerceIn(0.0, 1.0) to ((p.second - top) / (bottom - top)).coerceIn(0.0, 1.0)

    companion object {
        val ALL = LookAt(0.0, 0.0, 1.0, 1.0)

        /** What to look at for [corners] of the view on the photo: with some room around it, or everything when that isn't much more. */
        fun of(corners: List<Pair<Double, Double>>): LookAt {
            val (l, r) = corners.minOf { it.first } to corners.maxOf { it.first }
            val (t, b) = corners.minOf { it.second } to corners.maxOf { it.second }
            val (mx, my) = (r - l) * 0.15 to (b - t) * 0.15
            val a = LookAt((l - mx).coerceIn(0.0, 1.0), (t - my).coerceIn(0.0, 1.0), (r + mx).coerceIn(0.0, 1.0), (b + my).coerceIn(0.0, 1.0))
            return if (max(a.right - a.left, a.bottom - a.top) > 0.65 || a.right - a.left < 1e-3 || a.bottom - a.top < 1e-3) ALL else a
        }
    }
}
