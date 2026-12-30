package ai.storyteller.lightcraft.ai

import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.core.partsEdge
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.sun.jna.Memory
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A photo as the models read it: display sRGB, 4 bytes a pixel (R, G, B, A), row by row. */
class SegInput(val width: Int, val height: Int, val rgba: ByteArray)

/**
 * Select Subject, Sky and Object worked out on the phone with small ONNX models (ONNX Runtime,
 * MIT), each loaded only while it runs. Every answer is a `SegMask` JSON over the whole photo
 * ([SegMaskCodec]), which the engine takes as a mask's `seg` (no model needed there). Not
 * thread-safe: one call at a time.
 */
class AiSelect(private val context: Context) {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    private fun session(f: AiModelFile): OrtSession {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        return env.createSession(AiModels.file(context, f).path, opts)
    }

    /** [img] stretched to `size × size`, ImageNet-normalized planes (N, C, H, W); [maxDivide]: ÷ the image's brightest value first (U²-Net's way). */
    private fun planes(img: SegInput, size: Int, maxDivide: Boolean): FloatArray {
        val n = size * size
        val out = FloatArray(3 * n)
        var top = 0f
        for (y in 0 until size) {
            val sy = min(img.height - 1, ((y + 0.5f) * img.height / size).toInt())
            for (x in 0 until size) {
                val sx = min(img.width - 1, ((x + 0.5f) * img.width / size).toInt())
                val o = (sy * img.width + sx) * 4
                for (c in 0 until 3) {
                    val v = (img.rgba[o + c].toInt() and 0xFF).toFloat()
                    out[c * n + y * size + x] = v
                    if (v > top) top = v
                }
            }
        }
        val div = if (maxDivide) max(top, 1f) else 255f
        for (c in 0 until 3) {
            val m = MEAN[c]
            val s = STD[c]
            for (i in 0 until n) out[c * n + i] = (out[c * n + i] / div - m) / s
        }
        return out
    }

    /**
     * What photo [photo] needs of [kinds] ([AiFeature.kind]: a preset's `selects`) for a preset's masks,
     * worked out unless [session] has it already. The models must be on the phone. [on]: asked in between, to stop.
     */
    fun fill(session: MobileSession, photo: ULong, kinds: List<String>, on: () -> Unit = {}) {
        val missing = kinds.filter { !session.hasSelection(photo, it) }.groupBy(AiFeature::of)
        fun input(edge: UInt) = session.renderSegmentInput(photo, edge).let { SegInput(it.width.toInt(), it.height.toInt(), it.rgba) }
        if (AiFeature.SUBJECT in missing || AiFeature.SKY in missing) {
            val img = input(INPUT_EDGE)
            for (f in listOf(AiFeature.SUBJECT, AiFeature.SKY)) if (f in missing) {
                on()
                session.setSelection(photo, f.kind, if (f == AiFeature.SKY) sky(img) else subject(img))
            }
        }
        // (all parts of a person at once: looking is what takes the time)
        missing[AiFeature.PARTS]?.let { parts -> AiParts.find(context, input(partsEdge()), on).use { session.setParts(photo, it, parts) } }
    }

