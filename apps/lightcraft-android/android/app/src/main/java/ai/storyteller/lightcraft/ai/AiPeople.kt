package ai.storyteller.lightcraft.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.storyteller.lightcraft.core.SeenOutline
import ai.storyteller.lightcraft.core.SeenView
import android.content.Context
import com.sun.jna.Memory
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Everybody in a photo, and the things around them, outlined on the phone (RTMDet-Ins tiny, ONNX
 * Runtime): the whole photo, and closer in four overlapping parts, where small people show. The
 * engine makes one list of it (`findPeople`).
 */
object AiPeople {
    /** Long edge of the picture it reads. */
    const val EDGE = 1280u

    private const val SIDE = 640
    private const val LEAST = 0.25f

    /** More outlines than this in one answer are read from memory outside the Java heap (1.6 MB each). */
    private const val HEAP = 24

    // (the model reads blue, green, red)
    private val MEAN = floatArrayOf(103.53f, 116.28f, 123.675f)
    private val STD = floatArrayOf(57.375f, 57.12f, 58.395f)

    /** What it sees of [img]; [on]: asked before each part, to stop. */
    fun look(context: Context, img: SegInput, on: () -> Unit): List<SeenView> = look(context, img, parts(img.width, img.height), on)

    /** Only what shows on the whole photo: enough where people are large (their parts, [AiParts]). */
    fun whole(context: Context, img: SegInput, on: () -> Unit): List<SeenView> = look(context, img, parts(img.width, img.height).take(1), on)

    private fun look(context: Context, img: SegInput, parts: List<IntArray>, on: () -> Unit): List<SeenView> {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        return env.createSession(AiModels.file(context, AiFeature.PEOPLE.files[0]).path, opts).use { s ->
            parts.map { p ->
                on()
                SeenView(listOf(p[0].toDouble() / img.width, p[1].toDouble() / img.height, p[2].toDouble() / img.width, p[3].toDouble() / img.height), part(env, s, img, p))
            }
        }
    }

    /** The parts of a photo of [w] × [h] looked at, as left, top, right, bottom: all of it, and its quarters with a fifth more. */
    internal fun parts(w: Int, h: Int): List<IntArray> {
        val (pw, ph) = (w * 0.6).roundToInt().coerceAtLeast(1) to (h * 0.6).roundToInt().coerceAtLeast(1)
        return listOf(intArrayOf(0, 0, w, h)) + listOf(0, h - ph).flatMap { y -> listOf(0, w - pw).map { x -> intArrayOf(x, y, x + pw, y + ph) } }
    }

