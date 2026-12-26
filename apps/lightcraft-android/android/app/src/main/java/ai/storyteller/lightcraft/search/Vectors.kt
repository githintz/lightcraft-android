package ai.storyteller.lightcraft.search

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the model says of a picture or of words: [SIZE] numbers of length 1. The nearer two point, the better they fit. */
object Vectors {
    const val SIZE = 768

    /** A row as it is kept: how much one step is worth, then every number in one byte. */
    const val ROW = 4 + SIZE

    /** Longest side of the pictures looked at. Always the same, or the same photo would look different to the model. */
    const val PICTURE = 160

    /** What the model takes. */
    const val EDGE = 224

    /** Names the model, the size of the pictures and how rows are written: another of any of them can't be compared (`docs/STORAGE.md` in Shutterkeep). */
    const val MODEL = "siglip2-b16-p160-i8"

    fun unit(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x * x
        val by = (1 / sqrt(s).coerceAtLeast(1e-9)).toFloat()
        return FloatArray(v.size) { v[it] * by }
    }

    fun row(v: FloatArray): ByteArray {
        val u = unit(v)
        val step = (u.maxOf { abs(it) } / 127f).coerceAtLeast(1e-9f)
        val out = ByteBuffer.allocate(ROW).putFloat(step)
        for (x in u) out.put((x / step).roundToInt().coerceIn(-127, 127).toByte())
        return out.array()
    }

    fun ofRow(row: ByteArray): FloatArray {
        val step = ByteBuffer.wrap(row).float
        return FloatArray(SIZE) { row[4 + it] * step }
    }

    /**
     * A picture as the model takes it: stretched to a square of [EDGE], every colour from −1 to 1,
     * all red, then all green, then all blue. [argb] in rows of [w]. Larger pictures are averaged down.
     */
    fun picture(argb: IntArray, w: Int, h: Int): FloatArray {
        val across = Stretch(w)
        val down = Stretch(h)
        val out = FloatArray(3 * EDGE * EDGE)
        val rows = FloatArray(3 * EDGE * h)
        for (y in 0 until h) for (x in 0 until EDGE) {
            var r = 0f
            var g = 0f
            var b = 0f
            val f = across.first[x]
            across.weights[x].forEachIndexed { i, k ->
                val p = argb[y * w + f + i]
                r += k * (p shr 16 and 0xff)
                g += k * (p shr 8 and 0xff)
                b += k * (p and 0xff)
            }
            val at = 3 * (y * EDGE + x)
            rows[at] = r
            rows[at + 1] = g
            rows[at + 2] = b
        }
        for (y in 0 until EDGE) {
            val f = down.first[y]
            val ks = down.weights[y]
            for (x in 0 until EDGE) for (c in 0 until 3) {
                var s = 0f
                for (i in ks.indices) s += ks[i] * rows[3 * ((f + i) * EDGE + x) + c]
                out[c * EDGE * EDGE + y * EDGE + x] = s / 127.5f - 1f
            }
        }
        return out
    }

    /** From [size] pixels to [EDGE]: which of them each new one is made of, and how much of each. */
    private class Stretch(size: Int) {
        val first = IntArray(EDGE)
        val weights: Array<FloatArray>

        init {
            val scale = size.toDouble() / EDGE
            val reach = max(scale, 1.0)
            weights = Array(EDGE) { i ->
                val middle = (i + 0.5) * scale
                val from = floor(middle - reach + 0.5).toInt().coerceAtLeast(0)
                val to = floor(middle + reach + 0.5).toInt().coerceAtMost(size).coerceAtLeast(from + 1)
                first[i] = from
                val k = DoubleArray(to - from) { (1 - abs(from + it + 0.5 - middle) / reach).coerceAtLeast(0.0) }
                val sum = k.sum()
                FloatArray(k.size) { if (sum > 0) (k[it] / sum).toFloat() else 1f / k.size }
            }
        }
    }
}

/** Where what fits ends and what fits only partly begins (worked out on 6,000 photos with descriptions, ROADMAP in Shutterkeep's repository). */
class Limits(val good: Float, val less: Float) {
    companion object {
        /**
         * For words: [best] of the photos asked about, [mean] and [spread] of all photos. What stands
         * out from them fits; but in a library where a third is snow, snow doesn't stand out: those
         * close to the best always fit.
         */
        fun words(best: Float, mean: Float, spread: Float) = Limits(
            maxOf(0.105f, best - 0.045f, minOf(mean + 2.3f * spread, best - 0.02f)),
            maxOf(0.075f, best - 0.075f, minOf(mean + 1.5f * spread, best - 0.05f)),
        )

        /** For a photo: nearly the same picture, and the same kind of picture. */
        val PHOTO = Limits(0.905f, 0.8f)

        /** Most photos shown of each kind. */
        const val MOST = 500
        const val MOST_ALIKE = 60
    }
}