    /** Select Subject: U²-Netp's salient object, 320 × 320; [NOTHING] when nothing stands out (an empty landscape, the night sky). */
    fun subject(img: SegInput): String {
        val size = 320
        val input = planes(img, size, maxDivide = true)
        session(AiFeature.SUBJECT.files[0]).use { s ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
                s.run(mapOf(s.inputNames.first() to t), setOf(s.outputNames.first())).use { r ->
                    val p = (r.get(0) as OnnxTensor).floatBuffer
                    val a = FloatArray(size * size) { p.get(it) }
                    val lo = a.min()
                    val hi = a.max()
                    if (!standsOut(a)) return NOTHING
                    val span = max(hi - lo, 1e-6f)
                    for (i in a.indices) a[i] = SegMaskCodec.logit((a[i] - lo) / span)
                    return SegMaskCodec.encode(size, a)
                }
            }
        }
    }

    /**
     * Select Sky: PP-MobileSeg's ADE20K classes at 512 × 512, the sky's (class 2) logit against all
     * the others. Its answer (150 classes, 157 MB) goes into memory outside the Java heap.
     */
    fun sky(img: SegInput): String = SegMaskCodec.encode(SKY_SIDE, scene(img).sky)

    /** [sky]: how sure it is that there is sky (above 0, it is); [ground]: what is there otherwise ([Ground]). */
    class Scene(val sky: FloatArray, val ground: ByteArray)

    /** What is where, on [SKY_SIDE] × [SKY_SIDE] places over the photo. */
    fun scene(img: SegInput): Scene {
        val size = SKY_SIDE
        val n = size * size
        val input = planes(img, size, maxDivide = false)
        val bytes = CLASSES.toLong() * n * 4
        val mem = Memory(bytes)
        try {
            val outBuf = mem.getByteBuffer(0, bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
            session(AiFeature.SKY.files[0]).use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
                    OnnxTensor.createTensor(env, outBuf, longArrayOf(1, CLASSES.toLong(), size.toLong(), size.toLong())).use { out ->
                        s.run(mapOf(s.inputNames.first() to t), mapOf(s.outputNames.first() to out)).close()
                    }
                }
            }
            val logits = FloatArray(n)
            val others = FloatArray(n) { Float.NEGATIVE_INFINITY }
            val ground = ByteArray(n)
            // the strongest other class per pixel, then the sum against it (steady)
            for (c in 0 until CLASSES) {
                if (c == SKY) continue
                val base = c * n
                val kind = Ground.of(c)
                for (i in 0 until n) {
                    val v = outBuf.get(base + i)
                    if (v > others[i]) {
                        others[i] = v
                        ground[i] = kind
                    }
                }
            }
            val sums = FloatArray(n)
            for (c in 0 until CLASSES) {
                if (c == SKY) continue
                val base = c * n
                for (i in 0 until n) sums[i] += exp(outBuf.get(base + i) - others[i])
            }
            for (i in 0 until n) logits[i] = outBuf.get(SKY * n + i) - (others[i] + ln(sums[i]))
            return Scene(logits, ground)
        } finally {
            mem.close()
        }
    }

    private var embedFor: Any? = null
    private var embedding: FloatArray? = null

    /** Forget the photo kept for Object taps (another photo, or done). */
    fun forgetObject() {
        embedFor = null
        embedding = null
    }

    /**
     * Select Object: MobileSAM's object at [include] points (photo 0–1), leaving out [exclude].
     * The photo is read once per [key] (about half a second), each tap after that is quick.
     */
    fun objectAt(key: Any, img: SegInput, include: List<Pair<Double, Double>>, exclude: List<Pair<Double, Double>>): String =
        found(key, img, include, exclude, null) { a, w, h ->
            val side = min(OBJECT_SIDE, max(w, h))
            SegMaskCodec.encode(side, SegMaskCodec.toSquare(a, w, h, side))
        }

    /**
     * What [objectAt] finds as 0 or 255 for each of [img]'s pixels; [box]: a box around the thing
     * (left, top, right, bottom, 0–1), surer than a tap.
     */
    fun objectPixels(key: Any, img: SegInput, include: List<Pair<Double, Double>>, box: DoubleArray? = null): ByteArray =
        found(key, img, include, emptyList(), box) { a, w, h ->
            ByteArray(img.width * img.height) { i ->
                val x = min(w - 1, (i % img.width) * w / img.width)
                val y = min(h - 1, (i / img.width) * h / img.height)
                if (a[y * w + x] > 0f) -1 else 0
            }
        }

    private fun <T> found(
        key: Any, img: SegInput, include: List<Pair<Double, Double>>, exclude: List<Pair<Double, Double>>, box: DoubleArray?,
        take: (FloatArray, Int, Int) -> T,
    ): T {
        val (w, h) = img.width to img.height
        val scale = 1024f / max(w, h)
        val emb = embedding.takeIf { embedFor == key } ?: run {
            // the encoder's input: the photo with its long side 1024 pixels (SAM's frame)
            val tw = (w * scale).toInt().coerceIn(1, 1024)
            val th = (h * scale).toInt().coerceIn(1, 1024)
            val px = FloatArray(tw * th * 3)
            for (y in 0 until th) {
                val sy = min(h - 1, ((y + 0.5f) * h / th).toInt())
                for (x in 0 until tw) {
                    val sx = min(w - 1, ((x + 0.5f) * w / tw).toInt())
                    val o = (sy * w + sx) * 4
                    for (c in 0 until 3) px[(y * tw + x) * 3 + c] = (img.rgba[o + c].toInt() and 0xFF).toFloat()
                }
            }
            session(AiFeature.OBJECT.files[0]).use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(px), longArrayOf(th.toLong(), tw.toLong(), 3)).use { t ->
                    s.run(mapOf(s.inputNames.first() to t)).use { r ->
                        val b = (r.get(0) as OnnxTensor).floatBuffer
                        FloatArray(b.remaining()).also { b.get(it) }
                    }
                }
            }.also {
                embedFor = key
                embedding = it
            }
        }
        // a box is its two corners, labelled 2 and 3; points alone end with SAM's padding point
        val corners = box?.let { listOf((it[0] to it[1]) to 2f, (it[2] to it[3]) to 3f) }.orEmpty()
        val pts = corners + include.map { it to 1f } + exclude.map { it to 0f }
        val k = pts.size + (if (box == null) 1 else 0)
        val coords = FloatArray(k * 2)
        val labels = FloatArray(k)
        pts.forEachIndexed { i, (p, l) ->
            coords[i * 2] = (p.first * w).toFloat() * scale
            coords[i * 2 + 1] = (p.second * h).toFloat() * scale
            labels[i] = l
        }
        if (box == null) labels[k - 1] = -1f
        session(AiFeature.OBJECT.files[1]).use { s ->
            val inputs = mapOf(
                "image_embeddings" to OnnxTensor.createTensor(env, FloatBuffer.wrap(emb), longArrayOf(1, 256, 64, 64)),
                "point_coords" to OnnxTensor.createTensor(env, FloatBuffer.wrap(coords), longArrayOf(1, k.toLong(), 2)),
                "point_labels" to OnnxTensor.createTensor(env, FloatBuffer.wrap(labels), longArrayOf(1, k.toLong())),
                "mask_input" to OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(256 * 256)), longArrayOf(1, 1, 256, 256)),
                "has_mask_input" to OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1)),
                "orig_im_size" to OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(h.toFloat(), w.toFloat())), longArrayOf(2)),
            )
            try {
                s.run(inputs, setOf("masks")).use { r ->
                    val m = (r.get(0) as OnnxTensor)
                    val shape = m.info.shape
                    val mh = shape[shape.size - 2].toInt()
                    val mw = shape[shape.size - 1].toInt()
                    val b = m.floatBuffer
                    val a = FloatArray(mw * mh).also { b.get(it) }
                    return take(a, mw, mh)
                }
            } finally {
                inputs.values.forEach { it.close() }
            }
        }
    }

    companion object {
        const val SKY_SIDE = 512

        /** How sure U²-Netp is of a subject: far more than this; of an empty scene it is below 0.2. */
        private const val SURE = 0.4f

        /** And its least share of the photo: a stalk in a hedge is sure, too, and a 700th. */
        private const val LEAST = 1f / 400

        /** Whether [found], the model's answer (0–1), has a subject. Its faintest guess, stretched to its own range, would look like one. */
        internal fun standsOut(found: FloatArray): Boolean = found.count { it >= SURE } >= found.size * LEAST

        /** The answer that there is no subject. */
        val NOTHING: String by lazy { SegMaskCodec.encode(8, FloatArray(64) { -15f }) }

        private const val INPUT_EDGE = 512u
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
        private const val CLASSES = 150
        private const val SKY = 2
        private const val OBJECT_SIDE = 512
    }
}