    private fun part(env: OrtEnvironment, s: OrtSession, img: SegInput, p: IntArray): List<SeenOutline> {
        val (w, h) = p[2] - p[0] to p[3] - p[1]
        val k = SIDE.toFloat() / max(w, h)
        val (rw, rh) = (w * k).roundToInt().coerceIn(1, SIDE) to (h * k).roundToInt().coerceIn(1, SIDE)
        val input = OnnxTensor.createTensor(env, FloatBuffer.wrap(input(img, p, rw, rh)), longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong()))
        input.use { t ->
            val inputs = mapOf(s.inputNames.first() to t)
            s.run(inputs).use { r ->
                val dets = r.get("dets").get() as OnnxTensor
                val n = dets.info.shape[1].toInt()
                if (n == 0) return emptyList()
                val boxes = dets.floatBuffer
                val labels = (r.get("labels").get() as OnnxTensor).longBuffer
                val read = { masks: FloatBuffer -> (0 until n).mapNotNull { i -> outline(i, boxes, labels.get(i), masks, img, p, k, rw, rh) } }
                if (n <= HEAP) return read((r.get("masks").get() as OnnxTensor).floatBuffer)
            }
            // a crowd: once more, now that it is known how many, into memory of our own
            return crowd(env, s, inputs, img, p, k, rw, rh)
        }
    }

    private fun crowd(env: OrtEnvironment, s: OrtSession, inputs: Map<String, OnnxTensor>, img: SegInput, p: IntArray, k: Float, rw: Int, rh: Int): List<SeenOutline> {
        val n = s.run(inputs, setOf("dets", "labels")).use { (it.get("dets").get() as OnnxTensor).info.shape[1].toInt() }
        if (n == 0) return emptyList()
        val bytes = n.toLong() * SIDE * SIDE * 4
        val mem = Memory(bytes)
        try {
            val masks = mem.getByteBuffer(0, bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
            OnnxTensor.createTensor(env, masks, longArrayOf(1, n.toLong(), SIDE.toLong(), SIDE.toLong())).use { out ->
                s.run(inputs, setOf("dets", "labels"), mapOf("masks" to out)).use { r ->
                    val boxes = (r.get("dets").get() as OnnxTensor).floatBuffer
                    val labels = (r.get("labels").get() as OnnxTensor).longBuffer
                    return (0 until n).mapNotNull { i -> outline(i, boxes, labels.get(i), masks, img, p, k, rw, rh) }
                }
            }
        } finally {
            mem.close()
        }
    }

    /** Part [p] of [img] in the top left corner of the model's square, grey around it. */
    internal fun input(img: SegInput, p: IntArray, rw: Int, rh: Int): FloatArray {
        val n = SIDE * SIDE
        val out = FloatArray(3 * n) { (GREY - MEAN[it / n]) / STD[it / n] }
        val (w, h) = p[2] - p[0] to p[3] - p[1]
        for (y in 0 until rh) {
            val sy = ((y + 0.5f) * h / rh - 0.5f).coerceIn(0f, h - 1f)
            val (y0, ty) = sy.toInt() to sy - floor(sy)
            val y1 = min(y0 + 1, h - 1)
            for (x in 0 until rw) {
                val sx = ((x + 0.5f) * w / rw - 0.5f).coerceIn(0f, w - 1f)
                val (x0, tx) = sx.toInt() to sx - floor(sx)
                val x1 = min(x0 + 1, w - 1)
                for (c in 0 until 3) {
                    fun at(px: Int, py: Int) = (img.rgba[((p[1] + py) * img.width + p[0] + px) * 4 + 2 - c].toInt() and 0xFF).toFloat()
                    val top = at(x0, y0) * (1 - tx) + at(x1, y0) * tx
                    val low = at(x0, y1) * (1 - tx) + at(x1, y1) * tx
                    out[c * n + y * SIDE + x] = (top * (1 - ty) + low * ty - MEAN[c]) / STD[c]
                }
            }
        }
        return out
    }

    /** The [i]th thing seen, cut out of its mask; null when the model is guessing. */
    private fun outline(i: Int, boxes: FloatBuffer, label: Long, masks: FloatBuffer, img: SegInput, p: IntArray, k: Float, rw: Int, rh: Int): SeenOutline? {
        val score = boxes.get(i * 5 + 4)
        if (score < LEAST) return null
        val (x0, y0) = max(0, boxes.get(i * 5).toInt() - 2) to max(0, boxes.get(i * 5 + 1).toInt() - 2)
        val (x1, y1) = min(rw, ceil(boxes.get(i * 5 + 2)).toInt() + 2) to min(rh, ceil(boxes.get(i * 5 + 3)).toInt() + 2)
        if (x1 - x0 < 2 || y1 - y0 < 2) return null
        val (w, h) = x1 - x0 to y1 - y0
        val from = i * SIDE * SIDE
        val data = ByteArray(w * h) { j -> (masks.get(from + (y0 + j / w) * SIDE + x0 + j % w) * 255f).toInt().coerceIn(0, 255).toByte() }
        fun u(v: Int) = ((p[0] + v / k) / img.width).toDouble().coerceIn(0.0, 1.0)
        fun v(v: Int) = ((p[1] + v / k) / img.height).toDouble().coerceIn(0.0, 1.0)
        return SeenOutline(label.toUInt(), score, listOf(u(x0), v(y0), u(x1), v(y1)), w.toUInt(), h.toUInt(), data)
    }

    private const val GREY = 114f
}
