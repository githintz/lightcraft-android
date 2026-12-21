package ai.storyteller.lightcraft.ai

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The engine's stored AI selection (`SegMask`, crates/develop/src/segmask.rs) made on the phone:
 * `side × side` logits over the whole photo (uncropped, turned as it is) stretched to a square,
 * each kept as `round(logit × 8)` in a signed byte, raw-deflated and base64'd. A mask added with
 * one needs no model in the engine.
 */
object SegMaskCodec {
    private const val SCALE = 8f
    const val MAX_SIDE = 1024

    /** `{"side":N,"data":"…"}` for [logits] (`side × side`, row by row). */
    fun encode(side: Int, logits: FloatArray): String {
        require(side in 1..MAX_SIDE && logits.size >= side * side) { "bad grid" }
        val q = ByteArray(side * side) { i -> (logits[i] * SCALE).roundToInt().coerceIn(-127, 127).toByte() }
        val d = Deflater(8, true)
        d.setInput(q)
        d.finish()
        val out = ByteArrayOutputStream(q.size / 4 + 64)
        val buf = ByteArray(16 * 1024)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return "{\"side\":$side,\"data\":\"${Base64.getEncoder().encodeToString(out.toByteArray())}\"}"
    }

    /** The logits back from [data] (for checks; the engine reads them itself). */
    fun decode(side: Int, data: String): FloatArray? {
        val z = runCatching { Base64.getDecoder().decode(data) }.getOrNull() ?: return null
        val inf = Inflater(true)
        inf.setInput(z)
        val q = ByteArray(side * side)
        var n = 0
        try {
            while (n < q.size && !inf.finished()) {
                val k = inf.inflate(q, n, q.size - n)
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break
                n += k
            }
        } catch (_: Exception) {
            n = -1
        } finally {
            inf.end()
        }
        if (n != q.size) return null
        return FloatArray(q.size) { q[it] / SCALE }
    }

    /** A probability as a logit (kept off 0 and 1). */
    fun logit(p: Float): Float {
        val c = p.coerceIn(1e-4f, 1f - 1e-4f)
        return ln(c / (1f - c))
    }

    fun sigmoid(l: Float): Float = 1f / (1f + exp(-l))

    /** [src] (`w × h`, row by row) sampled onto a `side × side` grid stretched over it (bilinear, cell centres). */
    fun toSquare(src: FloatArray, w: Int, h: Int, side: Int): FloatArray {
        val out = FloatArray(side * side)
        for (y in 0 until side) {
            val sy = ((y + 0.5f) * h / side - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val y0 = floor(sy).toInt()
            val y1 = minOf(y0 + 1, h - 1)
            val fy = sy - y0
            for (x in 0 until side) {
                val sx = ((x + 0.5f) * w / side - 0.5f).coerceIn(0f, (w - 1).toFloat())
                val x0 = floor(sx).toInt()
                val x1 = minOf(x0 + 1, w - 1)
                val fx = sx - x0
                val top = src[y0 * w + x0] * (1 - fx) + src[y0 * w + x1] * fx
                val bottom = src[y1 * w + x0] * (1 - fx) + src[y1 * w + x1] * fx
                out[y * side + x] = top * (1 - fy) + bottom * fy
            }
        }
        return out
    }
}
