package ai.storyteller.lightcraft.search

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

private fun session(file: File, threads: Int): OrtSession = OrtSession.SessionOptions().use { o ->
    o.setIntraOpNumThreads(threads)
    o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    // (threads that spin while they wait only heat the phone)
    o.addConfigEntry("session.intra_op.allow_spinning", "0")
    OrtEnvironment.getEnvironment().createSession(file.path, o)
}

/** The one row [r] says of each thing asked about: the model's pooled output. */
private fun rows(r: OrtSession.Result, n: Int): List<FloatArray> {
    val v: OnnxValue = r.get("pooler_output").orElseThrow { IllegalStateException("the model answers something else") }
    val b = (v as OnnxTensor).floatBuffer
    check(b.remaining() == n * Vectors.SIZE) { "the model answers something else" }
    return List(n) { FloatArray(Vectors.SIZE).also(b::get) }
}

/** Looks at pictures. Holds about 200 MB while it is open. */
class PictureReader(file: File, threads: Int) : AutoCloseable {
    private val session = session(file, threads)

    /** What it sees in each of [pictures] ([Vectors.picture]). */
    fun look(pictures: List<FloatArray>): List<FloatArray> {
        val each = 3 * Vectors.EDGE * Vectors.EDGE
        val all = FloatBuffer.allocate(pictures.size * each)
        pictures.forEach { all.put(it) }
        all.flip()
        val shape = longArrayOf(pictures.size.toLong(), 3, Vectors.EDGE.toLong(), Vectors.EDGE.toLong())
        return OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), all, shape).use { t ->
            session.run(mapOf(session.inputNames.first() to t), setOf("pooler_output")).use { rows(it, pictures.size) }
        }
    }

    override fun close() = session.close()
}

/** Reads words. Holds about 250 MB while it is open. */
class WordReader(model: File, pieces: File, threads: Int) : AutoCloseable {
    private val pieces = pieces.inputStream().use { WordPieces.load(it) }
    private val session = session(model, threads)

    fun read(text: String): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1, WordPieces.LENGTH.toLong())
        val input = HashMap<String, OnnxTensor>()
        try {
            input["input_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(pieces.input(text)), shape)
            if ("attention_mask" in session.inputNames) input["attention_mask"] = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(WordPieces.LENGTH) { 1 }), shape)
            return session.run(input, setOf("pooler_output")).use { rows(it, 1).single() }
        } finally {
            input.values.forEach { it.close() }
        }
    }

    override fun close() = session.close()
}
